package com.ssc.transmitter

import android.app.Application
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.util.Log
import java.io.File
import java.io.FileOutputStream
import java.io.BufferedOutputStream
import java.nio.charset.StandardCharsets
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/** Custom action used for the USB permission PendingIntent broadcast. */
const val ACTION_USB_PERMISSION = "android.hardware.usb.action.USB_PERMISSION"

/**
 * Central log + status bus. Activities subscribe in onResume and unsubscribe
 * in onPause; every log line also goes to a timestamped file for evidence.
 */
class LogBus {
    private val logListeners = CopyOnWriteArrayList<(String) -> Unit>()
    private val statusListeners = CopyOnWriteArrayList<(String) -> Unit>()
    private val fmt = SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.US)
    private val fileLock = Any()
    private val pendingFileLines = LinkedBlockingQueue<String>(8192)

    /** Append-only across launches; disk writes are isolated from audio/BT callbacks. */
    @Volatile
    var file: File? = null
        set(value) { synchronized(fileLock) { field = value } }

    init {
        Thread({
            val batch = ArrayList<String>(64)
            while (!Thread.currentThread().isInterrupted) {
                try {
                    val first = pendingFileLines.poll(250, TimeUnit.MILLISECONDS) ?: continue
                    batch.add(first)
                    pendingFileLines.drainTo(batch, 63)
                    val target = synchronized(fileLock) { file }
                    if (target != null) {
                        try {
                            target.parentFile?.mkdirs()
                            BufferedOutputStream(FileOutputStream(target, true), 32 * 1024).use { stream ->
                                for (line in batch) {
                                    stream.write(line.toByteArray(StandardCharsets.UTF_8))
                                    stream.write(10)
                                }
                                // Flush the batch, but never fsync from a real-time caller.
                                stream.flush()
                            }
                        } catch (e: Exception) {
                            Log.e("Nssc", "Could not persist diagnostic batch", e)
                        }
                    }
                    batch.clear()
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                }
            }
        }, "nssc-log-writer").apply {
            isDaemon = true
            start()
        }
    }

    @Volatile
    var lastStatus: String = "starting"
        private set

    fun log(msg: String) {
        val timestamp = synchronized(fmt) { fmt.format(Date()) }
        val line = "$timestamp $msg"
        Log.d("Nssc", msg)
        // Non-blocking: diagnostic disk I/O must never stall PCM production or BT.
        if (!pendingFileLines.offer(line)) {
            Log.w("Nssc", "Diagnostic file queue full; dropping one persisted line")
        }
        for (l in logListeners) try { l(line) } catch (_: Exception) {}
    }

    fun status(s: String) {
        lastStatus = s
        for (l in statusListeners) try { l(s) } catch (_: Exception) {}
    }

    fun addLogListener(l: (String) -> Unit) { logListeners.add(l) }
    fun removeLogListener(l: (String) -> Unit) { logListeners.remove(l) }
    fun addStatusListener(l: (String) -> Unit) { statusListeners.add(l) }
    fun removeStatusListener(l: (String) -> Unit) { statusListeners.remove(l) }
}

/**
 * Application scope: owns the USB HCI transport, the A2DP/SSC source and the
 * file player so they survive activity switches (player <-> settings).
 *
 * Also runs the USB auto-connect flow: when an adapter with an HCI interface
 * appears (app start or attach broadcast), it is opened automatically; if
 * permission has not been granted yet, the system dialog is shown exactly
 * once per device (per session).
 */
class SscApp : Application() {

    companion object {
        lateinit var instance: SscApp
            private set
    }

    val logBus = LogBus()
    val hci: UsbHciManager by lazy { UsbHciManager { logBus.log(it) } }
    val a2dp: A2dpSource by lazy {
        A2dpSource(hci, this, { logBus.log(it) }, { logBus.status(it) })
    }
    val player: FilePlayer by lazy { FilePlayer(this).apply {
        onDiagnostic = { logBus.log("Playback: $it") }
        peqProcessor = PeqStore.loadActiveProcessor(this@SscApp, targetRate)
        dspProcessor = AudioDspStore.load(this@SscApp, targetRate)
        hrtfProcessor = HrtfStore.load(this@SscApp, targetRate)
    } }
    val btstackFound = CopyOnWriteArrayList<BtstackBackend.DiscoveredDevice>()
    @Volatile var bluetoothFlowStatus: String = "Waiting for USB Bluetooth adapter"
    @Volatile var bluetoothScanActive: Boolean = false
    @Volatile var btstackActive = false
        private set
    @Volatile var btstackStatus: String = "Not enabled"
        private set
    val btstack: BtstackBackend by lazy {
        BtstackBackend(this, hci, { logBus.log(it) },
            { device ->
                val index = btstackFound.indexOfFirst { it.address == device.address }
                if (index >= 0) btstackFound[index] = device else btstackFound.add(device)
            },
            { state ->
                btstackStatus = state
                val message = state.lowercase()
                when {
                    message.contains("scan complete") -> {
                        bluetoothScanActive = false
                        bluetoothFlowStatus = "Found ${btstackFound.size} device(s) · names may still be resolving"
                    }
                    message.contains("ssc stream started") ||
                        message.contains("a2dp media transport ready") -> {
                        bluetoothFlowStatus = "Connected · SSC audio transport ready"
                    }
                    message.contains("a2dp stream stopped") ||
                        message.contains("stream stopped") -> {
                        bluetoothFlowStatus = "Connected · audio transport stopped"
                    }
                    message.contains("acl connected") ->
                        bluetoothFlowStatus = "Bluetooth link connected · setting up A2DP"
                    message.contains("ssc setconfiguration submitted") ->
                        bluetoothFlowStatus = "Bluetooth connected · negotiating SSC codec"
                    message.contains("pairing failed") ->
                        bluetoothFlowStatus = "Pairing failed · put the headphones back in pairing mode and retry"
                    message.contains("pairing complete") || message == "paired" ->
                        bluetoothFlowStatus = "Paired · establishing the audio connection"
                    message.contains("connection failed") ||
                        message.contains("request rejected") ||
                        message.contains("mode unsupported") ||
                        message.contains("endpoint") && message.contains("missing") ||
                        message.contains("unavailable") ->
                        bluetoothFlowStatus = "Connection issue · $state"
                    message.contains("disconnected") ->
                        bluetoothFlowStatus = "Disconnected · ready to connect"
                    message == "disconnecting" ->
                        bluetoothFlowStatus = "Disconnecting…"
                    message.contains("a2dp connection started") ->
                        bluetoothFlowStatus = "Bluetooth connection started · waiting for A2DP"
                }
                logBus.status("BTstack: $state")
                logBus.log("BTstack state: $state")
            })
    }

    /** Switch controller ownership from the legacy protocol engine to BTstack. */
    @Synchronized fun enableBtstackBackend(): Boolean {
        if (btstackActive) return true
        if (!hci.isOpen) { logBus.log("BTstack switch refused: USB adapter is not open"); return false }
        if (hci.initCcCount < 9) { logBus.log("BTstack switch refused: USB adapter initialisation is incomplete (${hci.initCcCount}/9 HCI command responses)"); return false }
        // Check JNI availability before shutting down the legacy stack. A missing
        // ABI/library must never turn a settings-button tap into an app crash.
        val backend = try { btstack } catch (t: Throwable) {
            logBus.log("BTstack backend construction failed: ${t.javaClass.simpleName}: ${t.message}")
            return false
        }
        if (!backend.prepare()) {
            logBus.log("BTstack not enabled; legacy A2DP remains active")
            return false
        }
        btstackStatus = "Stopping legacy Bluetooth engine…"
        logBus.log("Stopping legacy A2DP engine before handing HCI ownership to BTstack")
        try { a2dp.shutdown() } catch (t: Throwable) {
            btstackStatus = "Handover blocked: legacy engine did not stop"
            logBus.log("Legacy A2DP shutdown error: ${t.javaClass.simpleName}: ${t.message}")
            return false
        }
        val started = try { backend.start() } catch (t: Throwable) {
            logBus.log("BTstack start failed safely: ${t.javaClass.simpleName}: ${t.message}")
            false
        }
        btstackActive = started
        btstackStatus = if (started) "Starting BTstack host…" else "BTstack start failed; restart required"
        if (!started) logBus.log("BTstack failed to start; restart app to restore legacy backend")
        return started
    }

    @Volatile
    var adapterName: String? = null

    /** BD_ADDRs of devices this app has paired (stored link keys). */
    fun pairedAddresses(): List<String> =
        getSharedPreferences("ssc_transmitter", Context.MODE_PRIVATE).all.keys
            .filter { it.startsWith("linkkey_") }
            .map { it.removePrefix("linkkey_").uppercase().chunked(2).joinToString(":") }
    private var lastDevice: UsbDevice? = null
    private var lastReopenMs = 0L
        private set

    /** VID:PID keys we already asked permission for this session. */
    private val permissionRequested = mutableSetOf<Int>()

    val usbManager: UsbManager get() = getSystemService(UsbManager::class.java)

    override fun onCreate() {
        super.onCreate()
        instance = this

        // Crash capture: any uncaught exception (UI or background thread) is
        // written to crash-latest.txt so it can be pulled after the fact.
        val crashFile = File(getExternalFilesDir(null) ?: filesDir, "crash-latest.txt")
        val prevHandler = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { t, e ->
            try {
                FileOutputStream(crashFile, true).use { stream ->
                    stream.write("\n=== JAVA FATAL ${Date()} thread=${t.name} ===\n${e.stackTraceToString()}\n".toByteArray(StandardCharsets.UTF_8))
                    stream.fd.sync()
                }
            } catch (_: Exception) {}
            Log.e("Nssc", "FATAL in ${t.name}", e)
            prevHandler?.uncaughtException(t, e)
        }

        val dir = getExternalFilesDir(null) ?: filesDir
        logBus.file = File(dir, "nssc-current.log")
        logBus.log("\n=== NSSC APP START ${Date()} pid=${android.os.Process.myPid()} ===")
        logBus.log("Persistent log: ${logBus.file?.absolutePath}")

        registerReceiver(usbReceiver, IntentFilter().apply {
            addAction(UsbManager.ACTION_USB_DEVICE_ATTACHED)
            addAction(UsbManager.ACTION_USB_DEVICE_DETACHED)
            addAction(ACTION_USB_PERMISSION)
        }, Context.RECEIVER_EXPORTED)

        // Auto-recovery: when the adapter's IN endpoint fails persistently
        // (bulkTransfer errors), tear down and re-open the connection once
        // per 15 s instead of leaving the app half-dead.
        hci.onTransportLost = {
            val d = lastDevice
            val now = System.currentTimeMillis()
            if (d != null && adapterName != null && now - lastReopenMs > 15_000) {
                lastReopenMs = now
                logBus.log("Transport lost - attempting automatic re-open ...")
                hci.close()
                openAdapter(d)
            }
        }
    }

    /**
     * Find an external adapter with an HCI interface and open it. Called on
     * app start and on every USB attach broadcast. Non-HCI USB devices (hubs,
     * storage, ...) are ignored. Permission is requested at most once per
     * device per session; once granted it persists across restarts.
     */
    fun maybeAutoConnect() {
        val um = usbManager
        for (dev in um.deviceList.values) {
            if (hci.findHciInterface(dev) == null) continue
            val key = (dev.vendorId and 0xFFFF) or ((dev.productId and 0xFFFF) shl 16)
            if (um.hasPermission(dev)) {
                openAdapter(dev)
            } else if (permissionRequested.add(key)) {
                logBus.log("Requesting USB permission for " +
                    "${dev.productName ?: dev.deviceName} ...")
                requestPermission(dev)
            }
            return
        }
    }

    fun requestPermission(device: UsbDevice) {
        val pi = PendingIntent.getBroadcast(this, 0,
            Intent(ACTION_USB_PERMISSION).setPackage(packageName),
            PendingIntent.FLAG_MUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        usbManager.requestPermission(device, pi)
    }

    /** Open + initialise the adapter and hand it to the A2DP source. */
    fun openAdapter(device: UsbDevice) {
        if (hci.isOpen) {
            logBus.log("adapter already open - ignoring")
            return
        }
        try {
            logBus.log("--- descriptors ---")
            logBus.log(hci.dumpDescriptors(usbManager, device))
            val ok = hci.open(usbManager, device)
            if (!ok) {
                logBus.status("adapter open failed")
                return
            }
            adapterName = device.productName ?: device.deviceName
            lastDevice = device
            // init sequence off the UI thread (bulk transfers block)
            a2dp.start()
            Thread({
                try {
                    if (!hci.runInitSequence()) {
                        logBus.status("USB HCI initialisation incomplete; BTstack handover cancelled")
                        logBus.log("BTstack auto-start skipped because HCI init did not receive all 9 command responses")
                        return@Thread
                    }
                    logBus.log("USB HCI initialisation complete; handing controller to BTstack")
                    if (!enableBtstackBackend())
                        logBus.status("BTstack auto-start failed; open Settings and inspect diagnostics")
                } catch (e: Exception) {
                    logBus.log("init sequence / BTstack handover error: ${e.stackTraceToString().take(1000)}")
                    logBus.status("Bluetooth initialisation failed")
                }
            }, "hci-init").start()
            logBus.status("adapter ready")
            logBus.log("Adapter opened: $adapterName")
        } catch (e: Exception) {
            logBus.log("openAdapter error: ${e.stackTraceToString().take(800)}")
            logBus.status("adapter open failed")
        }
    }

    private val usbReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            when (intent?.action) {
                UsbManager.ACTION_USB_DEVICE_ATTACHED -> {
                    logBus.log("USB attached")
                    maybeAutoConnect()
                }
                UsbManager.ACTION_USB_DEVICE_DETACHED -> {
                    logBus.log("USB detached")
                    adapterName = null
                    // NOTE: no a2dp.shutdown() here - the executor must survive
                    // so the adapter can be re-plugged and re-opened. The
                    // streaming/signalling threads die on their own when sends
                    // start failing.
                    hci.close()
                    logBus.status("adapter removed")
                }
                ACTION_USB_PERMISSION -> {
                    val dev = intent.getParcelableExtra(
                        UsbManager.EXTRA_DEVICE, UsbDevice::class.java)
                    val granted = intent.getBooleanExtra(
                        UsbManager.EXTRA_PERMISSION_GRANTED, false)
                    logBus.log("USB permission ${dev?.deviceName}: $granted")
                    if (granted && dev != null) {
                        // Re-resolve the live instance: while the dialog was up
                        // the USB stack may have re-enumerated, and
                        // openDevice() on a stale UsbDevice throws
                        // SecurityException.
                        val fresh = usbManager.deviceList.values
                            .firstOrNull { it.deviceName == dev.deviceName }
                        if (fresh == null) {
                            logBus.log("warn: device no longer listed; using stale instance")
                        }
                        openAdapter(fresh ?: dev)
                    }
                }
            }
        }
    }
}