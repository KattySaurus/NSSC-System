package com.ssc.transmitter

import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbEndpoint
import android.hardware.usb.UsbInterface
import android.hardware.usb.UsbManager
import android.hardware.usb.UsbRequest
import java.nio.ByteBuffer
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/**
 * Stage-1 USB HCI transport.
 *
 * Claims the Bluetooth HCI interface of an external USB adapter. Standard
 * legacy mode sends commands over EP0 control, receives events on interrupt IN,
 * and exchanges ACL data on bulk IN/OUT. Optional Bulk Serialization mode uses
 * packet-type-prefixed packets over the shared bulk endpoints.
 */
class UsbHciManager(
    private val onLog: (String) -> Unit,
) {
    companion object {
        const val XFER_TIMEOUT_MS = 2000
        const val READ_BUF = 4096
    }

    private data class PendingCommand(val packet: ByteArray, val opcode: Int, val params: ByteArray)
    private data class PendingAcl(val handle: Int, val l2capPdu: ByteArray)

    private val commandQueue = LinkedBlockingQueue<PendingCommand>()
    private val aclQueue = LinkedBlockingQueue<PendingAcl>(32)
    private val aclLock = Object()
    @Volatile private var aclMtu = 339
    @Volatile private var aclBufferCount = 1
    @Volatile private var aclCredits = 1

    /** Queue/credit telemetry for A2DP rate control. */
    val pendingAclPackets: Int get() = aclQueue.size
    val aclCreditsAvailable: Int get() = aclCredits
    val aclBufferCapacity: Int get() = aclBufferCount

    private val commandLock = Object()
    private val outLock = Any()
    @Volatile private var commandCredits = 1

    @Volatile private var running = false
    @Volatile private var connection: android.hardware.usb.UsbDeviceConnection? = null
    private var claimedInterface: UsbInterface? = null
    @Volatile private var bulkIn: UsbEndpoint? = null
    @Volatile private var bulkOut: UsbEndpoint? = null
    @Volatile private var interruptIn: UsbEndpoint? = null
    @Volatile private var legacyUsbMode = false
    private var readerThread: Thread? = null
    private var eventReaderThread: Thread? = null
    private var aclReaderThread: Thread? = null
    private var commandWriterThread: Thread? = null
    private var aclWriterThread: Thread? = null
    private var partial = ByteArray(0)
    // USB bulk transfers may contain multiple ACL HCI packets, or a short
    // packet may leave an HCI packet split across transfer completions.
    private var legacyAclPartial = ByteArray(0)

    /** Dispatch hooks for the A2DP source layer. Called on the reader thread. */
    @Volatile var onEvent: ((Hci.Event) -> Unit)? = null
    @Volatile var onAcl: ((handle: Int, data: ByteArray) -> Unit)? = null
    @Volatile var onBtstackPacketSent: (() -> Unit)? = null

    private fun btstackPacketSent() {
        onBtstackPacketSent?.invoke()
    }
    /** Set false to keep the log free of media-packet spam. */
    var logAclData = false
    /** Capture raw HCI traffic during connection setup; disabled once streaming begins. */
    @Volatile var rawTraceEnabled = false

    private fun traceRaw(message: String) {
        if (rawTraceEnabled) onLog("RAW $message")
    }

    private fun hex(bytes: ByteArray): String =
        bytes.joinToString(" ") { "%02X".format(it.toInt() and 0xFF) }
    /** Invoked when an endpoint or USB request fails fatally; the app may reopen the adapter. */
    var onTransportLost: (() -> Unit)? = null

    /** Number of Command Complete events received - 0 after open() means the
     *  adapter is not answering HCI at all (power / firmware issue). */
    @Volatile var initCcCount = 0

    /** "VID:PID" of the opened adapter, for the status screen. */
    var adapterVidPid: String? = null

    /** Last descriptor dump, kept for the copy-diagnostics button. */
    var lastDescriptorDump: String? = null

    /** Raw descriptor dump for the UI / evidence. */
    fun dumpDescriptors(usbManager: UsbManager, device: UsbDevice): String {
        val sb = StringBuilder()
        sb.appendLine("USB device: ${device.productName ?: "?"}")
        sb.appendLine("  VID:PID = %04X:%04X".format(device.vendorId, device.productId))
        sb.appendLine("  deviceId=${device.deviceId} name=${device.deviceName}")
        sb.appendLine("  deviceClass=%d sub=%d proto=%d".format(
            device.deviceClass, device.deviceSubclass, device.deviceProtocol))
        sb.appendLine("  manufacturer=${device.manufacturerName}")
        sb.appendLine("  product=${device.productName}")
        val hasPermission = usbManager.hasPermission(device)
        sb.appendLine("  hasPermission=$hasPermission")
        val serial = if (hasPermission) {
            try { device.serialNumber ?: "(none)" }
            catch (_: SecurityException) { "(unavailable: permission denied)" }
        } else "(unavailable: USB permission not granted)"
        sb.appendLine("  serial=$serial")
        for (i in 0 until device.interfaceCount) {
            val iface = device.getInterface(i)
            sb.appendLine("  interface[%d]: class=0x%02X sub=0x%02X proto=0x%02X alt=%d endpoints=%d"
                .format(i, iface.interfaceClass, iface.interfaceSubclass,
                    iface.interfaceProtocol, iface.alternateSetting, iface.endpointCount))
            for (j in 0 until iface.endpointCount) {
                val ep = iface.getEndpoint(j)
                val dir = if (ep.direction == UsbConstants.USB_DIR_IN) "IN " else "OUT"
                val type = when (ep.type) {
                    UsbConstants.USB_ENDPOINT_XFER_CONTROL -> "control"
                    UsbConstants.USB_ENDPOINT_XFER_ISOC -> "isoc"
                    UsbConstants.USB_ENDPOINT_XFER_BULK -> "bulk"
                    UsbConstants.USB_ENDPOINT_XFER_INT -> "interrupt"
                    else -> "type${ep.type}"
                }
                sb.appendLine("    ep[%d]: %s %s maxpack=%d interval=%d".format(
                    j, dir, type, ep.maxPacketSize, ep.interval))
            }
        }
        return sb.toString()
    }

    /** Prefer mandatory HCI-USB legacy mode (alt 0: interrupt events + bulk ACL).
     *  If no interrupt endpoint exists, a bulk-only alternate setting is treated
     *  as optional Bulk Serialization mode. */
    fun findHciInterface(device: UsbDevice): UsbInterface? {
        for (i in 0 until device.interfaceCount) {
            val iface = device.getInterface(i)
            if (iface.interfaceClass == UsbConstants.USB_CLASS_WIRELESS_CONTROLLER &&
                iface.interfaceSubclass == 0x01 && iface.interfaceProtocol == 0x01 &&
                iface.alternateSetting == 0 && hasBulkPair(iface) && hasInterruptIn(iface)) {
                return iface
            }
        }
        for (i in 0 until device.interfaceCount) {
            val iface = device.getInterface(i)
            if (iface.interfaceClass == UsbConstants.USB_CLASS_WIRELESS_CONTROLLER &&
                iface.interfaceSubclass == 0x01 && iface.interfaceProtocol == 0x01 &&
                iface.alternateSetting == 1 && hasBulkPair(iface)) {
                return iface
            }
        }
        for (i in 0 until device.interfaceCount) {
            val iface = device.getInterface(i)
            if (hasBulkPair(iface)) return iface
        }
        return null
    }

    private fun hasInterruptIn(iface: UsbInterface): Boolean {
        for (j in 0 until iface.endpointCount) {
            val ep = iface.getEndpoint(j)
            if (ep.type == UsbConstants.USB_ENDPOINT_XFER_INT &&
                ep.direction == UsbConstants.USB_DIR_IN) return true
        }
        return false
    }

    private fun hasBulkPair(iface: UsbInterface): Boolean {
        var hasIn = false
        var hasOut = false
        for (j in 0 until iface.endpointCount) {
            val ep = iface.getEndpoint(j)
            if (ep.type == UsbConstants.USB_ENDPOINT_XFER_BULK) {
                if (ep.direction == UsbConstants.USB_DIR_IN) hasIn = true else hasOut = true
            }
        }
        return hasIn && hasOut
    }

    fun open(usbManager: UsbManager, device: UsbDevice): Boolean {
        close()
        val iface = findHciInterface(device)
        if (iface == null) {
            onLog("ERROR: no HCI interface (bulk IN+OUT pair) found on ${device.deviceName}")
            return false
        }
        val conn = try {
            usbManager.openDevice(device)
        } catch (e: SecurityException) {
            onLog("ERROR: SecurityException opening ${device.deviceName} " +
                "(permission not active for this device instance): ${e.message}")
            return false
        }
        if (conn == null) {
            onLog("ERROR: openDevice failed for ${device.deviceName}")
            return false
        }
        // openDevice() returns the already configured USB device; do not reset
        // its configuration behind Android's USB host stack.
        if (!conn.claimInterface(iface, true)) {
            onLog("ERROR: claimInterface(iface ${iface.id}) failed")
            conn.close()
            return false
        }
        connection = conn
        claimedInterface = iface
        interruptIn = null
        bulkIn = null
        bulkOut = null
        for (j in 0 until iface.endpointCount) {
            val ep = iface.getEndpoint(j)
            when {
                ep.type == UsbConstants.USB_ENDPOINT_XFER_BULK && ep.direction == UsbConstants.USB_DIR_IN -> bulkIn = ep
                ep.type == UsbConstants.USB_ENDPOINT_XFER_BULK && ep.direction == UsbConstants.USB_DIR_OUT -> bulkOut = ep
                ep.type == UsbConstants.USB_ENDPOINT_XFER_INT && ep.direction == UsbConstants.USB_DIR_IN -> interruptIn = ep
            }
        }
        legacyUsbMode = interruptIn != null
        onLog(if (legacyUsbMode) "USB HCI transport: legacy mode (control commands / interrupt events / bulk ACL)"
            else "USB HCI transport: bulk serialization fallback")
        // Select the actual alternate setting and clear endpoint halts before I/O.
        // Legacy HCI uses interrupt IN for events plus bulk IN/OUT for ACL.
        try {
            val selected = conn.setInterface(iface)
            onLog("SET_INTERFACE iface=%d alt=%d -> %s".format(iface.id, iface.alternateSetting, selected))
        } catch (e: Exception) {
            onLog("SET_INTERFACE failed: ${e.message}")
        }
        for (ep in listOfNotNull(bulkIn, bulkOut, interruptIn)) {
            try {
                val r = conn.controlTransfer(0x02, 0x01, 0, ep.address, null, 0, 500)
                onLog("CLEAR_HALT ep=0x%02X -> %d".format(ep.address, r))
            } catch (e: Exception) {
                onLog("CLEAR_HALT ep=0x%02X failed: ${e.message}".format(ep.address))
            }
        }
        onLog("Opened ${device.deviceName}: iface=${iface.id} alt=${iface.alternateSetting}, " +
            "interruptIn=0x%02X bulkIn=0x%02X bulkOut=0x%02X".format(
                interruptIn?.address ?: -1, bulkIn?.address ?: -1, bulkOut?.address ?: -1))
        adapterVidPid = "%04X:%04X".format(device.vendorId, device.productId)
        lastDescriptorDump = dumpDescriptors(usbManager, device)

        partial = ByteArray(0)
        legacyAclPartial = ByteArray(0)
        initCcCount = 0
        commandQueue.clear()
        aclQueue.clear()
        aclFragments.clear()
        commandCredits = 1 // HCI controllers must accept at least one command after reset/open.
        aclMtu = 339 // conservative BR/EDR default until Read Buffer Size completes
        aclBufferCount = 1
        aclCredits = aclBufferCount
        running = true
        commandWriterThread = Thread({
            setTransportThreadPriority()
            commandWriteLoop()
        }, "hci-command-writer").apply { isDaemon = true; start() }
        aclWriterThread = Thread({
            setTransportThreadPriority()
            aclWriteLoop()
        }, "hci-acl-writer").apply { isDaemon = true; start() }
        if (legacyUsbMode) {
            eventReaderThread = Thread({
                setTransportThreadPriority()
                readLegacyEventLoop()
            }, "hci-event-reader").apply { isDaemon = true; start() }
            aclReaderThread = Thread({
                setTransportThreadPriority()
                readLegacyAclLoop()
            }, "hci-acl-reader").apply { isDaemon = true; start() }
        } else {
            readerThread = Thread({
                setTransportThreadPriority()
                readLoop()
            }, "hci-bulk-reader").apply { isDaemon = true; start() }
        }
        return true
    }

    fun close() {
        running = false
        synchronized(commandLock) { commandLock.notifyAll() }
        synchronized(aclLock) { aclLock.notifyAll() }
        readerThread?.interrupt()
        eventReaderThread?.interrupt()
        aclReaderThread?.interrupt()
        commandWriterThread?.interrupt()
        aclWriterThread?.interrupt()
        readerThread = null
        eventReaderThread = null
        aclReaderThread = null
        commandWriterThread = null
        aclWriterThread = null
        commandQueue.clear()
        aclQueue.clear()
        legacyAclPartial = ByteArray(0)
        try { claimedInterface?.let { connection?.releaseInterface(it) } } catch (_: Exception) {}
        try { connection?.close() } catch (_: Exception) {}
        connection = null
        claimedInterface = null
        bulkIn = null
        bulkOut = null
        interruptIn = null
        legacyUsbMode = false
        onLog("Transport closed (interfaces released)")
    }

    /** Give USB I/O workers a modest scheduling advantage during screen-off playback. */
    private fun setTransportThreadPriority() {
        try {
            android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_MORE_FAVORABLE)
        } catch (e: Exception) {
            onLog("USB transport thread priority unavailable: ${e.message}")
        }
    }

    private fun readLoop() {
        val buf = ByteArray(READ_BUF)
        val conn = connection ?: return
        var lastErrLogMs = 0L
        while (running) {
            try {
                val n = conn.bulkTransfer(bulkIn, buf, buf.size, XFER_TIMEOUT_MS)
                if (n > 0) {
                    handleIncoming(buf, n)
                } else {
                    // Bulk-serialization mode can be idle while the sink has no data.
                    if (n < 0 && System.currentTimeMillis() - lastErrLogMs > 10000) {
                        lastErrLogMs = System.currentTimeMillis()
                        onLog("bulk HCI IN idle (timeout)")
                    }
                }
            } catch (e: Exception) {
                if (running) onLog("readLoop exception: ${e.message}")
                break
            }
        }
    }

    private fun dispatchEvent(evt: Hci.Event) {
        updateCommandCredits(evt)
        updateAclFlowControl(evt)
        if (evt.code == Hci.EVT_COMMAND_COMPLETE) initCcCount++
        onEvent?.invoke(evt)
    }

    /** Legacy USB mode delivers HCI events without a packet-type byte on interrupt IN. */
    private fun readLegacyEventLoop() {
        val conn = connection ?: return
        val ep = interruptIn ?: return
        val request = UsbRequest()
        if (!request.initialize(conn, ep)) {
            onLog("ERROR: could not initialise HCI interrupt-IN request")
            onTransportLost?.invoke()
            return
        }
        try {
            while (running) {
                val buffer = ByteBuffer.allocateDirect(READ_BUF)
                if (!request.queue(buffer)) {
                    if (running) onLog("HCI interrupt request queue failed")
                    break
                }
                val completed = try { conn.requestWait() } catch (e: Exception) {
                    if (running) onLog("HCI interrupt request failed: ${e.message}")
                    null
                } ?: break
                if (completed !== request) continue
                buffer.flip()
                val n = buffer.remaining()
                if (n > 0) {
                    val data = ByteArray(n)
                    buffer.get(data)
                    handleLegacyEvent(data, n)
                }
            }
        } finally {
            try { request.close() } catch (_: Exception) {}
        }
    }

    /** Legacy USB mode delivers ACL packets without a packet-type byte on bulk IN. */
    private fun readLegacyAclLoop() {
        val conn = connection ?: return
        val ep = bulkIn ?: return
        val buffer = ByteArray(READ_BUF)
        while (running) {
            try {
                val n = conn.bulkTransfer(ep, buffer, buffer.size, XFER_TIMEOUT_MS)
                // A quiet ACL-IN endpoint is normal for an A2DP source. Android reports
                // a bulk timeout as -1; do not mistake idle time for a dead controller.
                if (n <= 0) continue
                handleLegacyAcl(buffer, n)
            } catch (e: Exception) {
                if (running) onLog("legacy ACL reader exception: ${e.message}")
                break
            }
        }
    }

    private fun handleLegacyEvent(data: ByteArray, len: Int) {
        var off = 0
        while (off < len) {
            if (len - off < 2) {
                onLog("legacy HCI event truncated header")
                return
            }
            val eventCode = data[off].toInt() and 0xFF
            val paramLen = data[off + 1].toInt() and 0xFF
            if (len - off < 2 + paramLen) {
                onLog("legacy HCI event truncated code=0x%02X expected=%d got=%d"
                    .format(eventCode, paramLen, len - off - 2))
                return
            }
            val params = data.copyOfRange(off + 2, off + 2 + paramLen)
            dispatchEvent(Hci.Event(eventCode, params))
            off += 2 + paramLen
        }
    }

    private fun handleLegacyAcl(data: ByteArray, len: Int) {
        if (len <= 0) return
        val combined = if (legacyAclPartial.isEmpty()) data.copyOfRange(0, len)
            else legacyAclPartial + data.copyOfRange(0, len)
        var off = 0
        while (off < combined.size) {
            val remaining = combined.size - off
            if (remaining < 4) break
            val handleFlags = (combined[off].toInt() and 0xFF) or
                ((combined[off + 1].toInt() and 0xFF) shl 8)
            val handle = handleFlags and 0x0FFF
            val pbFlag = (handleFlags shr 12) and 0x03
            val dataLen = (combined[off + 2].toInt() and 0xFF) or
                ((combined[off + 3].toInt() and 0xFF) shl 8)
            val packetLen = 4 + dataLen
            if (remaining < packetLen) break
            val payload = combined.copyOfRange(off + 4, off + packetLen)
            if (logAclData) {
                onLog("RX ACL legacy handle=0x%04X pb=%d len=%d bytes=%s"
                    .format(handle, pbFlag, dataLen,
                        payload.joinToString(" ") { "%02X".format(it) }))
            }
            deliverAclFragment(handle, pbFlag, payload)
            off += packetLen
        }
        legacyAclPartial = if (off < combined.size) combined.copyOfRange(off, combined.size)
            else ByteArray(0)
        if (legacyAclPartial.size > READ_BUF) {
            onLog("legacy HCI ACL partial buffer overflow; dropping %d bytes".format(legacyAclPartial.size))
            legacyAclPartial = ByteArray(0)
        }
    }

    private fun handleIncoming(data: ByteArray, len: Int) {
        val combined = if (partial.isEmpty()) data.copyOfRange(0, len)
                       else partial + data.copyOfRange(0, len)
        var off = 0
        while (off < combined.size) {
            val type = combined[off].toInt() and 0xFF
            when (type) {
                Hci.PACKET_TYPE_EVENT.toInt() -> {
                    // HCI Event packet: packet type(1) | event code(1) | parameter length(1) | params.
                    // The old parser treated the event code as the length and discarded the real code,
                    // so connection, pairing and command-complete events were never decoded correctly.
                    if (combined.size - off < 3) { partial = combined.copyOfRange(off, combined.size); return }
                    val eventCode = combined[off + 1].toInt() and 0xFF
                    val plen = combined[off + 2].toInt() and 0xFF
                    if (combined.size - off < 3 + plen) { partial = combined.copyOfRange(off, combined.size); return }
                    val params = combined.copyOfRange(off + 3, off + 3 + plen)
                    dispatchEvent(Hci.Event(eventCode, params))
                    off += 3 + plen
                }
                Hci.PACKET_TYPE_ACL.toInt() -> {
                    // HCI ACL packet: type(1) | handle+PB+BC flags(LE16) | data length(LE16) | data.
                    // PB and BC are packed into bits 12..15 of the handle word; there is no
                    // separate flags byte. Total packet header including type is 5 bytes.
                    if (combined.size - off < 5) { partial = combined.copyOfRange(off, combined.size); return }
                    val handleFlags = (combined[off + 1].toInt() and 0xFF) or
                        ((combined[off + 2].toInt() and 0xFF) shl 8)
                    val handle = handleFlags and 0x0FFF
                    val pbFlag = (handleFlags shr 12) and 0x03
                    val dlen = (combined[off + 3].toInt() and 0xFF) or
                        ((combined[off + 4].toInt() and 0xFF) shl 8)
                    if (combined.size - off < 5 + dlen) { partial = combined.copyOfRange(off, combined.size); return }
                    val payload = combined.copyOfRange(off + 5, off + 5 + dlen)
                    if (logAclData) {
                        onLog("RX ACL handle=0x%04X pb=%d len=%d %s".format(
                            handle, pbFlag, dlen, payload.joinToString(" ") { "%02X".format(it) }))
                    }
                    deliverAclFragment(handle, pbFlag, payload)
                    off += 5 + dlen
                }
                else -> {
                    onLog("RX unknown HCI-over-USB type 0x%02X at offset %d".format(type, off))
                    off += 1 // resync
                }
            }
        }
        partial = ByteArray(0)
    }

    // Reassemble controller-to-host HCI ACL fragments into complete L2CAP PDUs.
    // A first fragment begins with the 4-byte L2CAP header, which gives the total PDU size.
    private val aclFragments = java.util.concurrent.ConcurrentHashMap<Int, ByteArray>()

    private fun deliverAclFragment(handle: Int, pbFlag: Int, payload: ByteArray) {
        when (pbFlag) {
            0x00, 0x02 -> { // first fragment (non-flushable or auto-flushable)
                aclFragments.remove(handle)
                if (payload.size < 4) {
                    onLog("RX ACL first fragment too short for L2CAP header")
                    return
                }
                val l2capLength = (payload[0].toInt() and 0xFF) or
                    ((payload[1].toInt() and 0xFF) shl 8)
                val totalLength = 4 + l2capLength
                if (payload.size >= totalLength) {
                    onAcl?.invoke(handle, payload.copyOfRange(0, totalLength))
                } else {
                    aclFragments[handle] = payload.copyOf()
                }
            }
            0x01 -> { // continuation fragment
                val previous = aclFragments[handle]
                if (previous == null) {
                    onLog("RX ACL orphan continuation handle=0x%04X".format(handle))
                    return
                }
                val combined = previous + payload
                if (combined.size < 4) {
                    aclFragments[handle] = combined
                    return
                }
                val l2capLength = (combined[0].toInt() and 0xFF) or
                    ((combined[1].toInt() and 0xFF) shl 8)
                val totalLength = 4 + l2capLength
                if (combined.size >= totalLength) {
                    aclFragments.remove(handle)
                    onAcl?.invoke(handle, combined.copyOfRange(0, totalLength))
                } else {
                    aclFragments[handle] = combined
                }
            }
            else -> onLog("RX ACL reserved PB flag=%d handle=0x%04X".format(pbFlag, handle))
        }
    }

    /** True while a USB connection to an adapter is open. */
    val isOpen: Boolean get() = connection != null

    /**
     * Queue an HCI command. A dedicated writer honours Num_HCI_Command_Packets
     * from Command Complete/Status events; sending a burst without respecting
     * these credits can make controllers silently drop later commands.
     * This method is non-blocking because it is also called from the HCI reader
     * thread when answering SSP requests.
     */
    fun sendCommand(ogf: Int, ocf: Int, params: ByteArray = ByteArray(0)): Boolean {
        if (!running || connection == null || bulkOut == null) {
            onLog("sendCommand: transport not ready")
            return false
        }
        val op = Hci.opcode(ogf, ocf)
        val fullPacket = Hci.commandPacket(ogf, ocf, params)
        val transportPacket = if (legacyUsbMode) fullPacket.copyOfRange(1, fullPacket.size) else fullPacket
        val accepted = commandQueue.offer(PendingCommand(transportPacket, op, params.copyOf()))
        if (accepted) onLog("QUEUED cmd 0x%04X %s".format(op, params.joinToString(" ") { "%02X".format(it) }))
        return accepted
    }

    private fun updateCommandCredits(evt: Hci.Event) {
        val p = evt.params
        val credits = when (evt.code) {
            Hci.EVT_COMMAND_COMPLETE -> if (p.size >= 1) p[0].toInt() and 0xFF else null
            Hci.EVT_COMMAND_STATUS -> if (p.size >= 2) p[1].toInt() and 0xFF else null
            else -> null
        } ?: return
        synchronized(commandLock) {
            commandCredits = credits
            commandLock.notifyAll()
        }
    }

    private fun commandWriteLoop() {
        while (running) {
            val cmd = try { commandQueue.poll(250, TimeUnit.MILLISECONDS) }
                catch (_: InterruptedException) { break } ?: continue
            var stopped = false
            synchronized(commandLock) {
                while (running && commandCredits <= 0) {
                    try { commandLock.wait(250) }
                    catch (_: InterruptedException) { return }
                }
                if (!running) {
                    stopped = true
                } else {
                    commandCredits--
                }
            }
            if (stopped) break
            val conn = connection
            val out = bulkOut
            if (conn == null || out == null) {
                onLog("TX cmd 0x%04X FAILED: transport closed".format(cmd.opcode))
                continue
            }
            var n = if (legacyUsbMode) {
                conn.controlTransfer(0x20, 0x00, 0, 0, cmd.packet, cmd.packet.size, XFER_TIMEOUT_MS)
            } else {
                synchronized(outLock) { conn.bulkTransfer(out, cmd.packet, cmd.packet.size, XFER_TIMEOUT_MS) }
            }
            if (n != cmd.packet.size) {
                // Single retry for transient OUT failures.
                n = if (legacyUsbMode) {
                    conn.controlTransfer(0x20, 0x00, 0, 0, cmd.packet, cmd.packet.size, XFER_TIMEOUT_MS)
                } else {
                    synchronized(outLock) { conn.bulkTransfer(out, cmd.packet, cmd.packet.size, XFER_TIMEOUT_MS) }
                }
            }
            if (n == cmd.packet.size) {
                traceRaw("TX HCI_COMMAND transport=%s opcode=0x%04X bytes=%s".format(
                    if (legacyUsbMode) "legacy-control" else "bulk", cmd.opcode, hex(cmd.packet)))
                onLog("TX cmd 0x%04X %s".format(cmd.opcode,
                    cmd.params.joinToString(" ") { "%02X".format(it) }))
                // BTstack's async transport must be told when its packet buffer is free.
                btstackPacketSent()
            } else {
                onLog("TX cmd 0x%04X FAILED (n=%d)".format(cmd.opcode, n))
                synchronized(commandLock) {
                    commandCredits++
                    commandLock.notifyAll()
                }
            }
        }
    }

    /**
     * Queue one L2CAP PDU for HCI ACL transmission. The ACL writer fragments it
     * to the controller's advertised ACL MTU and honours Number Of Completed
     * Packets credits. This remains non-blocking because L2CAP replies can be
     * generated on the HCI reader thread.
     */
    fun sendAcl(handle: Int, l2capPdu: ByteArray): Boolean {
        if (!running || connection == null || bulkOut == null || l2capPdu.isEmpty()) return false
        // BTstack's transport callback represents completion of one HCI ACL packet.
        // Copy the complete L2CAP PDU into our own bounded queue first, then release
        // BTstack's packet buffer exactly once. The USB writer may split this PDU
        // into several controller ACL fragments; those fragments are not separate
        // BTstack transport packets and must not generate extra packet-sent events.
        val accepted = aclQueue.offer(PendingAcl(handle and 0x0FFF, l2capPdu.copyOf()))
        if (accepted) btstackPacketSent()
        return accepted
    }

    private fun updateAclFlowControl(evt: Hci.Event) {
        val p = evt.params
        if (evt.code == Hci.EVT_COMMAND_COMPLETE && p.size >= 11) {
            val opcode = (p[1].toInt() and 0xFF) or ((p[2].toInt() and 0xFF) shl 8)
            if (opcode == 0x1005 &&
                (p[3].toInt() and 0xFF) == 0) {
                val mtu = (p[4].toInt() and 0xFF) or ((p[5].toInt() and 0xFF) shl 8)
                val buffers = (p[7].toInt() and 0xFF) or ((p[8].toInt() and 0xFF) shl 8)
                if (mtu > 0 && buffers > 0) {
                    aclMtu = mtu
                    synchronized(aclLock) {
                        aclBufferCount = buffers
                        aclCredits = buffers
                        aclLock.notifyAll()
                    }
                    onLog("ACL controller buffers: mtu=%d packets=%d".format(mtu, buffers))
                }
            }
        } else if (evt.code == Hci.EVT_NUMBER_OF_COMPLETED_PACKETS && p.isNotEmpty()) {
            val count = p[0].toInt() and 0xFF
            var off = 1
            var completed = 0
            repeat(count) {
                if (off + 3 < p.size) {
                    completed += (p[off + 2].toInt() and 0xFF) or
                        ((p[off + 3].toInt() and 0xFF) shl 8)
                }
                off += 4
            }
            if (completed > 0) synchronized(aclLock) {
                aclCredits = minOf(aclBufferCount, aclCredits + completed)
                aclLock.notifyAll()
            }
        }
    }

    private fun aclWriteLoop() {
        while (running) {
            val item = try { aclQueue.poll(250, TimeUnit.MILLISECONDS) }
                catch (_: InterruptedException) { break } ?: continue
            var offset = 0
            while (offset < item.l2capPdu.size && running) {
                val chunkSize = minOf(aclMtu.coerceAtLeast(1), item.l2capPdu.size - offset)
                synchronized(aclLock) {
                    while (running && aclCredits <= 0) {
                        try { aclLock.wait(250) }
                        catch (_: InterruptedException) { return }
                    }
                    if (!running) return
                    aclCredits--
                }
                val pbFlag = if (offset == 0) 0x02 else 0x01 // first auto-flushable / continuation
                val handleAndFlags = (item.handle and 0x0FFF) or (pbFlag shl 12)
                val headerSize = if (legacyUsbMode) 4 else 5
                val pkt = ByteArray(headerSize + chunkSize)
                var dataOffset = 0
                if (!legacyUsbMode) pkt[dataOffset++] = Hci.PACKET_TYPE_ACL
                pkt[dataOffset++] = (handleAndFlags and 0xFF).toByte()
                pkt[dataOffset++] = ((handleAndFlags shr 8) and 0xFF).toByte()
                pkt[dataOffset++] = (chunkSize and 0xFF).toByte()
                pkt[dataOffset++] = ((chunkSize shr 8) and 0xFF).toByte()
                System.arraycopy(item.l2capPdu, offset, pkt, headerSize, chunkSize)
                val conn = connection
                val out = bulkOut
                val sent = if (conn != null && out != null)
                    synchronized(outLock) { conn.bulkTransfer(out, pkt, pkt.size, XFER_TIMEOUT_MS) }
                else -1
                traceRaw("TX USB_BULK_ACL handle=0x%04X pb=%d fragment=%d/%d usbResult=%d raw=%s".format(
                    item.handle, pbFlag, offset, item.l2capPdu.size, sent, hex(pkt)))
                if (item.l2capPdu.size <= 128) {
                    onLog("TX ACL legacy handle=0x%04X pb=%d fragmentLen=%d usbResult=%d l2cap=%s"
                        .format(item.handle, pbFlag, chunkSize, sent,
                            item.l2capPdu.joinToString(" ") { "%02X".format(it) }))
                }
                if (sent != pkt.size) {
                    synchronized(aclLock) {
                        aclCredits = minOf(aclBufferCount, aclCredits + 1)
                        aclLock.notifyAll()
                    }
                    onLog("TX ACL fragment failed handle=0x%04X offset=%d len=%d n=%d"
                        .format(item.handle, offset, chunkSize, sent))
                    break
                }
                // BTstack's source packet was already copied and acknowledged by sendAcl().
                // Do not emit one transport-packet-sent event per USB fragment.
                offset += chunkSize
            }
        }
    }

    /**
     * Initialise the controller and wait for every Command Complete before
     * handing ownership to BTstack. sendCommand() only queues work; returning
     * immediately here used to race enableBtstackBackend() against the event
     * reader, making automatic handover fail while manual retry worked.
     */
    fun runInitSequence(): Boolean {
        val commands = listOf(
            Hci.OG_HOST_CONTROLLER_BASEBAND to Hci.OCF_RESET,
            Hci.OG_INFORMATIONAL to Hci.OCF_READ_LOCAL_VERSION_INFORMATION,
            Hci.OG_INFORMATIONAL to Hci.OCF_READ_BD_ADDR,
            Hci.OG_INFORMATIONAL to Hci.OCF_READ_BUFFER_SIZE,
            Hci.OG_INFORMATIONAL to Hci.OCF_READ_LOCAL_SUPPORTED_FEATURES,
            Hci.OG_INFORMATIONAL to Hci.OCF_READ_LOCAL_SUPPORTED_COMMANDS,
            Hci.OG_HOST_CONTROLLER_BASEBAND to Hci.OCF_READ_LOCAL_NAME,
            Hci.OG_HOST_CONTROLLER_BASEBAND to Hci.OCF_SET_EVENT_MASK
        )
        val eventMask = byteArrayOf(
            0xFF.toByte(), 0xFF.toByte(), 0xFF.toByte(), 0xFF.toByte(),
            0xFF.toByte(), 0xFF.toByte(), 0xFF.toByte(), 0xFF.toByte())
        for ((index, command) in commands.withIndex()) {
            val before = initCcCount
            val params = if (index == commands.lastIndex) eventMask else ByteArray(0)
            if (!sendCommand(command.first, command.second, params)) {
                onLog("HCI init aborted: command " + (index + 1) + "/" + commands.size + " could not be queued")
                return false
            }
            val timeoutMs = if (index == 0) 5000L else 3000L
            val deadline = android.os.SystemClock.elapsedRealtime() + timeoutMs
            while (running && initCcCount <= before &&
                android.os.SystemClock.elapsedRealtime() < deadline) {
                try { Thread.sleep(10) } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    return false
                }
            }
            if (!running || initCcCount <= before) {
                onLog("HCI init timed out waiting for Command Complete " + (index + 1) + "/" + commands.size)
                return false
            }
            if (index == 0) Thread.sleep(300)
        }
        val before = initCcCount
        if (!sendCommand(Hci.OG_HOST_CONTROLLER_BASEBAND, Hci.OCF_SET_EVENT_FILTER, byteArrayOf(0x00))) {
            onLog("HCI init aborted: Set Event Filter could not be queued")
            return false
        }
        val deadline = android.os.SystemClock.elapsedRealtime() + 3000L
        while (running && initCcCount <= before &&
            android.os.SystemClock.elapsedRealtime() < deadline) {
            try { Thread.sleep(10) } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                return false
            }
        }
        if (!running || initCcCount <= before) {
            onLog("HCI init timed out waiting for Set Event Filter Command Complete")
            return false
        }
        onLog("HCI initialisation complete: all 9 Command Complete events received")
        return true
    }
}