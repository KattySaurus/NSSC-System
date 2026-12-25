package com.ssc.transmitter

import android.content.Context
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * A2DP SOURCE orchestrator: owns the ACL connection to the headphone, runs
 * L2CAP + AVDTP + SSC streaming on a dedicated thread.
 *
 * Pairing: SSP Just Works (NoInputNoOutput); link keys are generated/stored
 * from the controller's Link_Key_Notification so reconnects do not re-pair.
 *
 * Protocol and codec references are compared in docs/SSC_PROJECT_RESEARCH.md:
 *  - crossc: Buds4 Pro AVDTP/SSC compatibility, capability flags, 1005-byte media MTU
 *  - BlueCaster: SSC RTP timestamp and low-rate UHQ frame aggregation
 *  - SSC vendor codec: company 0x000075, codec 0x0103 (SEF: 75 00 00 00 03 01 + cfg)
 *  - config byte = required mode bit plus optional 0x08 when advertised by the sink
 *  - RTP v2 PT=96; timestamp advances per packet; top-rate UHQ uses one frame,
 *    lower ABR UHQ rungs may aggregate two complete SSC frames
 */
class A2dpSource(
    private val hci: UsbHciManager,
    private val context: Context,
    private val onLog: (String) -> Unit,
    private val onStatus: (String) -> Unit,
) {
    data class DiscoveredDevice(val address: String, val name: String?)

    companion object {
        val GENERAL_INQUIRY_LAP = byteArrayOf(0x33, 0x8B.toByte(), 0x9E.toByte())

        /* Codec modes for V1. configByte values proven on real buds by the
         * upstream references; see class doc. */
        // configByte is the required mode bit; 0x08 is optional and is
        // added only when the sink advertises it (crossc plan policy).
        // CrossC's Buds-tested SSC ladder: plain SSC tops at 229 kbps,
        // HiFi supports 229/192/128/88, and UHQ uses 584/291/152.
        // The 886 kbps encoder mode is intentionally excluded: its frame
        // exceeds the Buds4 Pro media MTU.
        val MODE_44 = Mode("44.1 kHz SSC / 16-bit", 44100, 0x20,
            intArrayOf(88000, 128000, 229000), 229000)
        val MODE_48 = Mode("48 kHz SSC / 16-bit", 48000, 0x10,
            intArrayOf(88000, 128000, 192000, 229000), 192000)
        val MODE_UHQ96 = Mode("96 kHz UHQ / 24-bit", 96000, 0x02,
            intArrayOf(152000, 291000, 584000), 584000, 24)
        val MODE_HIFI48 = Mode("48 kHz HiFi / 24-bit", 48000, 0x04,
            intArrayOf(88000, 128000, 192000, 229000), 229000, 24)
    }

    /* Codec mode: sample rate, AVDTP SSC config byte, selectable bitrates. */
    data class Mode(val name: String, val sampleRate: Int, val configByte: Int,
                    val bitrates: IntArray, val defaultBitrate: Int, val bitsPerSample: Int = 16)

    interface PcmSource {
        /** Fill [dst] (1728 int16, interleaved LR) with the next frame.
         *  Returns false on underrun/EOF (caller pads with silence). */
        fun readFrame(dst: ShortArray): Boolean
        val supportsSigned24Pcm: Boolean get() = false
        fun readFrameInt32(dst: IntArray): Boolean = false

        /** Wider PCM path for SSC 24-bit modes. Default adapts a 16-bit source;
         * file sources can override this to preserve decoder float precision. */
        fun readFrameFloat(dst: FloatArray): Boolean {
            val narrow = ShortArray(dst.size)
            if (!readFrame(narrow)) return false
            for (i in dst.indices) dst[i] = narrow[i].toFloat() / 32768.0f
            return true
        }
    }

    @Volatile var mode: Mode = MODE_UHQ96
    @Volatile var bitrate: Int = MODE_UHQ96.defaultBitrate
    @Volatile var pcmSource: PcmSource? = null
    @Volatile var autoReconnect = true

    /** Best-effort adaptive bitrate: when PCM underruns appear the encoder
     *  steps down to the next lower rate in the current mode's range, and
     *  steps back up after 3 s of clean running. The SSC frame header carries
     *  a per-frame bitrate code, so the sink follows along (this mirrors how
     *  Samsung's own stack does ABR). Best-effort: tuned by ear/underrun
     *  statistics, not a full rate-control loop. */
    @Volatile var adaptiveBitrate = false

    enum class State { IDLE, CONNECTING, ACL_UP, STREAMING, ERROR }

    @Volatile var state = State.IDLE
        private set
    @Volatile var connectedAddress: String? = null
        private set

    private val btExecutor = Executors.newSingleThreadExecutor { r -> Thread(r, "bt-source") }
    private val l2cap = L2cap(onLog)
    @Volatile private var aclHandle = -1
    @Volatile private var authenticationLatch: CountDownLatch? = null
    @Volatile private var authenticationStatus = -1
    @Volatile private var encryptionLatch: CountDownLatch? = null
    @Volatile private var encryptionStatus = -1
    @Volatile private var encryptionEnabled = 0
    @Volatile private var targetAddr: ByteArray? = null // HCI wire order (LSB first)
    @Volatile private var sigChannel: L2cap.Channel? = null
    @Volatile private var mediaChannel: L2cap.Channel? = null
    @Volatile private var avdtp: Avdtp? = null
    private var seid = -1
    private var transportCapBytes: ByteArray? = null

    private var streaming = AtomicBoolean(false)
    private var streamThread: Thread? = null
    private var underruns = 0L
    @Volatile var underrunCount = 0L
    @Volatile var framesSent = 0L

    // Live stats for the STATUS screen (all written from the BT/stream threads)
    @Volatile var negotiatedConfig: Int? = null
    @Volatile var sinkCapsByte: Int? = null
    @Volatile var a2dpOpen = false
    @Volatile var a2dpStarted = false
    @Volatile var streamBitrate = 0

    private val keyPrefs by lazy { context.getSharedPreferences("ssc_transmitter", Context.MODE_PRIVATE) }

    // ------------------------------------------------------------------ lifecycle

    fun start() {
        hci.onEvent = ::onHciEvent
        hci.onAcl = { handle, data ->
            if (aclHandle < 0) {
                aclHandle = handle
                l2cap.setHandle(handle)
                onLog("ACL handle 0x%04X learned".format(handle))
            }
            l2cap.onAclData(handle, data)
        }
        l2cap.attach(0, { h, pdu -> hci.sendAcl(h, pdu) }, object : L2cap.Callback {
            override fun onChannelData(ch: L2cap.Channel, data: ByteArray) {
                // Route only the exact live AVDTP signalling channel. Log unexpected
                // dynamic-channel traffic instead of silently dropping it.
                val signalling = sigChannel
                if (signalling != null && ch === signalling) {
                    val handler = avdtp
                    if (handler != null) handler.onSignallingData(data)
                    else onLog("L2CAP RX signalling data before AVDTP handler: %d bytes".format(data.size))
                } else if (ch === mediaChannel) {
                    // A2DP media is TX-only for this source implementation.
                    onLog("L2CAP RX unexpected media-channel data: %d bytes".format(data.size))
                } else {
                    onLog("L2CAP RX data on unassigned channel local=0x%04X remote=0x%04X len=%d"
                        .format(ch.localCid, ch.remoteCid, data.size))
                }
            }
            override fun onChannelClosed(ch: L2cap.Channel) {
                onLog("L2CAP channel closed cid=0x%04X".format(ch.remoteCid))
            }
            override fun onSignallingData(data: ByteArray) { /* routed via onChannelData */ }
        })
        onStatus("ready")
    }

    @Synchronized fun shutdown() {
        stopStreaming()
        // Do not hand the controller to BTstack while the legacy AVDTP worker
        // is still tearing down channels or sending HCI/ACL packets.
        try {
            btExecutor.submit { teardownAvdtp() }.get(2, TimeUnit.SECONDS)
        } catch (e: java.util.concurrent.TimeoutException) {
            onLog("Legacy A2DP shutdown timed out; refusing a concurrent BTstack handover")
            throw IllegalStateException("Legacy A2DP worker did not stop within 2 seconds", e)
        } catch (e: Exception) {
            onLog("Legacy A2DP teardown reported: ${e.cause?.message ?: e.message}")
        } finally {
            hci.onEvent = null
            hci.onAcl = null
            l2cap.detach()
            btExecutor.shutdownNow()
        }
    }

    // ------------------------------------------------------------------ discovery

    private var inquiryCallback: ((List<DiscoveredDevice>) -> Unit)? = null
    private val inquiryFound = linkedMapOf<String, ByteArray>()
    private val inquiryNames = linkedMapOf<String, String>()
    private val inquiryNameQueue = ArrayDeque<Pair<String, ByteArray>>()
    private var inquiryNameInFlight = false
    private var inquiryInitialResultsDelivered = false

    fun inquiry(durationUnits: Int = 4, callback: (List<DiscoveredDevice>) -> Unit) {
        inquiryCallback = callback
        inquiryFound.clear()
        inquiryNames.clear()
        inquiryNameQueue.clear()
        inquiryNameInFlight = false
        inquiryInitialResultsDelivered = false
        val params = GENERAL_INQUIRY_LAP + byteArrayOf(durationUnits.toByte(), 0)
        hci.sendCommand(0x01, 0x0001, params) // OP_INQUIRY 0x0401
        onStatus("inquiring...")
    }

    fun inquiryCancel() {
        hci.sendCommand(0x01, 0x0002) // OP_INQUIRY_CANCEL
        inquiryCallback = null
        inquiryFound.clear()
        inquiryNameQueue.clear()
        inquiryNameInFlight = false
        inquiryInitialResultsDelivered = false
    }

    private fun addInquiryAddress(addressWire: ByteArray) {
        if (addressWire.size < 13) return
        val key = Hci.bdAddrString(addressWire)
        inquiryFound.putIfAbsent(key, addressWire.copyOfRange(0, 13))
    }

    /** Parse EIR AD structures before issuing a slower Remote_Name_Request. */
    private fun parseEirName(eir: ByteArray): String? {
        var offset = 0
        var shortened: String? = null
        while (offset < eir.size) {
            val length = eir[offset].toInt() and 0xFF
            if (length == 0) break
            val end = offset + 1 + length
            if (end > eir.size || length < 1) break
            val type = eir[offset + 1].toInt() and 0xFF
            if (type == 0x09 || type == 0x08) {
                val value = String(eir.copyOfRange(offset + 2, end), Charsets.UTF_8).trim().trim('\u0000')
                if (value.isNotBlank()) {
                    if (type == 0x09) return value
                    shortened = value
                }
            }
            offset = end
        }
        return shortened
    }

    private fun beginInquiryNameResolution() {
        inquiryNameQueue.clear()
        inquiryFound.forEach { (address, wire) ->
            if (inquiryNames[address].isNullOrBlank()) inquiryNameQueue.addLast(address to wire)
        }
        onLog("Inquiry radio phase complete: ${inquiryFound.size} device(s), ${inquiryNames.size} EIR name(s); resolving ${inquiryNameQueue.size} remaining")
        onStatus("inquiry complete; resolving device names in background")
        // Return the discovered addresses immediately. The same callback is
        // refreshed as names arrive, so the UI never waits for serial name lookups.
        notifyInquiryResults()
        inquiryInitialResultsDelivered = true
        requestNextInquiryName()
    }

    private fun notifyInquiryResults() {
        val callback = inquiryCallback ?: return
        val result = inquiryFound.keys.map { address ->
            DiscoveredDevice(address, inquiryNames[address])
        }
        btExecutor.execute { callback(result) }
    }

    private fun requestNextInquiryName() {
        if (inquiryNameInFlight) return
        val next = inquiryNameQueue.removeFirstOrNull()
        if (next == null) {
            val result = inquiryFound.keys.map { address ->
                DiscoveredDevice(address, inquiryNames[address])
            }
            val cb = inquiryCallback
            inquiryCallback = null
            onLog("Inquiry complete: ${result.size} device(s), names resolved")
            onStatus("inquiry complete: ${result.size} device(s)")
            cb?.let { callback -> btExecutor.execute { callback(result) } }
            return
        }
        inquiryNameInFlight = true
        // Remote_Name_Request uses the page-scan repetition mode and clock offset
        // reported by Inquiry Result, not arbitrary zeroes.
        val params = next.second.copyOfRange(0, 8) +
            next.second.copyOfRange(11, 13) + byteArrayOf(0x00)
        onLog("Inquiry: requesting remote name for ${next.first}")
        hci.sendCommand(0x01, 0x0019, params) // Remote_Name_Request
    }

    // ------------------------------------------------------------------ connection

    /** [addrHex] like "AA:BB:CC:DD:EE:FF". */
    fun connect(addrHex: String): Boolean {
        val addr = parseAddr(addrHex) ?: run { onLog("connect: bad address $addrHex"); return false }
        targetAddr = addr
        hci.rawTraceEnabled = true
        onLog("RAW TRACE START: capturing HCI events and ACL traffic through AVDTP setup")
        encryptionEnabled = 0
        encryptionStatus = -1
        authenticationStatus = -1
        state = State.CONNECTING
        onStatus("connecting to $addrHex ...")
        btExecutor.execute {
            // SSP on, Secure Connections off (legacy Just Works; widest earbud compatibility)
            hci.sendCommand(0x03, 0x0056, byteArrayOf(0x01)) // Write_Simple_Pairing_Mode
            // Create_Connection: BD_ADDR + packet types + page scan rep + reserved + clock offset + role switch
            val params = ByteArray(13)
            System.arraycopy(addr, 0, params, 0, 6)
            params[6] = 0x18 // packet types LE: 0xCC18 (DM1/DH1/2-DH3/3-DH5/2-DH5/3-DH3 subset)
            params[7] = 0xCC.toByte()
            params[8] = 0x01  // page scan repetition mode R1
            params[9] = 0x00  // reserved
            params[10] = 0x00 // clock offset (unknown)
            params[11] = 0x00
            params[12] = 0x00 // allow role switch: no (we stay master)
            hci.sendCommand(0x01, 0x0005, params) // Create_Connection 0x0405
        }
        return true
    }

    fun disconnect() {
        btExecutor.execute {
            val h = aclHandle
            if (h >= 0) {
                stopStreaming()
                teardownAvdtp()
                hci.sendCommand(0x01, 0x0006, byteArrayOf(h.toByte(), (h shr 8).toByte(), 0x13)) // Disconnect, reason=remote user ended
            }
            state = State.IDLE
            connectedAddress = null
            onStatus("disconnected")
        }
    }

    // ------------------------------------------------------------------ HCI events (reader thread)

    private fun onHciEvent(evt: Hci.Event) {
        val p = evt.params
        when (evt.code) {
            Hci.EVT_COMMAND_STATUS -> if (p.size >= 4) {
                val status = p[0].toInt() and 0xFF
                val opcode = (p[2].toInt() and 0xFF) or ((p[3].toInt() and 0xFF) shl 8)
                if (status != 0 && opcode == Hci.OP_REMOTE_NAME_REQUEST) {
                    inquiryNameInFlight = false
                    onLog("Remote name request rejected for current device: status=0x%02X".format(status))
                    requestNextInquiryName()
                } else if (status != 0 && opcode == Hci.OP_INQUIRY) {
                    val cb = inquiryCallback
                    inquiryCallback = null
                    onStatus("inquiry failed (status=0x%02X)".format(status))
                    cb?.let { callback -> btExecutor.execute { callback(emptyList()) } }
                }
            }
            Hci.EVT_IO_CAPABILITY_REQUEST -> if (p.size >= 6) {
                onLog("SSP: IO capability request -> NoInputNoOutput (Just Works)")
                onStatus("pairing with ${Hci.bdAddrString(p)}…")
                val reply = p.copyOf(6) + byteArrayOf(
                    Hci.IO_CAP_NO_INPUT_NO_OUTPUT.toByte(), 0x00, 0x01) // NoInputNoOutput, no OOB, general bonding
                hci.sendCommand(0x01, 0x002B, reply) // IO_Capability_Request_Reply
            }
            Hci.EVT_USER_CONFIRMATION_REQUEST -> if (p.size >= 6) {
                onLog("SSP: user confirmation request -> accept")
                hci.sendCommand(0x01, 0x002C, p.copyOf(6)) // User_Confirmation_Request_Reply
            }
            Hci.EVT_USER_PASSKEY_REQUEST -> if (p.size >= 6) {
                onLog("SSP: user passkey request -> negative (no UI)")
                hci.sendCommand(0x01, 0x002F, p.copyOf(6)) // negative reply
            }
            Hci.EVT_LINK_KEY_REQUEST -> if (p.size >= 6) {
                val addrHex = Hci.bdAddrString(p)
                val stored = loadLinkKey(addrHex)
                if (stored != null) {
                    onLog("SSP: link key request for $addrHex -> stored key")
                    hci.sendCommand(0x01, 0x000B, p.copyOf(6) + stored) // Link_Key_Request_Reply
                } else {
                    // Never invent a random key: it cannot match the peer's key and
                    // guarantees authentication failure. Reject lookup and let SSP pair.
                    onLog("SSP: no stored key for $addrHex -> negative reply, allow fresh SSP")
                    hci.sendCommand(0x01, 0x000C, p.copyOf(6)) // Link_Key_Request_Negative_Reply
                }
            }
            Hci.EVT_AUTHENTICATION_COMPLETE -> if (p.size >= 3) {
                val handle = (p[1].toInt() and 0xFF) or ((p[2].toInt() and 0x0F) shl 8)
                if (handle == aclHandle) {
                    authenticationStatus = p[0].toInt() and 0xFF
                    onLog("HCI authentication complete handle=0x%04X status=0x%02X"
                        .format(handle, authenticationStatus))
                    authenticationLatch?.countDown()
                }
            }
            Hci.EVT_ENCRYPTION_CHANGE, Hci.EVT_ENCRYPTION_CHANGE_V2 -> if (p.size >= 4) {
                val handle = (p[1].toInt() and 0xFF) or ((p[2].toInt() and 0x0F) shl 8)
                if (handle == aclHandle) {
                    encryptionStatus = p[0].toInt() and 0xFF
                    encryptionEnabled = p[3].toInt() and 0xFF
                    onLog("HCI encryption change handle=0x%04X status=0x%02X enabled=%d"
                        .format(handle, encryptionStatus, encryptionEnabled))
                    encryptionLatch?.countDown()
                }
            }
            Hci.EVT_LINK_KEY_NOTIFICATION -> if (p.size >= 23) {
                val addrHex = Hci.bdAddrString(p)
                val key = p.copyOfRange(6, 22)
                storeLinkKey(addrHex, key)
                onLog("SSP: stored negotiated link key for $addrHex (type=0x%02X)"
                    .format(p[22].toInt() and 0xFF))
                onStatus("paired with $addrHex; securing connection…")
            }
            Hci.EVT_INQUIRY_RESULT,
            Hci.EVT_INQUIRY_RESULT_WITH_RSSI -> {
                val addrs = parseInquiryResults(p, withRssi = evt.code == Hci.EVT_INQUIRY_RESULT_WITH_RSSI)
                addrs.forEach { addInquiryAddress(it) }
                onLog("Inquiry results: %d unique device(s)".format(inquiryFound.size))
            }
            Hci.EVT_EXTENDED_INQUIRY_RESULT -> {
                // Num_Responses(1), BD_ADDR + inquiry metadata(13), RSSI(1), EIR(240).
                if (p.size >= 15) {
                    val addressWire = p.copyOfRange(1, 14)
                    addInquiryAddress(addressWire)
                    val address = Hci.bdAddrString(addressWire)
                    parseEirName(p.copyOfRange(15, p.size))?.let { inquiryNames[address] = it }
                }
            }
            Hci.EVT_INQUIRY_COMPLETE -> {
                onLog("Inquiry radio phase complete (status=0x%02X, %d devices)"
                    .format(p.firstOrNull()?.toInt()?.and(0xFF) ?: 0xFF, inquiryFound.size))
                beginInquiryNameResolution()
            }
            Hci.EVT_REMOTE_NAME_REQUEST_COMPLETE -> {
                inquiryNameInFlight = false
                if (p.size >= 7) {
                    val status = p[0].toInt() and 0xFF
                    val address = Hci.bdAddrString(p, 1)
                    if (status == 0 && p.size > 7) {
                        val raw = p.copyOfRange(7, p.size)
                        val end = raw.indexOf(0).let { if (it < 0) raw.size else it }
                        val name = String(raw, 0, end, Charsets.UTF_8).trim()
                        if (name.isNotBlank()) inquiryNames[address] = name
                    }
                    onLog("Remote name: $address -> ${inquiryNames[address] ?: "unavailable"}")
                    if (inquiryInitialResultsDelivered) notifyInquiryResults()
                }
                requestNextInquiryName()
            }
            Hci.EVT_CONNECTION_COMPLETE -> {
                // HCI Connection Complete parameters: status(1), handle(2), BD_ADDR(6),
                // link_type(1), encryption_enabled(1). Handle/address were previously
                // read from the wrong offsets, so the first L2CAP packet used handle -1.
                if (p.size >= 11) {
                    val status = p[0].toInt() and 0xFF
                    val handle = (p[1].toInt() and 0xFF) or ((p[2].toInt() and 0x0F) shl 8)
                    val addrHex = Hci.bdAddrString(p, 3)
                    onLog("Connection complete: status=0x%02X handle=0x%04X %s".format(status, handle, addrHex))
                    val isTarget = targetAddr != null &&
                        addrHex.equals(Hci.bdAddrString(targetAddr!!), true)
                    if (status == 0 && isTarget) {
                        aclHandle = handle
                        l2cap.setHandle(handle)
                        connectedAddress = addrHex
                        onStatus("connected to $addrHex; pairing/security check…")
                        encryptionEnabled = p[10].toInt() and 0xFF
                        encryptionStatus = if (encryptionEnabled == 0) -1 else 0
                        btExecutor.execute { authenticateAndSetup(handle) }
                    } else if (status != 0 && isTarget) {
                        state = State.ERROR
                        onStatus("connection failed status=0x%02X".format(status))
                    }
                } else {
                    onLog("Connection Complete malformed: %d parameter bytes".format(p.size))
                }
            }
            Hci.EVT_DISCONNECTION_COMPLETE -> {
                // HCI Disconnection Complete carries status(1), handle(2), reason(1);
                // it does not contain BD_ADDR.
                if (p.size >= 4) {
                    val status = p[0].toInt() and 0xFF
                    val handle = (p[1].toInt() and 0xFF) or ((p[2].toInt() and 0x0F) shl 8)
                    val reason = p[3].toInt() and 0xFF
                    if (handle == aclHandle) {
                        val addrHex = connectedAddress ?: targetAddr?.let { Hci.bdAddrString(it) } ?: "unknown"
                        onLog("Disconnected: %s handle=0x%04X status=0x%02X reason=0x%02X"
                            .format(addrHex, handle, status, reason))
                        stopStreaming()
                        state = State.IDLE
                        connectedAddress = null
                        aclHandle = -1
                        onStatus("disconnected (reason=0x%02X)".format(reason))
                        if (autoReconnect && status == 0 && targetAddr != null) {
                            onStatus("reconnecting in 3 s ...")
                            btExecutor.execute {
                                Thread.sleep(3000)
                                if (state == State.IDLE) connect(Hci.bdAddrString(targetAddr!!))
                            }
                        }
                    }
                }
            }
        }
    }

    // ------------------------------------------------------------------ ACL security (bt thread)

    /**
     * Authenticate the ACL link and enable link encryption before opening AVDTP.
     * A2DP peers commonly require an authenticated/encrypted BR/EDR link; merely
     * creating the ACL connection is not sufficient to guarantee L2CAP access.
     */
    private fun authenticateAndSetup(handle: Int) {
        try {
            if (encryptionEnabled == 1 || encryptionEnabled == 2) {
                onLog("ACL link is already encrypted; starting AVDTP")
                setupA2dp()
                return
            }
            onStatus("paired; authenticating connection…")
            authenticationStatus = -1
            encryptionStatus = if (encryptionEnabled == 0) -1 else 0
            val handleBytes = byteArrayOf(handle.toByte(), (handle shr 8).toByte())
            val authDone = CountDownLatch(1)
            authenticationLatch = authDone
            if (!hci.sendCommand(0x01, 0x0011, handleBytes)) {
                throw Exception("Authentication_Requested could not be sent")
            }
            if (!authDone.await(15, TimeUnit.SECONDS)) {
                throw Exception("HCI authentication timed out")
            }
            authenticationLatch = null
            if (authenticationStatus != 0) {
                throw Exception("HCI authentication failed status=0x%02X".format(authenticationStatus))
            }

            // The controller may already have enabled encryption during SSP. Install
            // the latch before checking the state so an event cannot be lost in the gap.
            val encryptionDone = CountDownLatch(1)
            encryptionLatch = encryptionDone
            if (encryptionEnabled != 1 && encryptionEnabled != 2) {
                val params = handleBytes + byteArrayOf(0x01)
                if (!hci.sendCommand(0x01, 0x0013, params)) {
                    throw Exception("Set_Connection_Encryption could not be sent")
                }
                if (!encryptionDone.await(10, TimeUnit.SECONDS)) {
                    throw Exception("HCI encryption change timed out")
                }
            } else {
                encryptionDone.countDown()
            }
            encryptionLatch = null
            if (encryptionStatus != 0 || (encryptionEnabled != 1 && encryptionEnabled != 2)) {
                throw Exception("HCI link encryption failed status=0x%02X enabled=%d"
                    .format(encryptionStatus, encryptionEnabled))
            }
            onLog("ACL authenticated and encrypted; starting AVDTP")
            onStatus("paired and secured; connecting audio…")
            setupA2dp()
        } catch (e: Exception) {
            authenticationLatch = null
            encryptionLatch = null
            onLog("ACL security setup failed: ${e.message}")
            onStatus("security setup failed: ${e.message}")
            state = State.ERROR
        }
    }

    // ------------------------------------------------------------------ AVDTP setup (bt thread)

    private fun setupA2dp() {
        try {
            onStatus("ACL up, setting up A2DP ...")
            // 1. L2CAP signaling channel (PSM 0x0019)
            val sig = awaitL2capConnect(L2cap.PSM_AVdtp) ?: throw Exception("L2CAP signaling connect failed")
            sigChannel = sig
            // 2. Configure MTU (tolerant: some sinks skip config)
            val cfgDone = CountDownLatch(1)
            var cfgOk = false
            l2cap.configure(sig, L2cap.DEFAULT_MTU) { ok, mtu -> cfgOk = ok; onLog("sig MTU ok=$ok peer=$mtu"); cfgDone.countDown() }
            if (!cfgDone.await(3, TimeUnit.SECONDS)) throw Exception("signalling L2CAP config timed out")
            if (!cfgOk) throw Exception("signalling L2CAP config rejected")
            // Configuration is directional: our Configure Response only confirms
            // the peer accepted our parameters. Do not start AVDTP until the peer's
            // Configure Request direction has also reached its final (C=0) request.
            if (!sig.awaitPeerConfiguration(3000)) {
                throw Exception("peer L2CAP configuration did not complete (no final Configure Request)")
            }
            onLog("L2CAP both configuration directions complete; starting AVDTP")
            // 3. AVDTP
            val av = Avdtp(l2cap, sig, onLog)
            avdtp = av
            av.onPeerEvent = { event ->
                when (event.kind) {
                    "delay" -> onLog("Sink DELAYREPORT: %.1f ms (SEID %d)"
                        .format(event.delay / 10.0, event.seid))
                    "started" -> {
                        if (a2dpOpen && mediaChannel != null) {
                            a2dpStarted = true
                            state = State.STREAMING
                            hci.rawTraceEnabled = false
                            onLog("RAW TRACE STOP: AVDTP setup completed; streaming capture suppressed")
                            onStatus("STREAMING %s @ %d bps (sink-started)".format(mode.name, bitrate))
                            startStreaming()
                        } else onLog("Sink START arrived before media channel was ready")
                    }
                    "suspended" -> {
                        stopStreaming()
                        a2dpStarted = false
                        state = State.ACL_UP
                        onStatus("SUSPENDED")
                    }
                    "closed", "aborted" -> {
                        stopStreaming()
                        a2dpStarted = false
                        a2dpOpen = false
                        state = State.ACL_UP
                        mediaChannel?.let { l2cap.disconnect(it) }
                        mediaChannel = null
                        onStatus(event.kind.uppercase())
                    }
                }
            }
            val seps = av.discover()
            onLog("SEPs: " + seps.joinToString("; ") {
                "seid=%d inUse=%b media=%d %s".format(it.seid, it.inUse, it.mediaType,
                    if (it.isSink) "SNK" else "SRC") })
            // Vendor SEF layout: media type, codec type 0xFF, Samsung vendor
            // ID 0x00000075 LE, codec ID 0x0103 LE, then SSC flags.
            fun isSscCapability(c: Avdtp.Cap): Boolean =
                c.category == Avdtp.CAT_MEDIA_CODEC && c.value.size >= 9 &&
                    (c.value[0].toInt() and 0xF0) == 0x00 &&
                    (c.value[1].toInt() and 0xFF) == 0xFF &&
                    (c.value[2].toInt() and 0xFF) == 0x75 &&
                    c.value[3] == 0.toByte() && c.value[4] == 0.toByte() && c.value[5] == 0.toByte() &&
                    (c.value[6].toInt() and 0xFF) == 0x03 &&
                    (c.value[7].toInt() and 0xFF) == 0x01

            val sinkSeps = seps.filter {
                it.mediaType == Avdtp.MEDIA_TYPE_AUDIO && it.isSink
            }
            if (sinkSeps.isEmpty()) throw Exception("Discover returned no audio sink SEP")

            data class SscCandidate(val sep: Avdtp.SeidInfo, val caps: List<Avdtp.Cap>, val ssc: Avdtp.Cap)
            val candidates = mutableListOf<SscCandidate>()
            for (sep in sinkSeps) {
                // crossc probes GET_ALL_CAPABILITIES first and falls back for
                // older AVDTP 1.2 sinks. This avoids missing vendor SSC elements.
                val caps = try {
                    av.getAllCapabilities(sep.seid)
                } catch (e: Exception) {
                    onLog("GET_ALL_CAPABILITIES rejected for SEP %d (%s); trying GET_CAPABILITIES"
                        .format(sep.seid, e.message))
                    try { av.getCapabilities(sep.seid) } catch (fallback: Exception) {
                        onLog("SEP %d capability probe failed: %s".format(sep.seid, fallback.message))
                        emptyList()
                    }
                }
                val ssc = caps.firstOrNull(::isSscCapability)
                if (ssc != null) candidates.add(SscCandidate(sep, caps, ssc))
            }
            // Prefer a free SSC SEP. If the device marks every SSC SEP in-use,
            // still try the first one: crossc notes the flag can be stale on buds.
            val selected = candidates.firstOrNull { !it.sep.inUse } ?: candidates.firstOrNull()
                ?: throw Exception("no audio sink SEP advertises Samsung SSC (0x75/0x0103)")
            seid = selected.sep.seid
            val caps = selected.caps
            val sscCap = selected.ssc
            onLog("Selected SSC SEP seid=%d inUse=%b".format(seid, selected.sep.inUse))
            val sinkCfg = sscCap.value[8].toInt() and 0xFF
            sinkCapsByte = sinkCfg
            onLog("Sink SSC caps byte=0x%02X, required mode bit=0x%02X".format(sinkCfg, mode.configByte))
            val negotiatedRequestConfig = SscProtocol.negotiatedConfig(mode.configByte, sinkCfg)
                ?: if (mode.configByte == SscProtocol.FLAG_UHQ_V2 &&
                    (sinkCfg and SscProtocol.FLAG_UHQ_DISABLED) != 0) {
                    throw Exception("sink SSC caps 0x%02X explicitly disable UHQ v2".format(sinkCfg))
                } else {
                    throw Exception("sink SSC caps 0x%02X do not support required mode bit 0x%02X"
                        .format(sinkCfg, mode.configByte))
                }
            transportCapBytes = caps.firstOrNull { it.category == Avdtp.CAT_MEDIA_TRANSPORT }?.value
                ?: throw Exception("sink omitted required AVDTP Media Transport capability")
            if (transportCapBytes!!.isNotEmpty()) {
                throw Exception("invalid Media Transport capability length=${transportCapBytes!!.size}; expected 0")
            }
            // 5. Set configuration: echo the sink's transport capability + our SSC config
            val ourCaps = mutableListOf<Avdtp.Cap>()
            ourCaps.add(Avdtp.Cap(Avdtp.CAT_MEDIA_TRANSPORT, transportCapBytes!!))
            // Echo the sink's SEF verbatim, replacing only the config byte (index 8).
            var requestedConfig = negotiatedRequestConfig
            fun codecConfig(config: Int) =
                Avdtp.Cap(Avdtp.CAT_MEDIA_CODEC, sscCap.value.copyOf().also { it[8] = config.toByte() })
            ourCaps.add(codecConfig(requestedConfig))
            // Include DELAYREPORT only when the sink advertised it, matching
            // crossc's capability-aware configuration builder.
            if (caps.any { it.category == 0x08 && it.value.isEmpty() }) {
                ourCaps.add(Avdtp.Cap(0x08, byteArrayOf()))
            }
            // Samsung's phone stack uses 0x0A for UHQ v2. Some sinks/firmware
            // accept the documented 0x0E variant instead, so retry only that
            // exact compatibility alternative if the preferred config is refused.
            try {
                av.setConfiguration(seid, 1, ourCaps)
            } catch (e: Avdtp.AvdtpReject) {
                val compatible = SscProtocol.uhqCompatibilityConfig(requestedConfig, sinkCfg)
                    ?: throw e
                onLog("SSC UHQ config 0x%02X rejected; retrying alternate 0x%02X"
                    .format(requestedConfig, compatible))
                requestedConfig = compatible
                ourCaps[1] = codecConfig(requestedConfig)
                av.setConfiguration(seid, 1, ourCaps)
            }
            val acceptedCaps = av.getConfiguration(seid)
            val acceptedSsc = acceptedCaps.firstOrNull(::isSscCapability)
                ?: throw Exception("sink accepted SetConfiguration but GetConfiguration omitted SSC")
            val acceptedMode = acceptedSsc.value[8].toInt() and 0xFF
            if (acceptedMode != requestedConfig) {
                throw Exception("sink GetConfiguration returned SSC mode 0x%02X, expected 0x%02X"
                    .format(acceptedMode, requestedConfig))
            }
            onLog("Sink GetConfiguration confirms SSC 0x75/0x0103 mode=0x%02X".format(acceptedMode))
            negotiatedConfig = acceptedMode
            // Advertise our own source SEP if the sink queries it. These are
            // the modes NSSC can actually encode plus Delay Reporting support.
            val localCaps = listOf(
                Avdtp.Cap(Avdtp.CAT_MEDIA_TRANSPORT, byteArrayOf()),
                Avdtp.Cap(Avdtp.CAT_MEDIA_CODEC, byteArrayOf(
                    0x00, 0xFF.toByte(), 0x75, 0x00, 0x00, 0x00, 0x03, 0x01, 0x3E
                )),
                Avdtp.Cap(0x08, byteArrayOf())
            )
            av.setLocalStream(1, acceptedCaps, localCaps)
            // 6. Open
            av.open(seid)
            // 7. Media channel: second L2CAP connection (Bumble uses PSM 0x0019 for both)
            val media = awaitL2capConnect(L2cap.PSM_AVdtp)
                ?: throw Exception("media channel connect failed on AVDTP PSM 0x0019")
            mediaChannel = media
            // L2CAP requires a configuration exchange before data flows on a channel.
            val mcfgDone = CountDownLatch(1)
            var mediaCfgOk = false
            l2cap.configure(media, L2cap.MAX_MEDIA_MTU) { ok, mtu ->
                mediaCfgOk = ok
                onLog("media MTU ok=$ok peer=$mtu")
                mcfgDone.countDown()
            }
            if (!mcfgDone.await(3, TimeUnit.SECONDS)) throw Exception("media L2CAP local configuration timed out")
            if (!mediaCfgOk) throw Exception("media L2CAP local configuration rejected")
            // The media channel has its own independent two-way configuration
            // exchange; do not issue START or send RTP until both directions finish.
            if (!media.awaitPeerConfiguration(3000)) {
                throw Exception("media L2CAP peer configuration did not complete")
            }
            onLog("L2CAP media channel fully configured: peerMTU=%d localMTU=%d"
                .format(media.peerMtu, media.localMtu))
            a2dpOpen = true
            // 8. Start. The sink may initiate START itself after OPEN; if it
            // already did, do not send a duplicate START transaction.
            if (!a2dpStarted) {
                try { av.start(seid) }
                catch (e: Exception) { if (!a2dpStarted) throw e else onLog("Sink already started stream") }
            }
            if (!a2dpStarted) {
                a2dpStarted = true
                startStreaming()
            }
            state = State.STREAMING
            connectedAddress = Hci.bdAddrString(targetAddr!!)
            onStatus("STREAMING %s @ %d bps".format(mode.name, bitrate))
        } catch (e: Exception) {
            onLog("A2DP setup failed: ${e.message}")
            onStatus("setup failed: ${e.message}")
            state = State.ERROR
            teardownAvdtp()
        }
    }

    private fun awaitL2capConnect(psm: Int): L2cap.Channel? {
        val latch = CountDownLatch(1)
        var result: L2cap.Channel? = null
        l2cap.connect(psm) { ch, err -> result = ch; if (err != null) onLog("L2CAP psm=0x%04X: $err".format(psm)); latch.countDown() }
        latch.await(6, TimeUnit.SECONDS)
        return result
    }

    private fun teardownAvdtp() {
        try {
            val av = avdtp
            if (av != null && seid >= 0) {
                try { av.suspend(seid) } catch (_: Exception) {}
                try { av.close(seid) } catch (_: Exception) {}
            }
        } catch (_: Exception) {}
        mediaChannel?.let { l2cap.disconnect(it) }
        sigChannel?.let { l2cap.disconnect(it) }
        mediaChannel = null
        sigChannel = null
        avdtp = null
        seid = -1
        negotiatedConfig = null
        sinkCapsByte = null
        a2dpOpen = false
        a2dpStarted = false
        streamBitrate = 0
        aclHandle = -1
    }

    // ------------------------------------------------------------------ streaming (own thread)

    private fun startStreaming() {
        if (!streaming.compareAndSet(false, true)) return
        underruns = 0
        framesSent = 0
        streamThread = Thread({ streamLoop() }, "ssc-stream").apply { isDaemon = true; start() }
    }

    private fun stopStreaming() {
        if (streaming.compareAndSet(true, false)) {
            streamThread?.interrupt()
            streamThread = null
            onLog("streaming stopped: %d frames, %d underruns".format(framesSent, underruns))
        }
    }

    private fun streamLoop() {
        var encoder: SscEncoder? = null
        try {
            val enc = SscEncoder(mode.sampleRate)
            encoder = enc
            val frameBytes = enc.frameBytes(bitrate)
            if (frameBytes <= 0 || frameBytes > SscEncoder.MAX_FRAME_BYTES) {
                onLog("stream: unsupported bitrate %d for %d Hz (frameBytes=%d)".format(bitrate, mode.sampleRate, frameBytes))
                return
            }
            // Size the packet buffer for the LARGEST rate the mode can use,
            // so adaptive bitrate never needs a reallocation.
            val rates = mode.bitrates.distinct().sorted()
            val maxFrame = rates.maxOf { enc.frameBytes(it) }
                .coerceAtLeast(frameBytes)
            // crossc and BlueCaster packetize low-rate UHQ as two SSC frames
            // per RTP packet; 584 kbps uses one. Reserve for the worst case.
            val out = ByteArray(12 + maxFrame * 2)
            val pcm = ShortArray(SscEncoder.FRAME_INPUT_INT16S)
            val pcmSecond = ShortArray(SscEncoder.FRAME_INPUT_INT16S)
            val pcmFloat = FloatArray(SscEncoder.FRAME_INPUT_INT16S)
            val pcmSecondFloat = FloatArray(SscEncoder.FRAME_INPUT_INT16S)
            val pcmInt32 = IntArray(SscEncoder.FRAME_INPUT_INT16S)
            val pcmSecondInt32 = IntArray(SscEncoder.FRAME_INPUT_INT16S)
            val widePcm = mode.bitsPerSample == 24
            var signed24Pcm = false
            var pcmLevelLogFrames = 0L
            val frameNs = 864_000_000_000L / mode.sampleRate // one SSC frame
            var seq = 0
            var ts = 0
            var topBitrate = bitrate
            var curBitrate = bitrate
            var lastAbrCheck = System.nanoTime()
            var underrunsAtCheck = 0L
            var cleanSince = System.nanoTime()
            // The configured/top rate starts with one frame per packet.
            // Only ABR fallback rungs may aggregate two UHQ frames.
            var nextDeadline = System.nanoTime() + frameNs
            onLog("stream start: %d Hz %d bps, %d B/frame, %.2f frames/s%s"
                .format(mode.sampleRate, bitrate, maxFrame, mode.sampleRate.toDouble() / 864,
                    if (adaptiveBitrate) ", adaptive" else ""))

            while (streaming.get()) {
                // PCM in
                val src = pcmSource
                signed24Pcm = widePcm && src?.supportsSigned24Pcm == true
                val firstFrameReady = if (signed24Pcm) {
                    src != null && src.readFrameInt32(pcmInt32)
                } else if (widePcm) {
                    src != null && src.readFrameFloat(pcmFloat)
                } else {
                    src != null && src.readFrame(pcm)
                }
                if (!firstFrameReady) {
                    if (signed24Pcm) pcmInt32.fill(0) else if (widePcm) pcmFloat.fill(0f) else pcm.fill(0)
                    underruns++
                    underrunCount = underruns
                    if (underruns % 555 == 1L) onLog("stream underrun #%d (silence padding)".format(underruns))
                }
                if (signed24Pcm && pcmLevelLogFrames++ % 128L == 0L) {
                    var min = Int.MAX_VALUE
                    var max = Int.MIN_VALUE
                    var peak = 0L
                    var sumSquares = 0.0
                    for (v in pcmInt32) {
                        if (v < min) min = v
                        if (v > max) max = v
                        val a = kotlin.math.abs(v.toLong())
                        if (a > peak) peak = a
                        sumSquares += v.toDouble() * v.toDouble()
                    }
                    val rms = kotlin.math.sqrt(sumSquares / pcmInt32.size)
                    onLog("SSC PCM input: ${mode.sampleRate} Hz, signed-24 min=$min max=$max peak=$peak rms=${"%.0f".format(rms)}; scale=${if (mode.sampleRate == 96000) "UHQ 24-bit" else "HiFi 24-to-16-bit"}")
                }
                // Adaptive bitrate bookkeeping (best effort, see property doc)
                if (adaptiveBitrate) {
                    val wanted = bitrate // UI may have changed it mid-stream
                    if (wanted != curBitrate && wanted in rates) {
                        topBitrate = wanted
                        curBitrate = wanted
                        cleanSince = System.nanoTime()
                        onLog("ABR: user selected %d kbps".format(curBitrate / 1000))
                    }
                    val now = System.nanoTime()
                    if (now - lastAbrCheck >= 500_000_000L) {
                        val newUnderruns = underruns - underrunsAtCheck
                        underrunsAtCheck = underruns
                        lastAbrCheck = now
                        val idx = rates.indexOf(curBitrate)
                        val queueDepth = hci.pendingAclPackets
                        val credits = hci.aclCreditsAvailable
                        val creditCapacity = hci.aclBufferCapacity.coerceAtLeast(1)
                        val congested = queueDepth >= 4 || credits <= 0
                        if ((newUnderruns > 0 || congested) && idx > 0) {
                            curBitrate = rates[idx - 1]
                            cleanSince = now
                            onLog("ABR: underruns +%d / ACL queue=%d credits=%d -> %d kbps"
                                .format(newUnderruns, queueDepth, credits, curBitrate / 1000))
                        } else if (congested) {
                            cleanSince = now
                            onLog("ABR: transport congested at minimum bitrate (queue=%d credits=%d)"
                                .format(queueDepth, credits))
                        } else if (newUnderruns == 0L && queueDepth == 0 &&
                            credits >= (creditCapacity / 2).coerceAtLeast(1) &&
                            now - cleanSince >= 3_000_000_000L && idx in 0 until rates.size - 1) {
                            curBitrate = rates[idx + 1]
                            cleanSince = now
                            onLog("ABR: clean 3 s / ACL queue empty -> %d kbps".format(curBitrate / 1000))
                        }
                    }
                }
                // Respect the peer's negotiated receive MTU. The media SDU is
                // RTP(12) + one or two complete SSC frames, with no extra payload header.
                val activeChannel = mediaChannel
                if (activeChannel == null) { onLog("stream: no media channel"); break }
                val maxSscPayload = activeChannel.peerMtu - 12
                fun packetFrames(rate: Int): Int = SscProtocol.framesPerPacket(
                    mode.sampleRate, topBitrate, rate, enc.frameBytes(rate), maxSscPayload
                )
                var framesPerPacket = packetFrames(curBitrate)
                if (enc.frameBytes(curBitrate) * framesPerPacket > maxSscPayload) {
                    val fittingRate = rates.filter {
                        enc.frameBytes(it) * packetFrames(it) <= maxSscPayload
                    }.maxOrNull()
                    if (fittingRate == null) {
                        onLog("stream: peer MTU %d cannot carry the smallest SSC packet".format(activeChannel.peerMtu))
                        break
                    }
                    if (fittingRate != curBitrate) {
                        curBitrate = fittingRate
                        framesPerPacket = packetFrames(curBitrate)
                        onLog("stream: peer MTU %d limits SSC bitrate to %d (%d frame(s)/packet)"
                            .format(activeChannel.peerMtu, curBitrate, framesPerPacket))
                    }
                }
                // Low-rate UHQ packets contain two 864-sample frames. Read and encode
                // the second frame only after the negotiated packet mode is known.
                if (framesPerPacket == 2) {
                    val secondFrameReady = if (signed24Pcm) {
                        src != null && src.readFrameInt32(pcmSecondInt32)
                    } else if (widePcm) {
                        src != null && src.readFrameFloat(pcmSecondFloat)
                    } else {
                        src != null && src.readFrame(pcmSecond)
                    }
                    if (!secondFrameReady) {
                        if (signed24Pcm) pcmSecondInt32.fill(0) else if (widePcm) pcmSecondFloat.fill(0f) else pcmSecond.fill(0)
                        underruns++
                        underrunCount = underruns
                    }
                }
                // Encode one or two frames back-to-back after the RTP header.
                streamBitrate = curBitrate
                val n = if (signed24Pcm && mode.sampleRate == 96000) {
                    // Linux SSC reference: UHQ receives right-justified signed 24-bit PCM.
                    enc.encodeS32(pcmInt32, 0, 24, curBitrate, out, 12)
                } else if (signed24Pcm) {
                    // HiFi: scale right-justified signed 24-bit PCM to the reference PCM16 level.
                    for (i in pcm.indices) pcm[i] = SscProtocol.signed24ToSigned16(pcmInt32[i])
                    enc.encode(pcm, 0, curBitrate, out, 12)
                } else if (widePcm && mode.sampleRate == 48000) {
                    // Float/resampled HiFi follows the same PCM16 input contract.
                    for (i in pcm.indices) pcm[i] = SscProtocol.normalizedFloatToSigned16(pcmFloat[i])
                    enc.encode(pcm, 0, curBitrate, out, 12)
                } else if (widePcm) {
                    enc.encodeFloat(pcmFloat, 0, curBitrate, out, 12)
                } else {
                    enc.encode(pcm, 0, curBitrate, out, 12)
                }
                if (n < 0) {
                    onLog("stream encode error %d".format(n))
                    break
                }
                val n2 = if (framesPerPacket == 2) {
                    if (signed24Pcm && mode.sampleRate == 96000) {
                        enc.encodeS32(pcmSecondInt32, 0, 24, curBitrate, out, 12 + n)
                    } else if (signed24Pcm) {
                        for (i in pcmSecond.indices) pcmSecond[i] = ((pcmSecondInt32[i] + 128) shr 8)
                            .coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort()
                        enc.encode(pcmSecond, 0, curBitrate, out, 12 + n)
                    } else if (widePcm) {
                        enc.encodeFloat(pcmSecondFloat, 0, curBitrate, out, 12 + n)
                    } else {
                        enc.encode(pcmSecond, 0, curBitrate, out, 12 + n)
                    }
                } else 0
                if (n2 < 0) {
                    onLog("stream second-frame encode error %d".format(n2))
                    break
                }
                // RTP header: v=2 p=0 x=0 cc=0 | pt=96 | seq | ts | ssrc=1
                out[0] = 0x80.toByte()
                out[1] = 0x60.toByte()
                out[2] = ((seq shr 8) and 0xFF).toByte()
                out[3] = (seq and 0xFF).toByte()
                out[4] = ((ts shr 24) and 0xFF).toByte()
                out[5] = ((ts shr 16) and 0xFF).toByte()
                out[6] = ((ts shr 8) and 0xFF).toByte()
                out[7] = (ts and 0xFF).toByte()
                out[8] = 0; out[9] = 0; out[10] = 0; out[11] = 1
                if (!l2cap.sendData(activeChannel, out.copyOfRange(0, 12 + n + n2))) {
                    onLog("stream: ACL send failed (adapter gone?)")
                    break
                }
                seq = (seq + 1) and 0xFFFF
                // Samsung's SSC RTP timestamp counts packets, not PCM samples.
                ts += SscProtocol.RTP_TIMESTAMP_STEP
                framesSent += framesPerPacket
                if (framesSent % 1111 == 0L) {
                    onLog("stream: %d frames, %d underruns".format(framesSent, underruns))
                }
                // Pace to the frame clock
                nextDeadline += frameNs * framesPerPacket
                val sleepNs = nextDeadline - System.nanoTime()
                if (sleepNs > 0) {
                    try { Thread.sleep(sleepNs / 1_000_000, (sleepNs % 1_000_000).toInt()) }
                    catch (_: InterruptedException) { break }
                } else {
                    nextDeadline = System.nanoTime() + frameNs * framesPerPacket // fell behind; resync
                }
            }
        } catch (e: Exception) {
            if (streaming.get()) onLog("stream error: ${e.message}")
        } finally {
            encoder?.close()
            streaming.set(false)
        }
    }

    // ------------------------------------------------------------------ link keys

    private fun keyName(addrHex: String) = "linkkey_" + addrHex.replace(":", "")

    private fun loadLinkKey(addrHex: String): ByteArray? {
        val s = keyPrefs.getString(keyName(addrHex), null) ?: return null
        return try {
            val bytes = ByteArray(s.length / 2) { s.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
            if (bytes.size == 16) bytes else null
        } catch (_: Exception) { null }
    }

    private fun storeLinkKey(addrHex: String, key: ByteArray) {
        keyPrefs.edit().putString(keyName(addrHex), key.joinToString("") { "%02X".format(it) }).apply()
    }


    // ------------------------------------------------------------------ helpers

    fun parseAddr(hex: String): ByteArray? = try {
        val parts = hex.trim().split(":")
        if (parts.size != 6) null
        else ByteArray(6) { parts[5 - it].trim().toInt(16).toByte() } // wire order: LSB first
    } catch (_: Exception) { null }

    /** Per-report layouts: standard Inquiry Result = 13 bytes; RSSI variant = 14. */
    private fun parseInquiryResults(p: ByteArray, withRssi: Boolean = false): List<ByteArray> {
        val addrs = mutableListOf<ByteArray>()
        if (p.isEmpty()) return addrs
        val n = p[0].toInt() and 0xFF
        // Standard Inquiry Result records are 13 bytes; Inquiry Result with RSSI adds 1.
        val recordSize = if (withRssi) 14 else 13
        var off = 1
        repeat(n) {
            if (off + recordSize > p.size) return@repeat
            addrs.add(p.copyOfRange(off, off + 13))
            off += recordSize
        }
        return addrs
    }
}