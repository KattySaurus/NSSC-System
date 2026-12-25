package com.ssc.transmitter

/**
 * Minimal HCI protocol constants and helpers for the Stage-1 USB probe.
 *
 * HCI USB transport supports both standard legacy mode and optional Bulk Serialization:
 *  - Legacy: commands on EP0 control, events on interrupt IN, ACL on bulk IN/OUT.
 *    These dedicated endpoints do NOT carry packet-type indicator bytes.
 *  - Bulk Serialization: all packet types share bulk endpoints and use 0x01/0x02/0x04
 *    packet indicators before the normal HCI command/event/ACL packet bodies.
 */
object Hci {
    const val PACKET_TYPE_COMMAND: Byte = 0x01
    const val PACKET_TYPE_ACL: Byte = 0x02
    const val PACKET_TYPE_SCO: Byte = 0x03
    const val PACKET_TYPE_EVENT: Byte = 0x04

    // OCF/OGF helpers
    const val OG_NOP = 0x00
    const val OG_LINK_CONTROL = 0x01
    const val OG_LINK_POLICY = 0x02
    const val OG_HOST_CONTROLLER_BASEBAND = 0x03
    const val OG_INFORMATIONAL = 0x04
    const val OG_STATUS_PARAMETERS = 0x05
    const val OG_LE = 0x08

    const val OCF_RESET: Int = 0x0003
    const val OCF_SET_EVENT_MASK: Int = 0x0001          // OGF 0x03
    const val OCF_SET_EVENT_FILTER: Int = 0x0005        // OGF 0x03
    const val OCF_WRITE_SIMPLE_PAIRING_MODE: Int = 0x0056 // OGF 0x03 -> 0x0C56
    const val OCF_READ_LOCAL_NAME: Int = 0x0014         // OGF 0x03 -> 0x0C14
    const val OCF_READ_LOCAL_VERSION_INFORMATION: Int = 0x0001 // OGF 0x04 -> 0x1001
    const val OCF_READ_LOCAL_SUPPORTED_COMMANDS: Int = 0x0002  // OGF 0x04 -> 0x1002
    const val OCF_READ_LOCAL_SUPPORTED_FEATURES: Int = 0x0003  // OGF 0x04 -> 0x1003 (no params)
    const val OCF_READ_BUFFER_SIZE: Int = 0x0005        // OGF 0x04 -> 0x1005
    const val OCF_READ_BD_ADDR: Int = 0x0009            // OGF 0x04 -> 0x1009

    // Opcode constants verified against bumble/bumble/hci.py (upstream, 2026-12)
    const val OP_RESET = 0x0C03
    const val OP_SET_EVENT_MASK = 0x0C01
    const val OP_SET_EVENT_FILTER = 0x0C05
    const val OP_WRITE_SIMPLE_PAIRING_MODE = 0x0C56
    const val OP_READ_LOCAL_NAME = 0x0C14
    const val OP_READ_LOCAL_VERSION = 0x1001
    const val OP_READ_LOCAL_SUPPORTED_COMMANDS = 0x1002
    const val OP_READ_LOCAL_SUPPORTED_FEATURES = 0x1003
    const val OP_READ_BUFFER_SIZE = 0x1005
    const val OP_READ_BD_ADDR = 0x1009

    // Link control (OGF 0x01) - verified against bumble/hci.py lines 386-421
    const val OP_INQUIRY = 0x0401
    const val OP_INQUIRY_CANCEL = 0x0402
    const val OP_CREATE_CONNECTION = 0x0405
    const val OP_DISCONNECT = 0x0406
    const val OP_AUTHENTICATION_REQUESTED = 0x0411
    const val OP_SET_CONNECTION_ENCRYPTION = 0x0413
    const val OP_LINK_KEY_REQUEST_REPLY = 0x040B
    const val OP_LINK_KEY_REQUEST_NEGATIVE_REPLY = 0x040C
    const val OP_REMOTE_NAME_REQUEST = 0x0419
    const val OP_IO_CAPABILITY_REQUEST_REPLY = 0x042B
    const val OP_USER_CONFIRMATION_REQUEST_REPLY = 0x042C
    const val OP_USER_CONFIRMATION_REQUEST_NEGATIVE_REPLY = 0x042D
    const val OP_USER_PASSKEY_REQUEST_REPLY = 0x042E
    const val OP_USER_PASSKEY_REQUEST_NEGATIVE_REPLY = 0x042F

    // Simple pairing: our IO capability = NoInputNoOutput (0x03) -> Just Works
    const val IO_CAP_NO_INPUT_NO_OUTPUT = 0x03

    fun opcode(ogf: Int, ocf: Int): Int = (ogf shl 10) or ocf

    /** HCI USB command packet = type(0x01) | opcode(LE16) | plen | params. */
    fun commandPacket(ogf: Int, ocf: Int, params: ByteArray = ByteArray(0)): ByteArray {
        val op = opcode(ogf, ocf)
        val out = ByteArray(4 + params.size)
        out[0] = PACKET_TYPE_COMMAND
        out[1] = (op and 0xFF).toByte()
        out[2] = ((op shr 8) and 0xFF).toByte()
        out[3] = params.size.toByte()
        System.arraycopy(params, 0, out, 4, params.size)
        return out
    }

    // ---- Standard HCI event codes we care about ----
    const val EVT_INQUIRY_COMPLETE = 0x01
    const val EVT_INQUIRY_RESULT = 0x02
    const val EVT_INQUIRY_RESULT_WITH_RSSI = 0x22
    const val EVT_EXTENDED_INQUIRY_RESULT = 0x2F
    const val EVT_CONNECTION_COMPLETE = 0x03
    const val EVT_DISCONNECTION_COMPLETE = 0x05
    const val EVT_AUTHENTICATION_COMPLETE = 0x06
    const val EVT_ENCRYPTION_CHANGE = 0x08
    const val EVT_ENCRYPTION_CHANGE_V2 = 0x59
    const val EVT_NUMBER_OF_COMPLETED_PACKETS = 0x13
    const val EVT_REMOTE_NAME_REQUEST_COMPLETE = 0x07
    const val EVT_QOS_SETUP_COMPLETE = 0x0B
    const val EVT_COMMAND_COMPLETE = 0x0E
    const val EVT_COMMAND_STATUS = 0x0F
    const val EVT_HARDWARE_ERROR = 0x10
    const val EVT_LINK_KEY_REQUEST = 0x17
    const val EVT_LINK_KEY_NOTIFICATION = 0x18
    const val EVT_LE_META = 0x3E
    const val EVT_IO_CAPABILITY_REQUEST = 0x31
    const val EVT_IO_CAPABILITY_RESPONSE = 0x32
    const val EVT_USER_CONFIRMATION_REQUEST = 0x33
    const val EVT_USER_PASSKEY_REQUEST = 0x34
    const val EVT_USER_PASSKEY_NOTIFICATION = 0x3B

    fun bdAddrString(p: ByteArray, off: Int = 0): String =
        "%02X:%02X:%02X:%02X:%02X:%02X".format(
            p[off + 5].toInt() and 0xFF, p[off + 4].toInt() and 0xFF,
            p[off + 3].toInt() and 0xFF, p[off + 2].toInt() and 0xFF,
            p[off + 1].toInt() and 0xFF, p[off].toInt() and 0xFF)

    data class Event(val code: Int, val params: ByteArray) {
        override fun toString(): String = "evt=0x%02X len=%d".format(code, params.size)
    }

    fun describeEvent(evt: Event): String {
        val p = evt.params
        fun hex(b: ByteArray) = b.joinToString(" ") { "%02X".format(it) }
        return when (evt.code) {
            EVT_COMMAND_COMPLETE -> {
                if (p.size < 4) "CC(short)" else {
                    // Command Complete: num_hci_command_packets(1), opcode(2), return parameters.
                    val credits = p[0].toInt() and 0xFF
                    val op = p[1].toInt() and 0xFF or ((p[2].toInt() and 0xFF) shl 8)
                    val ret = p.copyOfRange(3, p.size)
                    val status = ret.firstOrNull()?.toInt()?.and(0xFF) ?: -1
                    "CC credits=%d status=0x%02X opcode=0x%04X %s".format(
                        credits, status, op,
                        when (op) {
                            OP_RESET -> "Reset"
                            OP_READ_LOCAL_VERSION -> describeVersionInfo(ret.drop(1).toByteArray())
                            OP_READ_BD_ADDR -> describeBdAddr(ret.drop(1).toByteArray())
                            OP_READ_BUFFER_SIZE -> describeBufferSize(ret.drop(1).toByteArray())
                            OP_READ_LOCAL_SUPPORTED_FEATURES -> "features=%s".format(hex(ret.drop(1).toByteArray()))
                            OP_READ_LOCAL_SUPPORTED_COMMANDS -> "commands=%s".format(hex(ret.drop(1).toByteArray()))
                            OP_READ_LOCAL_NAME -> "name=%s".format(parseName(ret))
                            else -> hex(ret)
                        }
                    )
                }
            }
            EVT_COMMAND_STATUS -> {
                if (p.size < 4) "CS(short)" else {
                    val status = p[0].toInt() and 0xFF
                    val op = p[2].toInt() and 0xFF or ((p[3].toInt() and 0xFF) shl 8)
                    "CS status=0x%02X opcode=0x%04X".format(status, op)
                }
            }
            EVT_HARDWARE_ERROR -> "HW_ERROR code=0x%02X".format(p.getOrNull(0)?.toInt() ?: -1)
            EVT_CONNECTION_COMPLETE -> {
                if (p.size < 11) "CONN_COMPLETE(short)"
                else {
                    val handle = (p[1].toInt() and 0xFF) or ((p[2].toInt() and 0x0F) shl 8)
                    "CONN_COMPLETE status=0x%02X handle=0x%04X %s linkType=%d enc=%d".format(
                        p[0].toInt() and 0xFF, handle, bdAddrString(p, 3),
                        p[9].toInt() and 0xFF, p[10].toInt() and 0xFF)
                }
            }
            EVT_NUMBER_OF_COMPLETED_PACKETS -> "NUM_COMPLETED_PACKETS handles=%d".format(
                p.firstOrNull()?.toInt()?.and(0xFF) ?: 0)
            EVT_AUTHENTICATION_COMPLETE -> {
                if (p.size < 3) "AUTH_COMPLETE(short)"
                else {
                    val handle = (p[1].toInt() and 0xFF) or ((p[2].toInt() and 0x0F) shl 8)
                    "AUTH_COMPLETE status=0x%02X handle=0x%04X".format(p[0].toInt() and 0xFF, handle)
                }
            }
            EVT_ENCRYPTION_CHANGE, EVT_ENCRYPTION_CHANGE_V2 -> {
                if (p.size < 4) "ENCRYPTION_CHANGE(short)"
                else {
                    val handle = (p[1].toInt() and 0xFF) or ((p[2].toInt() and 0x0F) shl 8)
                    "ENCRYPTION_CHANGE status=0x%02X handle=0x%04X enabled=%d"
                        .format(p[0].toInt() and 0xFF, handle, p[3].toInt() and 0xFF)
                }
            }
            EVT_DISCONNECTION_COMPLETE -> {
                if (p.size < 4) "DISCONN(short)"
                else {
                    val handle = (p[1].toInt() and 0xFF) or ((p[2].toInt() and 0x0F) shl 8)
                    "DISCONN status=0x%02X handle=0x%04X reason=0x%02X".format(
                        p[0].toInt() and 0xFF, handle, p[3].toInt() and 0xFF)
                }
            }
            EVT_LINK_KEY_REQUEST ->
                if (p.size >= 6) "LINK_KEY_REQ %s".format(bdAddrString(p)) else "LINK_KEY_REQ(short)"
            EVT_IO_CAPABILITY_REQUEST ->
                if (p.size >= 6) "IO_CAP_REQ %s".format(bdAddrString(p)) else "IO_CAP_REQ(short)"
            EVT_USER_CONFIRMATION_REQUEST ->
                if (p.size >= 6) "USER_CONFIRM_REQ %s".format(bdAddrString(p)) else "USER_CONFIRM_REQ(short)"
            EVT_USER_PASSKEY_REQUEST ->
                if (p.size >= 6) "USER_PASSKEY_REQ %s".format(bdAddrString(p)) else "USER_PASSKEY_REQ(short)"
            EVT_REMOTE_NAME_REQUEST_COMPLETE -> {
                if (p.size < 7) "RMT_NAME(short)"
                else {
                    val nameLen = p.copyOfRange(7, p.size).indexOf(0).let { if (it < 0) p.size - 7 else it }
                    "RMT_NAME status=0x%02X %s name=%s".format(
                        p[0].toInt() and 0xFF, bdAddrString(p, 1),
                        String(p, 7, nameLen, Charsets.UTF_8))
                }
            }
            EVT_INQUIRY_RESULT -> {
                if (p.isEmpty()) "INQ_RESULT(empty)"
                else {
                    val n = p[0].toInt() and 0xFF
                    val addrs = mutableListOf<String>()
                    var off = 1
                    var i = 0
                    while (i < n && off + 13 <= p.size) {
                        addrs.add(bdAddrString(p, off))
                        off += 13 // BD_ADDR(6) + page-scan repetition(1) + reserved(1) + CoD(3) + clock offset(2)
                        i++
                    }
                    "INQ_RESULT n=%d %s".format(n, addrs.joinToString(" "))
                }
            }
            else -> "evt0x%02X %s".format(evt.code, hex(p))
        }
    }

    private fun describeVersionInfo(p: ByteArray): String {
        // Return parameters: HCI_Version(1), HCI_Revision(2), LMP_Version(1),
        // Manufacturer_Name(2), LMP_Subversion(2).
        if (p.size < 8) return "ver(short)"
        val version = p[0].toInt() and 0xFF
        val rev = p[1].toInt() and 0xFF or ((p[2].toInt() and 0xFF) shl 8)
        val lmpVer = p[3].toInt() and 0xFF
        val manufacturer = (p[4].toInt() and 0xFF) or ((p[5].toInt() and 0xFF) shl 8)
        val lmpSubver = (p[6].toInt() and 0xFF) or ((p[7].toInt() and 0xFF) shl 8)
        return "v%s rev=0x%04X lmp=0x%02X mfg=0x%04X sub=0x%04X".format(
            bluetoothVersionString(version), rev, lmpVer, manufacturer, lmpSubver
        )
    }

    fun bluetoothVersionString(v: Int): String = when (v) {
        0x00 -> "1.0b"; 0x01 -> "1.1"; 0x02 -> "1.2"; 0x03 -> "2.0+EDR"; 0x04 -> "2.1+EDR"
        0x05 -> "3.0+HS"; 0x06 -> "4.0"; 0x07 -> "4.1"; 0x08 -> "4.2"; 0x09 -> "5.0"
        0x0A -> "5.1"; 0x0B -> "5.2"; 0x0C -> "5.3"; 0x0D -> "5.4"; 0x0E -> "6.0"
        else -> "0x%02X".format(v)
    }

    private fun describeBdAddr(p: ByteArray): String {
        if (p.size < 6) return "addr(short)"
        return "%02X:%02X:%02X:%02X:%02X:%02X".format(
            p[5].toInt() and 0xFF, p[4].toInt() and 0xFF, p[3].toInt() and 0xFF,
            p[2].toInt() and 0xFF, p[1].toInt() and 0xFF, p[0].toInt() and 0xFF
        )
    }

    private fun describeBufferSize(p: ByteArray): String {
        if (p.size < 3) return "buf(short)"
        val aclMtu = p[0].toInt() and 0xFF or ((p[1].toInt() and 0xFF) shl 8)
        val scoMtu = p[2].toInt() and 0xFF
        return "aclMtu=$aclMtu scoMtu=$scoMtu"
    }

    private fun parseName(p: ByteArray): String {
        if (p.isEmpty()) return ""
        val status = p[0].toInt() and 0xFF
        if (status != 0) return "status=0x%02X".format(status)
        return String(p, 1, p.size - 1, Charsets.UTF_8).trimEnd('\u0000')
    }
}