package com.ssc.transmitter

import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.TimeUnit

/**
 * Minimal AVDTP signalling for an A2DP SOURCE.
 *
 * Wire format verified against bumble/bumble/avdtp.py (upstream, 2026-12):
 *  - header byte0 = transaction<<4 | packetType<<2 | messageType
 *    messageType: 0=command, 1=general reject, 2=response accept, 3=response reject
 *  - single packet: [h, signalId, payload...]; fragmented: start adds packetCount
 *  - service capabilities: repeated [category, length, value...]
 *
 * Threading: [onSignallingData] is called from the HCI reader thread (via
 * L2cap). The blocking request/response API must only be called from the
 * orchestrator's own thread.
 */
class Avdtp(
    private val l2cap: L2cap,
    private val sigChannel: L2cap.Channel,
    private val onLog: (String) -> Unit,
) {
    companion object {
        const val SIG_DISCOVER = 0x01
        const val SIG_GET_CAPABILITIES = 0x02
        const val SIG_SET_CONFIGURATION = 0x03
        const val SIG_GET_CONFIGURATION = 0x04
        const val SIG_RECONFIGURE = 0x05
        const val SIG_OPEN = 0x06
        const val SIG_START = 0x07
        const val SIG_CLOSE = 0x08
        const val SIG_SUSPEND = 0x09
        const val SIG_ABORT = 0x0A
        const val SIG_GET_ALL_CAPABILITIES = 0x0C
        const val SIG_DELAY_REPORT = 0x0D

        const val CAT_MEDIA_TRANSPORT = 0x01
        const val CAT_MEDIA_CODEC = 0x07

        const val MEDIA_TYPE_AUDIO = 0x00
        const val TSEP_SNK = 0x01

        const val TIMEOUT_S = 8L
    }

    data class SeidInfo(val seid: Int, val inUse: Boolean, val mediaType: Int, val isSink: Boolean)

    data class Cap(val category: Int, val value: ByteArray) {
        override fun equals(other: Any?) = other is Cap && category == other.category && value.contentEquals(other.value)
        override fun hashCode() = 31 * category + value.contentHashCode()
    }

    class Msg(val label: Int, val msgType: Int, val signal: Int, val payload: ByteArray)
    data class LocalStream(val intSeid: Int, val config: List<Cap>, val caps: List<Cap>)
    data class PeerEvent(val kind: String, val seid: Int = 0, val delay: Int = 0)

    @Volatile private var localStream: LocalStream? = null
    @Volatile var onPeerEvent: ((PeerEvent) -> Unit)? = null

    fun setLocalStream(intSeid: Int, config: List<Cap>, caps: List<Cap>) {
        require(intSeid in 1..0x3E)
        localStream = LocalStream(intSeid, config.toList(), caps.toList())
    }

    private val inbox = ArrayBlockingQueue<Msg>(32)
    private var nextLabel = 1
    private var assembled: ByteArray? = null
    private var assembledLabel = -1
    private var assembledMsgType = -1
    private var expectedPackets = 0
    private var gotPackets = 0

    /** Feed one AVDTP signaling SDU. Mirrors crossc's strict single/start/continue/end
     * reassembly and handles peer-initiated commands instead of silently queueing them
     * as if they were responses. Called serially from the HCI reader thread. */
    fun onSignallingData(data: ByteArray) {
        if (data.isEmpty()) {
            onLog("AVDTP RX: empty SDU")
            return
        }
        val h = data[0].toInt() and 0xFF
        val label = h ushr 4
        val packetType = (h ushr 2) and 3
        val msgType = h and 3
        onLog("AVDTP RX raw len=%d: %s".format(data.size,
            data.joinToString(" ") { "%02X".format(it) }))

        fun dispatch(signal: Int, payload: ByteArray) {
            val msg = Msg(label, msgType, signal, payload)
            if (msgType == 0) {
                handlePeerCommand(msg)
            } else if (!inbox.offer(msg)) {
                onLog("AVDTP RX inbox full; dropping label=%d signal=0x%02X".format(label, signal))
            }
        }

        when (packetType) {
            0 -> {
                // A new single-packet message abandons any stale partial message.
                assembled = null
                assembledLabel = -1
                assembledMsgType = -1
                expectedPackets = 0
                gotPackets = 0
                if (msgType == 1) {
                    // General Reject has no signal identifier.
                    val msg = Msg(label, msgType, -1, ByteArray(0))
                    if (!inbox.offer(msg)) onLog("AVDTP RX inbox full; dropping General Reject")
                } else {
                    if (data.size < 2) {
                        onLog("AVDTP RX malformed single packet: missing signal ID")
                        return
                    }
                    dispatch(data[1].toInt() and 0x3F, data.copyOfRange(2, data.size))
                }
            }
            1 -> {
                assembled = null
                if (data.size < 3) {
                    onLog("AVDTP RX malformed Start packet")
                    return
                }
                val count = data[1].toInt() and 0xFF
                if (count < 2) {
                    onLog("AVDTP RX invalid fragment packet count=%d".format(count))
                    return
                }
                assembledLabel = label
                assembledMsgType = msgType
                expectedPackets = count
                gotPackets = 1
                // The signal ID is the first byte of the reassembled message body.
                assembled = data.copyOfRange(2, data.size)
            }
            2, 3 -> {
                val partial = assembled
                if (data.size < 2 || partial == null ||
                    label != assembledLabel || msgType != assembledMsgType) {
                    onLog("AVDTP RX unexpected fragment label=%d type=%d".format(label, msgType))
                    assembled = null
                    assembledLabel = -1
                    assembledMsgType = -1
                    expectedPackets = 0
                    gotPackets = 0
                    return
                }
                val joined = partial + data.copyOfRange(1, data.size)
                val nextCount = gotPackets + 1
                val isEnd = packetType == 3
                if (nextCount > expectedPackets || isEnd != (nextCount == expectedPackets)) {
                    onLog("AVDTP RX fragment count mismatch label=%d expected=%d got=%d end=%b"
                        .format(label, expectedPackets, nextCount, isEnd))
                    assembled = null
                    assembledLabel = -1
                    assembledMsgType = -1
                    expectedPackets = 0
                    gotPackets = 0
                    return
                }
                gotPackets = nextCount
                if (isEnd) {
                    if (joined.isEmpty()) {
                        onLog("AVDTP RX fragmented message missing signal ID")
                    } else {
                        dispatch(joined[0].toInt() and 0x3F, joined.copyOfRange(1, joined.size))
                    }
                    assembled = null
                    assembledLabel = -1
                    assembledMsgType = -1
                    expectedPackets = 0
                    gotPackets = 0
                } else {
                    assembled = joined
                }
            }
        }
    }

    /** Reply to commands initiated by the sink. This mirrors crossc's peer
     * endpoint: it exposes our configured source SEP, answers configuration
     * queries, handles DELAYREPORT and stream state, and rejects unsupported
     * commands with the signal-specific AVDTP payload shape. */
    private fun handlePeerCommand(msg: Msg) {
        val stream = localStream
        if (stream == null) {
            refusePeerCommand(msg)
            return
        }

        fun seidAt(index: Int = 0): Int? {
            if (msg.payload.size <= index) return null
            val raw = msg.payload[index].toInt() and 0xFF
            if ((raw and 0x03) != 0) return null
            val seid = raw ushr 2
            return seid.takeIf { it in 1..0x3E }
        }
        fun accept(payload: ByteArray = byteArrayOf(), event: PeerEvent? = null) {
            val pdu = byteArrayOf(((msg.label shl 4) or 2).toByte(), msg.signal.toByte()) + payload
            val sent = l2cap.sendData(sigChannel, pdu)
            onLog("AVDTP <- peer sig=0x%02X ACCEPT len=%d queued=%b".format(msg.signal, payload.size, sent))
            if (sent && event != null) onPeerEvent?.invoke(event)
        }
        fun reject(payload: ByteArray) {
            val pdu = byteArrayOf(((msg.label shl 4) or 3).toByte(), msg.signal.toByte()) + payload
            val sent = l2cap.sendData(sigChannel, pdu)
            onLog("AVDTP <- peer sig=0x%02X REJECT %s queued=%b".format(
                msg.signal, payload.joinToString(" ") { "%02X".format(it) }, sent))
        }
        fun generalReject() {
            val sent = l2cap.sendData(sigChannel, byteArrayOf(((msg.label shl 4) or 1).toByte()))
            onLog("AVDTP <- peer sig=0x%02X GENERAL REJECT queued=%b".format(msg.signal, sent))
        }
        fun encodeCaps(caps: List<Cap>): ByteArray {
            var out = ByteArray(0)
            for (cap in caps) {
                if (cap.value.size > 255) throw IllegalArgumentException("capability too long")
                out += byteArrayOf(cap.category.toByte(), cap.value.size.toByte()) + cap.value
            }
            return out
        }

        when (msg.signal) {
            SIG_DELAY_REPORT -> {
                if (msg.payload.size != 3) {
                    reject(byteArrayOf(0x11))
                    return
                }
                val seid = seidAt()
                if (seid == null) {
                    reject(byteArrayOf(0x12))
                    return
                }
                val delay = ((msg.payload[1].toInt() and 0xFF) shl 8) or
                    (msg.payload[2].toInt() and 0xFF)
                accept(event = PeerEvent("delay", seid, delay))
            }
            SIG_DISCOVER -> {
                // Our local SEP is an audio source (TSEP=0), currently in use.
                val sep = byteArrayOf(((stream.intSeid shl 2) or 0x02).toByte(), 0x00)
                accept(sep)
            }
            SIG_GET_CONFIGURATION, SIG_GET_CAPABILITIES, SIG_GET_ALL_CAPABILITIES -> {
                val seid = seidAt()
                if (seid != stream.intSeid) {
                    reject(byteArrayOf(0x12)) // BAD_ACP_SEID
                    return
                }
                val caps = when (msg.signal) {
                    SIG_GET_CONFIGURATION -> stream.config
                    SIG_GET_CAPABILITIES -> stream.caps.filterNot { it.category == 0x08 }
                    else -> stream.caps
                }
                try { accept(encodeCaps(caps)) }
                catch (_: Exception) { reject(byteArrayOf(0x19)) }
            }
            SIG_START, SIG_SUSPEND -> {
                if (msg.payload.isEmpty()) {
                    reject(byteArrayOf(0x04, 0x12))
                    return
                }
                val other = msg.payload.firstOrNull { raw ->
                    val value = raw.toInt() and 0xFF
                    (value and 0x03) != 0 || (value ushr 2) != stream.intSeid
                }
                if (other != null) {
                    reject(byteArrayOf(other, 0x12))
                    return
                }
                accept(event = PeerEvent(if (msg.signal == SIG_START) "started" else "suspended"))
            }
            SIG_CLOSE -> accept(event = PeerEvent("closed"))
            SIG_ABORT -> accept(event = PeerEvent("aborted"))
            SIG_SET_CONFIGURATION, SIG_RECONFIGURE ->
                reject(byteArrayOf(0x00, 0x19)) // NOT_SUPPORTED_COMMAND
            SIG_OPEN -> reject(byteArrayOf(0x19))
            else -> generalReject()
        }
    }

    /** Before SET_CONFIGURATION, refuse peer commands just as crossc does.
     * ABORT is the exception: AVDTP defines no ABORT reject, so accept it. */
    private fun refusePeerCommand(msg: Msg) {
        fun reject(payload: ByteArray) {
            val pdu = byteArrayOf(((msg.label shl 4) or 3).toByte(), msg.signal.toByte()) + payload
            val sent = l2cap.sendData(sigChannel, pdu)
            onLog("AVDTP <- pre-stream sig=0x%02X REJECT queued=%b".format(msg.signal, sent))
        }
        when (msg.signal) {
            SIG_ABORT -> {
                val sent = l2cap.sendData(sigChannel,
                    byteArrayOf(((msg.label shl 4) or 2).toByte(), msg.signal.toByte()))
                if (sent) onPeerEvent?.invoke(PeerEvent("aborted"))
            }
            SIG_SET_CONFIGURATION, SIG_RECONFIGURE -> reject(byteArrayOf(0x00, 0x19))
            SIG_START, SIG_SUSPEND -> reject(byteArrayOf(msg.payload.firstOrNull() ?: 0x04, 0x19))
            in SIG_DISCOVER..SIG_GET_ALL_CAPABILITIES -> reject(byteArrayOf(0x19))
            SIG_DELAY_REPORT -> reject(byteArrayOf(0x19))
            else -> {
                val sent = l2cap.sendData(sigChannel, byteArrayOf(((msg.label shl 4) or 1).toByte()))
                onLog("AVDTP <- pre-stream sig=0x%02X GENERAL REJECT queued=%b".format(msg.signal, sent))
            }
        }
    }

    private fun send(signal: Int, payload: ByteArray): Int {
        val label = nextLabel.also { nextLabel = if (it >= 15) 1 else it + 1 }
        val pdu = ByteArray(2 + payload.size)
        pdu[0] = ((label shl 4) or (0 shl 2) or 0).toByte() // command, single packet
        pdu[1] = signal.toByte()
        System.arraycopy(payload, 0, pdu, 2, payload.size)
        onLog("AVDTP -> [%d] sig=0x%02X %s".format(label, signal, payload.hex()))
        if (!l2cap.sendData(sigChannel, pdu)) {
            throw IllegalStateException("failed to send AVDTP signal 0x%02X".format(signal))
        }
        return label
    }

    private fun request(signal: Int, payload: ByteArray, name: String): Msg {
        val label = send(signal, payload)
        val deadline = System.currentTimeMillis() + TIMEOUT_S * 1000
        while (System.currentTimeMillis() < deadline) {
            val remaining = deadline - System.currentTimeMillis()
            if (remaining <= 0) break
            val msg = try { inbox.poll(remaining, TimeUnit.MILLISECONDS) } catch (e: InterruptedException) { null } ?: continue
            // Responses must match both the transaction label and signal ID.
            // Without this, a stale/late response can falsely accept a later command.
            if (msg.label != label) {
                onLog("AVDTP: ignoring response label=%d; waiting for label=%d".format(msg.label, label))
                continue
            }
            if (msg.msgType == 1) {
                onLog("AVDTP <- [%d] %s GENERAL REJECT".format(label, name))
                throw AvdtpReject(name, -1)
            }
            if (msg.signal != signal) {
                onLog("AVDTP: ignoring signal=0x%02X for transaction %d; expected 0x%02X"
                    .format(msg.signal, label, signal))
                continue
            }
            if (msg.msgType == 3) {
                val error = msg.payload.getOrNull(0)?.toInt()?.and(0xFF) ?: 0
                onLog("AVDTP <- [%d] %s REJECT code=0x%02X".format(label, name, error))
                throw AvdtpReject(name, error)
            }
            if (msg.msgType == 2) {
                onLog("AVDTP <- [%d] %s ACCEPT %s".format(label, name, msg.payload.hex()))
                return msg
            }
            // Incoming commands are not responses to this request.
        }
        throw AvdtpTimeout(name)
    }

    class AvdtpReject(val name: String, val code: Int) : Exception("$name reject code=0x%02X".format(code))
    class AvdtpTimeout(val name: String) : Exception("$name timeout")

    // ---- high-level API (blocking; orchestrator thread only) ----

    fun discover(): List<SeidInfo> {
        val msg = request(SIG_DISCOVER, ByteArray(0), "Discover")
        val out = mutableListOf<SeidInfo>()
        if (msg.payload.isEmpty() || msg.payload.size % 2 != 0) {
            throw IllegalStateException("malformed DISCOVER response length=${msg.payload.size}")
        }
        var i = 0
        while (i < msg.payload.size) {
            val b0 = msg.payload[i].toInt() and 0xFF
            val b1 = msg.payload[i + 1].toInt() and 0xFF
            val remoteSeid = b0 shr 2
            if (remoteSeid !in 1..0x3E) {
                throw IllegalStateException("DISCOVER returned invalid SEID 0x%02X".format(remoteSeid))
            }
            out.add(SeidInfo(
                seid = remoteSeid,
                inUse = (b0 shr 1) and 1 != 0,
                mediaType = b1 shr 4,
                isSink = ((b1 shr 3) and 1) == TSEP_SNK,
            ))
            i += 2
        }
        return out
    }

    fun getCapabilities(seid: Int): List<Cap> {
        val msg = request(SIG_GET_CAPABILITIES, byteArrayOf((seid shl 2).toByte()), "GetCaps(seid=%d)".format(seid))
        return parseCapabilities(msg.payload)
    }

    private fun parseCapabilities(p: ByteArray): List<Cap> {
        val out = mutableListOf<Cap>()
        var off = 0
        while (off < p.size) {
            if (off + 2 > p.size) {
                throw IllegalStateException("truncated AVDTP capability header at offset $off")
            }
            val cat = p[off].toInt() and 0xFF
            val len = p[off + 1].toInt() and 0xFF
            val end = off + 2 + len
            if (end > p.size) {
                throw IllegalStateException("AVDTP capability 0x%02X overruns payload: len=%d remaining=%d"
                    .format(cat, len, p.size - off - 2))
            }
            out.add(Cap(cat, p.copyOfRange(off + 2, end)))
            off = end
        }
        return out
    }

    fun setConfiguration(acpSeid: Int, intSeid: Int, caps: List<Cap>): Msg {
        val capBytes = caps.fold(ByteArray(0)) { acc, c ->
            acc + byteArrayOf(c.category.toByte(), c.value.size.toByte()) + c.value
        }
        val payload = byteArrayOf((acpSeid shl 2).toByte(), (intSeid shl 2).toByte()) + capBytes
        return request(SIG_SET_CONFIGURATION, payload, "SetConfig(acp=%d,int=%d)".format(acpSeid, intSeid))
    }

    fun getConfiguration(seid: Int): List<Cap> {
        val msg = request(SIG_GET_CONFIGURATION, byteArrayOf((seid shl 2).toByte()),
            "GetConfiguration(seid=%d)".format(seid))
        return parseCapabilities(msg.payload)
    }

    /** Some sinks answer Get_Capabilities with a reduced set; the full vendor
     *  codec list only appears in the Get_All_Capabilities response. */
    fun getAllCapabilities(seid: Int): List<Cap> {
        val msg = request(SIG_GET_ALL_CAPABILITIES, byteArrayOf((seid shl 2).toByte()),
            "GetAllCaps(seid=%d)".format(seid))
        return parseCapabilities(msg.payload)
    }

    fun open(seid: Int): Msg = request(SIG_OPEN, byteArrayOf((seid shl 2).toByte()), "Open(seid=%d)".format(seid))

    fun start(seid: Int): Msg = request(SIG_START, byteArrayOf((seid shl 2).toByte()), "Start(seid=%d)".format(seid))

    fun suspend(seid: Int): Msg = request(SIG_SUSPEND, byteArrayOf((seid shl 2).toByte()), "Suspend(seid=%d)".format(seid))

    fun close(seid: Int): Msg = request(SIG_CLOSE, byteArrayOf((seid shl 2).toByte()), "Close(seid=%d)".format(seid))

    private fun ByteArray.hex(): String = joinToString(" ") { "%02X".format(it) }
}