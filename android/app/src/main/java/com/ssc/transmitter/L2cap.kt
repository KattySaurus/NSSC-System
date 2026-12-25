package com.ssc.transmitter

import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Minimal L2CAP classic (BR/EDR) layer for the A2DP source:
 * signaling channel (fixed CID 0x0001) + dynamic channels (AVDTP signaling/media).
 *
 * Threading: [onAclData] is called from the HCI reader thread. All callbacks
 * fire on that thread; consumers must hand off to their own thread.
 */
class L2cap(private val onLog: (String) -> Unit) {

    companion object {
        const val CID_SIGNALLING = 0x0001
        const val PSM_SDP = 0x0001
        const val PSM_AVdtp = 0x0019 // AVDTP signaling AND (per Bumble) media channels
        const val PSM_AVdtpMediaAlt = 0x001A // fallback attempt if 0x0019 is refused

        const val CMD_REJECT = 0x01
        const val CMD_CONNECT_REQ = 0x02
        const val CMD_CONNECT_RSP = 0x03
        const val CMD_CONFIG_REQ = 0x04
        const val CMD_CONFIG_RSP = 0x05
        const val CMD_DISCONN_REQ = 0x06
        const val CMD_DISCONN_RSP = 0x07
        const val CMD_ECHO_REQ = 0x08
        const val CMD_ECHO_RSP = 0x09

        const val OPT_MTU = 0x01
        const val RESULT_SUCCESS = 0x0000
        const val DEFAULT_MTU = 672 // BR/EDR default when no MTU option is exchanged
        // The adapter reports an HCI ACL data MTU of 1021 bytes. An L2CAP SDU
        // occupies that ACL payload after its 4-byte L2CAP header.
        const val MAX_OUTGOING_MTU = 1017
        // crossc's Buds4 Pro air capture reports a 1005-byte AVDTP media MTU.
        const val MAX_MEDIA_MTU = 1005
    }

    class Channel(
        val localCid: Int,
        val remoteCid: Int,
        // Independent directional limits: peerMtu limits our outgoing SDUs;
        // localMtu limits incoming SDUs accepted by this device.
        @Volatile var peerMtu: Int = DEFAULT_MTU,
        @Volatile var localMtu: Int = DEFAULT_MTU,
        @Volatile var isOpen: Boolean = false,
    ) {
        private val peerConfigLatch = CountDownLatch(1)
        @Volatile var peerConfigured: Boolean = false
            private set

        internal fun markPeerConfigured() {
            peerConfigured = true
            peerConfigLatch.countDown()
        }

        fun awaitPeerConfiguration(timeoutMs: Long): Boolean =
            peerConfigLatch.await(timeoutMs, TimeUnit.MILLISECONDS)
    }

    interface Callback {
        fun onChannelData(ch: Channel, data: ByteArray)
        fun onChannelClosed(ch: Channel)
        fun onSignallingData(data: ByteArray)
    }

    @Volatile private var cb: Callback? = null
    private val channels = ConcurrentHashMap<Int, Channel>() // localCid -> channel (incoming L2CAP CID is ours)
    private var nextScid = 0x0040
    private var nextIdent = 1
    @Volatile private var sendAcl: ((handle: Int, l2capPdu: ByteArray) -> Boolean)? = null
    @Volatile private var handle: Int = -1

    private class PendingConnect(val psm: Int, val scid: Int, val callback: (Channel?, String?) -> Unit)
    private val pendingConnect = ConcurrentHashMap<Int, PendingConnect>()
    // A Configure Response SCID is our local CID, paired with the DCID we put in the request.
    private class PendingConfig(val localCid: Int, val remoteCid: Int, val callback: (Boolean, Int) -> Unit)
    private val pendingConfig = ConcurrentHashMap<Int, PendingConfig>()

    fun attach(h: Int, send: (Int, ByteArray) -> Boolean, callback: Callback) {
        handle = h
        sendAcl = send
        cb = callback
    }

    /** The ACL handle is learned from the first incoming ACL packet. */
    fun setHandle(h: Int) {
        if (handle != h) {
            handle = h
            onLog("L2CAP handle set to 0x%04X".format(h))
        }
    }

    fun detach() {
        channels.clear()
        pendingConnect.clear()
        pendingConfig.clear()
        cb = null
        sendAcl = null
    }

    private fun nextIdent(): Int = nextIdent++.and(0xFF).let { if (it == 0) 1 else it }

    // ------------------------------------------------------------------ TX

    /** Send an L2CAP signalling PDU on the given CID (fixed signalling CID 0x0001). */
    private fun sendSignallingPdu(onCid: Int, code: Int, ident: Int, payload: ByteArray): Boolean {
        val pdu = ByteArray(4 + payload.size)
        pdu[0] = code.toByte()
        pdu[1] = ident.toByte()
        pdu[2] = payload.size.toByte()
        pdu[3] = 0
        System.arraycopy(payload, 0, pdu, 4, payload.size)
        val sent = sendL2cap(onCid, pdu)
        onLog("L2CAP TX signalling code=0x%02X ident=%d cid=0x%04X len=%d queued=%b bytes=%s"
            .format(code, ident, onCid, pdu.size, sent,
                pdu.joinToString(" ") { "%02X".format(it) }))
        return sent
    }

    private fun sendL2cap(cid: Int, l2capPayload: ByteArray): Boolean {
        val pdu = ByteArray(4 + l2capPayload.size)
        pdu[0] = (l2capPayload.size and 0xFF).toByte()
        pdu[1] = ((l2capPayload.size shr 8) and 0xFF).toByte()
        pdu[2] = (cid and 0xFF).toByte()
        pdu[3] = ((cid shr 8) and 0xFF).toByte()
        System.arraycopy(l2capPayload, 0, pdu, 4, l2capPayload.size)
        val sent = sendAcl?.invoke(handle, pdu) ?: false
        onLog("L2CAP TX PDU handle=0x%04X cid=0x%04X len=%d queued=%b bytes=%s"
            .format(handle, cid, pdu.size, sent,
                pdu.joinToString(" ") { "%02X".format(it) }))
        return sent
    }

    fun connect(psm: Int, callback: (Channel?, String?) -> Unit) {
        val scid = nextScid.also { nextScid = if (it >= 0x007F) 0x0040 else it + 1 }
        val ident = nextIdent()
        pendingConnect[ident] = PendingConnect(psm, scid, callback)
        val payload = ByteArray(4)
        payload[0] = (psm and 0xFF).toByte()
        payload[1] = ((psm shr 8) and 0xFF).toByte()
        payload[2] = (scid and 0xFF).toByte()
        payload[3] = ((scid shr 8) and 0xFF).toByte()
        onLog("L2CAP -> ConnReq psm=0x%04X scid=0x%04X ident=%d".format(psm, scid, ident))
        if (!sendSignallingPdu(CID_SIGNALLING, CMD_CONNECT_REQ, ident, payload)) {
            pendingConnect.remove(ident)
            callback(null, "send failed")
        }
    }

    /** Send a Configuration Request (MTU) on a channel and await the response.
     *  Wire (bumble l2cap.py L2CAP_Configure_Request): destination_cid(2) +
     *  flags(2) + options. Identifier lives in the command header. */
    fun configure(ch: Channel, mtu: Int, callback: (Boolean, Int) -> Unit) {
        val ident = nextIdent()
        val opt = ByteArray(4)
        opt[0] = OPT_MTU.toByte()
        opt[1] = 2
        opt[2] = (mtu and 0xFF).toByte()
        opt[3] = ((mtu shr 8) and 0xFF).toByte()
        val body = ByteArray(4 + opt.size)
        body[0] = (ch.remoteCid and 0xFF).toByte()      // destination CID on peer
        body[1] = ((ch.remoteCid shr 8) and 0xFF).toByte()
        body[2] = 0                                     // flags LE
        body[3] = 0
        System.arraycopy(opt, 0, body, 4, opt.size)
        pendingConfig[ident] = PendingConfig(ch.localCid, ch.remoteCid) { ok, peerMtu -> callback(ok, peerMtu) }
        onLog("L2CAP -> ConfigReq ident=%d peerCid=0x%04X mtu=%d".format(ident, ch.remoteCid, mtu))
        if (!sendSignallingPdu(CID_SIGNALLING, CMD_CONFIG_REQ, ident, body)) {
            pendingConfig.remove(ident)
            callback(false, 0)
        }
    }

    fun sendData(ch: Channel, data: ByteArray): Boolean = sendL2cap(ch.remoteCid, data)

    /** Wire (bumble L2CAP_Disconnection_Request): destination_cid(2) + source_cid(2). */
    fun disconnect(ch: Channel) {
        val ident = nextIdent()
        val payload = ByteArray(4)
        payload[0] = (ch.remoteCid and 0xFF).toByte()      // destination = peer CID
        payload[1] = ((ch.remoteCid shr 8) and 0xFF).toByte()
        payload[2] = (ch.localCid and 0xFF).toByte()       // source = our CID
        payload[3] = ((ch.localCid shr 8) and 0xFF).toByte()
        sendSignallingPdu(CID_SIGNALLING, CMD_DISCONN_REQ, ident, payload)
        channels.remove(ch.localCid)
        cb?.onChannelClosed(ch)
    }

    // ------------------------------------------------------------------ RX

    fun onAclData(h: Int, aclPayload: ByteArray) {
        if (h != handle) return
        if (aclPayload.size < 4) return
        val len = (aclPayload[0].toInt() and 0xFF) or ((aclPayload[1].toInt() and 0xFF) shl 8)
        val cid = (aclPayload[2].toInt() and 0xFF) or ((aclPayload[3].toInt() and 0xFF) shl 8)
        if (aclPayload.size < 4 + len) {
            onLog("L2CAP RX short: len=%d have=%d".format(len, aclPayload.size - 4))
            return
        }
        val body = aclPayload.copyOfRange(4, 4 + len)
        if (cid == CID_SIGNALLING) {
            handleSignalling(body)
        } else {
            val ch = channels[cid]
            if (ch != null) {
                // Keep small dynamic-channel packets visible in the trace. In
                // particular, this catches AVDTP responses addressed to an
                // unexpected local CID instead of silently losing them.
                // Media payloads are intentionally omitted here; their headers
                // and timing belong in a dedicated playback capture.
                if (body.size <= 256) {
                    onLog("L2CAP RX dynamic localCid=0x%04X remoteCid=0x%04X len=%d bytes=%s"
                        .format(ch.localCid, ch.remoteCid, body.size,
                            body.joinToString(" ") { "%02X".format(it) }))
                }
                cb?.onChannelData(ch, body)
            } else {
                onLog("L2CAP RX unknown dynamic CID=0x%04X len=%d bytes=%s"
                    .format(cid, body.size,
                        if (body.size <= 256) body.joinToString(" ") { "%02X".format(it) }
                        else body.take(32).joinToString(" ") { "%02X".format(it) } + " ..."))
            }
        }
    }

    /**
     * A BR/EDR signalling SDU may contain several concatenated commands.
     * Parse each command by its own length; rejecting the whole SDU when a
     * second command follows breaks otherwise valid bundled signalling.
     */
    private fun handleSignalling(p: ByteArray) {
        var offset = 0
        while (offset < p.size) {
            val remaining = p.size - offset
            if (remaining < 4) {
                onLog("L2CAP signalling malformed trailing bytes=%d".format(remaining))
                return
            }
            val code = p[offset].toInt() and 0xFF
            val ident = p[offset + 1].toInt() and 0xFF
            val len = (p[offset + 2].toInt() and 0xFF) or
                ((p[offset + 3].toInt() and 0xFF) shl 8)
            if (len > remaining - 4) {
                onLog("L2CAP signalling truncated code=0x%02X ident=%d declared=%d available=%d"
                    .format(code, ident, len, remaining - 4))
                return
            }
            val body = p.copyOfRange(offset + 4, offset + 4 + len)
            handleSignallingCommand(code, ident, body)
            offset += 4 + len
        }
    }

    private fun handleSignallingCommand(code: Int, ident: Int, body: ByteArray) {
        when (code) {
            CMD_CONNECT_RSP -> {
                val pending = pendingConnect.remove(ident)
                if (pending == null) {
                    onLog("L2CAP <- ConnRsp ident=%d (no pending)".format(ident))
                    return
                }
                // Wire (bumble L2CAP_Connection_Response): dcid(2) scid(2) result(2) status(2)
                if (body.size < 8) { pending.callback(null, "short rsp"); return }
                val dcid = (body[0].toInt() and 0xFF) or ((body[1].toInt() and 0xFF) shl 8)
                val scid = (body[2].toInt() and 0xFF) or ((body[3].toInt() and 0xFF) shl 8)
                val result = (body[4].toInt() and 0xFF) or ((body[5].toInt() and 0xFF) shl 8)
                onLog("L2CAP <- ConnRsp psm=0x%04X result=0x%04X dcid=0x%04X scid=0x%04X"
                    .format(pending.psm, result, dcid, scid))
                if (result != RESULT_SUCCESS) {
                    pending.callback(null, "result=0x%04X".format(result))
                    return
                }
                if (scid != pending.scid || dcid < 0x0040) {
                    pending.callback(null, "CID mismatch: expected SCID=0x%04X, got SCID=0x%04X DCID=0x%04X"
                        .format(pending.scid, scid, dcid))
                    return
                }
                val ch = Channel(scid, dcid)
                channels[scid] = ch
                pending.callback(ch, null)
            }
            CMD_CONFIG_REQ -> {
                // Configure Request is carried on the fixed BR/EDR signalling CID (0x0001).
                // Its destination CID identifies our local dynamic channel.
                if (body.size < 4) return
                val destCid = (body[0].toInt() and 0xFF) or ((body[1].toInt() and 0xFF) shl 8)
                val requestFlags = (body[2].toInt() and 0xFF) or ((body[3].toInt() and 0xFF) shl 8)
                val continuation = (requestFlags and 0x0001) != 0
                val options = body.copyOfRange(4, body.size)
                val ch = channels[destCid]
                var result = if (ch != null) RESULT_SUCCESS else 0x0002 // invalid destination CID
                var peerReceiveMtu: Int? = null
                var optionError = false
                var unknownMandatory = false
                if (ch != null) {
                    var off = 0
                    while (off < options.size) {
                        if (off + 2 > options.size) {
                            optionError = true
                            break
                        }
                        val typeByte = options[off].toInt() and 0xFF
                        val optionLength = options[off + 1].toInt() and 0xFF
                        val end = off + 2 + optionLength
                        if (end > options.size) {
                            optionError = true
                            break
                        }
                        val type = typeByte and 0x7F
                        when (type) {
                            OPT_MTU -> {
                                if (optionLength != 2) optionError = true
                                else {
                                    val mtu = (options[off + 2].toInt() and 0xFF) or
                                        ((options[off + 3].toInt() and 0xFF) shl 8)
                                    if (mtu < 48) optionError = true else peerReceiveMtu = mtu
                                }
                            }
                            else -> if ((typeByte and 0x80) == 0) unknownMandatory = true
                        }
                        off = end
                    }
                    if (optionError) result = 0x0001 // unacceptable parameters
                    else if (unknownMandatory) result = 0x0003 // unknown mandatory option
                    // The MTU in the peer's request is the peer's receive limit:
                    // it constrains our outgoing SDUs only.
                    if (result == RESULT_SUCCESS && peerReceiveMtu != null) {
                        ch.peerMtu = peerReceiveMtu!!
                    }
                }
                // The response C bit mirrors the request C bit. A final C=0
                // request completes this direction only after a successful reply.
                val responseFlags = requestFlags and 0x0001
                // Advertise our own receive MTU, independently of the peer's MTU.
                // A positive response reports the actual MTU for the
                // request direction: the peer's receive MTU capped by our
                // outgoing SDU capability. This is not our incoming MTU.
                val responseMtu = if (result == RESULT_SUCCESS && peerReceiveMtu != null)
                    minOf(peerReceiveMtu!!, MAX_OUTGOING_MTU) else null
                val responseOptions = responseMtu?.let { mtu -> byteArrayOf(
                    OPT_MTU.toByte(), 0x02, mtu.toByte(), (mtu shr 8).toByte()
                ) } ?: byteArrayOf()
                val resp = byteArrayOf(
                    (destCid and 0xFF).toByte(), ((destCid shr 8) and 0xFF).toByte(),
                    (responseFlags and 0xFF).toByte(), ((responseFlags shr 8) and 0xFF).toByte(),
                    (result and 0xFF).toByte(), ((result shr 8) and 0xFF).toByte()) + responseOptions
                val sent = sendSignallingPdu(CID_SIGNALLING, CMD_CONFIG_RSP, ident, resp)
                if (sent && ch != null && result == RESULT_SUCCESS && !continuation) {
                    ch.markPeerConfigured()
                }
                onLog("L2CAP <- ConfigReq ident=%d localCid=0x%04X flags=0x%04X continuation=%b options=%s result=0x%04X"
                    .format(ident, destCid, requestFlags, continuation,
                        options.joinToString(" ") { "%02X".format(it) }, result))
            }
            CMD_CONFIG_RSP -> {
                // Wire (bumble L2CAP_Configure_Response): source_cid(2) flags(2) result(2) options
                if (body.size < 6) return
                val sourceCid = (body[0].toInt() and 0xFF) or ((body[1].toInt() and 0xFF) shl 8)
                val flags = (body[2].toInt() and 0xFF) or ((body[3].toInt() and 0xFF) shl 8)
                val result = (body[4].toInt() and 0xFF) or ((body[5].toInt() and 0xFF) shl 8)
                var theirMtu = 0
                var optionsMalformed = false
                var off = 6
                while (off < body.size) {
                    if (off + 2 > body.size) { optionsMalformed = true; break }
                    val typeByte = body[off].toInt() and 0xFF
                    val optionLength = body[off + 1].toInt() and 0xFF
                    if (off + 2 + optionLength > body.size) { optionsMalformed = true; break }
                    if ((typeByte and 0x7F) == OPT_MTU) {
                        if (optionLength != 2) optionsMalformed = true
                        else {
                            theirMtu = (body[off + 2].toInt() and 0xFF) or
                                ((body[off + 3].toInt() and 0xFF) shl 8)
                            if (theirMtu < 48) optionsMalformed = true
                        }
                    } else if ((typeByte and 0x80) == 0) {
                        optionsMalformed = true
                    }
                    off += 2 + optionLength
                }
                onLog("L2CAP <- ConfigRsp ident=%d sourceCid=0x%04X flags=0x%04X result=0x%04X peerMtu=%d"
                    .format(ident, sourceCid, flags, result, theirMtu))
                val pending = pendingConfig[ident]
                if (pending != null) {
                    val ch = channels[pending.localCid]
                    if (sourceCid != pending.localCid || ch == null) {
                        pendingConfig.remove(ident)
                        pending.callback(false, theirMtu)
                        onLog("L2CAP ConfigRsp SCID mismatch expected localCid=0x%04X, got=0x%04X (peer DCID=0x%04X)"
                            .format(pending.localCid, sourceCid, pending.remoteCid))
                    } else if (optionsMalformed) {
                        pendingConfig.remove(ident)
                        pending.callback(false, theirMtu)
                        onLog("L2CAP ConfigRsp malformed/unsupported options ident=%d".format(ident))
                    } else if ((flags and 0x0001) != 0) {
                        // The peer has more response options to send. Send a fresh
                        // null-option Configure Request until its continuation flag clears.
                        pendingConfig.remove(ident)
                        val next = nextIdent()
                        pendingConfig[next] = pending
                        val continuation = byteArrayOf(
                            (pending.remoteCid and 0xFF).toByte(),
                            ((pending.remoteCid shr 8) and 0xFF).toByte(), 0, 0
                        )
                        if (!sendSignallingPdu(CID_SIGNALLING, CMD_CONFIG_REQ, next, continuation)) {
                            pendingConfig.remove(next)
                            pending.callback(false, theirMtu)
                        } else {
                            onLog("L2CAP ConfigRsp continuation: sent null-option ConfigReq ident=%d".format(next))
                        }
                    } else {
                        pendingConfig.remove(ident)
                        if (result == 0x0004) {
                            // Pending is not completion; retain a fresh transaction
                            // identifier and wait for the final response.
                            val next = nextIdent()
                            pendingConfig[next] = pending
                            val retry = byteArrayOf(
                                (pending.remoteCid and 0xFF).toByte(),
                                ((pending.remoteCid shr 8) and 0xFF).toByte(), 0, 0
                            )
                            if (!sendSignallingPdu(CID_SIGNALLING, CMD_CONFIG_REQ, next, retry)) {
                                pendingConfig.remove(next)
                                pending.callback(false, theirMtu)
                            }
                        } else {
                            if (result == RESULT_SUCCESS && theirMtu > 0) {
                                ch.localMtu = theirMtu
                            }
                            pending.callback(result == RESULT_SUCCESS, theirMtu)
                        }
                    }
                }
            }
            CMD_DISCONN_REQ -> {
                // Disconnect Request: destination CID is ours; source CID is the peer's.
                if (body.size < 4) return
                val destCid = (body[0].toInt() and 0xFF) or ((body[1].toInt() and 0xFF) shl 8)
                val sourceCid = (body[2].toInt() and 0xFF) or ((body[3].toInt() and 0xFF) shl 8)
                val ch = channels[destCid]
                val payload = byteArrayOf(
                    (sourceCid and 0xFF).toByte(), ((sourceCid shr 8) and 0xFF).toByte(),
                    (destCid and 0xFF).toByte(), ((destCid shr 8) and 0xFF).toByte())
                sendSignallingPdu(CID_SIGNALLING, CMD_DISCONN_RSP, ident, payload)
                if (ch != null) {
                    channels.remove(ch.localCid)
                    cb?.onChannelClosed(ch)
                }
                onLog("L2CAP <- DisconnReq localCid=0x%04X peerCid=0x%04X handled".format(destCid, sourceCid))
            }
            CMD_DISCONN_RSP -> onLog("L2CAP <- DisconnRsp")
            CMD_ECHO_REQ -> sendSignallingPdu(CID_SIGNALLING, CMD_ECHO_RSP, ident, body)
            CMD_REJECT -> onLog("L2CAP <- CmdReject %s".format(
                body.joinToString(" ") { "%02X".format(it) }))
            else -> onLog("L2CAP <- signalling code=0x%02X %s".format(code,
                body.joinToString(" ") { "%02X".format(it) }))
        }
    }
}