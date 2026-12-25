package com.ssc.transmitter

import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.EditText
import android.widget.ListView
import android.widget.LinearLayout
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager

/**
 * NSSC settings: adapter management, headphone discovery/pairing, SSC codec
 * configuration and diagnostics log. Everything here operates on the
 * application-scoped singletons in [SscApp], so changes apply immediately
 * and survive returning to the player.
 */
class SettingsActivity : AppCompatActivity() {
    private fun hideSystemNavigationBar() {
        WindowInsetsControllerCompat(window, window.decorView).apply {
            hide(WindowInsetsCompat.Type.navigationBars())
            systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        }
    }



    private val app get() = applicationContext as SscApp
    private val hci get() = app.hci
    private val a2dp get() = app.a2dp

    private lateinit var statusView: TextView
    private lateinit var statusCard: TextView
    private val statusHandler = android.os.Handler(android.os.Looper.getMainLooper())
    private val statusTick = object : Runnable {
        override fun run() {
            updateStatusCard()
            refreshBtstackScanResults()
            statusHandler.postDelayed(this, 1000)
        }
    }
    private lateinit var deviceList: ListView
    private lateinit var scanList: ListView
    private lateinit var addrInput: EditText
    private lateinit var modeCards: LinearLayout
    private lateinit var bitrateSpinner: Spinner
    private lateinit var abrCheck: android.widget.CheckBox
    private lateinit var cfgLabel: TextView
    private lateinit var scanButton: Button
    private lateinit var connectButton: Button
    private lateinit var pairingHint: TextView
    private var scanInProgress = false
    private val scanTimeout = Runnable { finishScanUi("Scan timed out. Select any devices found or try again.") }

    private val devices = mutableListOf<UsbDevice>()
    private val scanResults = mutableListOf<A2dpSource.DiscoveredDevice>()
    private var selectedAddr: String? = null
    private lateinit var deviceAdapter: ArrayAdapter<String>
    private lateinit var scanAdapter: ArrayAdapter<String>
    private val prefs by lazy { getSharedPreferences("ssc_transmitter", MODE_PRIVATE) }
    // Keep all four previously validated SSC output profiles available.
    private val codecModes = listOf(A2dpSource.MODE_44, A2dpSource.MODE_48, A2dpSource.MODE_HIFI48, A2dpSource.MODE_UHQ96)

    private val statusListener: (String) -> Unit = { s ->
        runOnUiThread { statusView.text = s; renderPairingHint(s) }
    }

    private fun renderPairingHint(status: String = app.logBus.lastStatus) {
        val value = status.lowercase()
        pairingHint.text = when {
            value.contains("streaming") -> "Connected and streaming SSC audio. You can return to the player."
            value.contains("pairing") -> "Pairing with your headphones… NSSC handles pairing automatically. Accept any confirmation shown by the earbuds."
            value.contains("paired") && (value.contains("secur") || value.contains("authenticat")) -> "Paired. Securing the Bluetooth link before opening the audio connection…"
            value.contains("paired") -> "Headphones paired. NSSC saved the pairing key for future connections."
            value.contains("connected to") || value.contains("connecting") -> "Connected to the earbuds. Completing pairing and Bluetooth security… Keep them nearby."
            value.contains("failed") || value.contains("error") -> "Connection needs attention: $status. Check pairing mode and try again."
            value.contains("disconnect") -> "Not connected. Select your headphones and tap Pair & connect."
            else -> "Select your headphones below, then tap Pair & connect. First-time pairing is automatic; later connections reuse the saved key."
        }
    }

    private fun finishScanUi(message: String? = null) {
        scanInProgress = false
        statusHandler.removeCallbacks(scanTimeout)
        if (::scanButton.isInitialized) { scanButton.text = "Scan nearby devices"; scanButton.isEnabled = true }
        if (message != null && ::pairingHint.isInitialized) pairingHint.text = message
    }

    /** Live STATUS card: codec/bitrate/kHz, link, adapter, player, paired MACs. */
    private fun updateStatusCard() {
        val a = app.a2dp
        val h = app.hci
        val p = app.player
        val sb = StringBuilder()
        sb.append("CODEC  ").append(
            if (a.negotiatedConfig != null)
                "SSC cfg=0x%02X (sink caps 0x%02X) | %s | %d kHz | %d kbps".format(
                    a.negotiatedConfig ?: 0, a.sinkCapsByte ?: 0, a.mode.name,
                    a.mode.sampleRate / 1000, a.streamBitrate / 1000)
            else "not negotiated - connect headphones first")
        sb.append('\n').append("LINK   ").append(
            when {
                a.connectedAddress == null -> "none"
                a.a2dpStarted -> "%s  STREAMING".format(a.connectedAddress)
                a.a2dpOpen -> "%s  connected, not streaming".format(a.connectedAddress)
                else -> "%s  ACL connected".format(a.connectedAddress)
            })
        sb.append('\n').append("ADAPT  ").append(
            if (h.isOpen) "%s  %s  init-responses=%d".format(
                app.adapterName ?: "?", h.adapterVidPid ?: "?", h.initCcCount)
            else "not open")
        if (h.isOpen && h.initCcCount == 0) {
            sb.append("\n       WARNING: adapter has not answered a single HCI command")
            sb.append("\n       (power? firmware? wrong interface?) - see diagnostics")
        }
        sb.append('\n').append("BTSTACK ").append(app.btstackStatus)
        sb.append('\n').append("PLAYER ").append(
            if (p.isPlaying) "playing: %s  buffer %d%%".format(p.fileName, p.bufferFillPct)
            else "stopped")
        val bonds = app.pairedAddresses()
        if (bonds.isNotEmpty()) sb.append('\n').append("PAIRED ").append(bonds.joinToString(", "))
        statusCard.text = sb.toString()
    }

    /** Copies descriptor dump + full log to the clipboard (no adb needed). */
    private fun copyDiagnostics() {
        val crashFile = java.io.File(getExternalFilesDir(null) ?: filesDir, "crash-latest.txt")
        val txt = buildString {
            append("NSSC DIAGNOSTICS\n")
            append("Persistent log: ${app.logBus.file?.absolutePath}\n\n")
            append(app.hci.lastDescriptorDump ?: "(no descriptor dump yet)\n")
            append("\n===== PERSISTENT LOG (survives app restarts) =====\n")
            append(app.logBus.file?.readText() ?: "(no log file yet)")
            append("\n===== JAVA CRASH REPORT =====\n")
            append(if (crashFile.exists()) crashFile.readText() else "(no Java uncaught exception recorded; a native crash may not create this file)")
        }
        val cm = getSystemService(android.content.Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
        cm.setPrimaryClip(android.content.ClipData.newPlainText("nssc-diagnostics", txt))
        android.widget.Toast.makeText(this, "Persistent diagnostics copied - paste to chat",
            android.widget.Toast.LENGTH_LONG).show()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        hideSystemNavigationBar()
        setContentView(R.layout.activity_settings)
        // Edge-to-edge (targetSdk 36): keep content above the navigation bar.
        androidx.core.view.ViewCompat.setOnApplyWindowInsetsListener(
            findViewById<android.view.View>(R.id.rootView)) { v, insets ->
            val bars = insets.getInsets(
                androidx.core.view.WindowInsetsCompat.Type.systemBars())
            v.setPadding(v.paddingLeft, v.paddingTop, v.paddingRight,
                maxOf(v.paddingBottom, bars.bottom))
            insets
        }

        statusView = findViewById(R.id.setStatus)
        statusCard = TextView(this).apply {
            textSize = 11f
            typeface = android.graphics.Typeface.MONOSPACE
            setTextColor(0xFFB0BEC5.toInt())
            setPadding(0, 8, 0, 0)
            text = "status: starting"
        }
        statusView.visibility = android.view.View.GONE
        val diagnosticsPanel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = android.view.View.GONE
            setPadding(dp(12), dp(8), dp(12), dp(8))
            setBackgroundColor(0xFF171A20.toInt())
        }
        diagnosticsPanel.addView(statusCard)
        val closeBtn = findViewById<android.view.View>(R.id.setBtnClose)
        val settingsParent = closeBtn.parent as android.view.ViewGroup
        // Keep the route back to the player visible even when the settings
        // content is long and the action buttons require scrolling.
        settingsParent.removeView(closeBtn)
        (statusView.parent as android.view.ViewGroup).addView(closeBtn,
            android.widget.LinearLayout.LayoutParams(
                android.view.ViewGroup.LayoutParams.WRAP_CONTENT,
                android.view.ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { marginStart = dp(8) })
        (closeBtn as? Button)?.apply {
            text = "← Player"
            textSize = 12f
            isAllCaps = false
            minWidth = 0
            setPadding(dp(10), paddingTop, dp(10), paddingBottom)
        }
        settingsParent.addView(settingsActionButton("ReplayGain settings") {
            startActivity(Intent(this@SettingsActivity, ReplayGainActivity::class.java))
        }, settingsParent.indexOfChild(closeBtn))
        settingsParent.addView(settingsActionButton("Audio effects & spatial") {
            startActivity(Intent(this@SettingsActivity, AudioDspActivity::class.java))
        }, settingsParent.indexOfChild(closeBtn))
        settingsParent.addView(settingsActionButton("Parametric EQ presets") {
            startActivity(Intent(this@SettingsActivity, PeqActivity::class.java))
        }, settingsParent.indexOfChild(closeBtn))
        settingsParent.addView(settingsActionButton("Check for updates") {
            NsscUpdater(this@SettingsActivity).check()
        }, settingsParent.indexOfChild(closeBtn))

        val diagnosticsCopyButton = settingsActionButton("Copy diagnostics") { copyDiagnostics() }
        diagnosticsPanel.addView(diagnosticsCopyButton)
        settingsParent.addView(diagnosticsPanel, settingsParent.indexOfChild(closeBtn))
        settingsParent.addView(settingsActionButton("Diagnostics & troubleshooting") {
            diagnosticsPanel.visibility =
                if (diagnosticsPanel.visibility == android.view.View.VISIBLE)
                    android.view.View.GONE else android.view.View.VISIBLE
        }, settingsParent.indexOfChild(closeBtn))
        settingsParent.addView(settingsActionButton("Send feedback") {
            val issuesUrl = "https://github.com/KattySaurus/NSSC-Player/issues"
            try {
                startActivity(Intent(Intent.ACTION_VIEW, android.net.Uri.parse(issuesUrl)))
            } catch (e: android.content.ActivityNotFoundException) {
                Toast.makeText(this@SettingsActivity, "No browser is available to open the feedback page.", Toast.LENGTH_LONG).show()
            }
        })

        deviceList = findViewById(R.id.setDeviceList)
        scanList = findViewById(R.id.setScanList)
        scanButton = findViewById(R.id.setBtnScan)
        connectButton = findViewById(R.id.setBtnConnect)
        pairingHint = TextView(this).apply {
            textSize = 12f
            setTextColor(0xFFB0BEC5.toInt())
            setPadding(0, (6 * resources.displayMetrics.density).toInt(), 0, (8 * resources.displayMetrics.density).toInt())
            text = "Select your headphones below, then tap Pair & connect."
        }
        (scanList.parent as android.view.ViewGroup).addView(pairingHint, (scanList.parent as android.view.ViewGroup).indexOfChild(scanList))
        addrInput = findViewById(R.id.setAddrInput)
        modeCards = findViewById(R.id.setModeCards)
        bitrateSpinner = findViewById(R.id.setBitrateSpinner)
        abrCheck = findViewById(R.id.setAbrCheck)
        cfgLabel = findViewById(R.id.setCfgLabel)

        deviceAdapter = ArrayAdapter(this, android.R.layout.simple_list_item_1)
        deviceList.adapter = deviceAdapter
        deviceList.isNestedScrollingEnabled = true
        scanList.isNestedScrollingEnabled = true
        // The lists live inside the settings ScrollView. Keep vertical drags
        // inside each fixed-height list instead of letting the parent steal them.
        listOf(deviceList, scanList).forEach { list ->
            list.setOnTouchListener { view, event ->
                when (event.actionMasked) {
                    android.view.MotionEvent.ACTION_DOWN,
                    android.view.MotionEvent.ACTION_MOVE ->
                        view.parent?.requestDisallowInterceptTouchEvent(true)
                    android.view.MotionEvent.ACTION_UP,
                    android.view.MotionEvent.ACTION_CANCEL ->
                        view.parent?.requestDisallowInterceptTouchEvent(false)
                }
                false
            }
        }
        deviceList.setOnItemClickListener { _, _, pos, _ ->
            if (pos < devices.size) onDevicePicked(devices[pos])
        }

        scanAdapter = ArrayAdapter(this, android.R.layout.simple_list_item_1)
        scanList.adapter = scanAdapter
        scanList.setOnItemClickListener { _, _, pos, _ ->
            if (pos < scanResults.size) {
                selectedAddr = scanResults[pos].address
                addrInput.setText(selectedAddr)
                pairingHint.text = "Selected " + (scanResults[pos].name?.takeIf { it.isNotBlank() } ?: "headphones") + " (" + selectedAddr + "). Tap Pair & connect."
            }
        }

        // Restore the exact mode by its stable config byte, then restore that
        // mode's bitrate independently. Never use a spinner index across modes.
        val savedConfig = prefs.getInt("sscModeConfig", A2dpSource.MODE_UHQ96.configByte)
        val savedMode = codecModes.indexOfFirst { it.configByte == savedConfig }
            .takeIf { it >= 0 } ?: codecModes.indexOf(A2dpSource.MODE_UHQ96)
        applyCodecSelection(savedMode, persist = false)

        // Dynamic (adaptive) bitrate toggle
        abrCheck.isChecked = prefs.getBoolean("abr", false)
        a2dp.adaptiveBitrate = abrCheck.isChecked
        abrCheck.setOnCheckedChangeListener { _, v ->
            prefs.edit().putBoolean("abr", v).apply()
            a2dp.adaptiveBitrate = v
            app.logBus.log("Adaptive bitrate: " + if (v) "ON (steps within selected mode)" else "OFF")
        }

        addrInput.setText(prefs.getString("lastAddr", ""))

        findViewById<Button>(R.id.setBtnRefresh).setOnClickListener { refreshDevices() }
        scanButton.setOnClickListener { onScan() }
        val btstackButton = Button(this).apply {
            text = if (app.btstackActive) "BTstack SSC active (default)" else "Retry BTstack startup"
            textSize = 12f
            isEnabled = !app.btstackActive
            setOnClickListener {
                isEnabled = false
                text = "Starting BTstack…"
                app.logBus.log("BTstack enable requested; preparing safe controller handover")
                Thread({
                    val result = try { app.enableBtstackBackend() } catch (t: Throwable) {
                        app.logBus.log("BTstack enable failed: ${t.javaClass.simpleName}: ${t.message}")
                        false
                    }
                    runOnUiThread {
                        if (result) {
                            text = "BTstack host starting…"
                            scanResults.clear()
                            app.btstackFound.clear()
                            scanAdapter.clear()
                            scanAdapter.add("BTstack starting. Wait for 'BTstack ready' before scanning.")
                            scanAdapter.notifyDataSetChanged()
                            Toast.makeText(this@SettingsActivity, "BTstack starting. Watch the status and diagnostics.", Toast.LENGTH_LONG).show()
                        } else {
                            text = "Retry BTstack startup"
                            Toast.makeText(this@SettingsActivity, "BTstack could not start. Check the stage shown above and copy diagnostics.", Toast.LENGTH_LONG).show()
                        }
                        isEnabled = !app.btstackActive || !result
                    }
                }, "nssc-btstack-enable").start()
            }
        }
        // Keep manual BTstack recovery with the USB adapter controls.
        val adapterActions = deviceList.parent as android.view.ViewGroup
        adapterActions.addView(btstackButton,
            android.view.ViewGroup.LayoutParams(
                android.view.ViewGroup.LayoutParams.MATCH_PARENT,
                android.view.ViewGroup.LayoutParams.WRAP_CONTENT))
        btstackButton.minWidth = 0
        val horizontalPadding = (12 * resources.displayMetrics.density).toInt()
        btstackButton.setPadding(horizontalPadding, btstackButton.paddingTop,
            horizontalPadding, btstackButton.paddingBottom)
        btstackButton.maxLines = 2
        btstackButton.isAllCaps = false
        connectButton.text = "Pair & connect"
        connectButton.setOnClickListener { onConnect() }
        findViewById<Button>(R.id.setBtnDisconnect).setOnClickListener { onDisconnect() }
        findViewById<Button>(R.id.setBtnClose).setOnClickListener { finish() }

        statusView.text = app.adapterName?.let { "$it - ${app.logBus.lastStatus}" }
            ?: "no adapter - ${app.logBus.lastStatus}"
    }

    override fun onResume() {
        super.onResume()
        hideSystemNavigationBar()
        app.logBus.addStatusListener(statusListener)
        statusHandler.post(statusTick)
        refreshDevices()
    }

    override fun onPause() {
        super.onPause()
        app.logBus.removeStatusListener(statusListener)
        statusHandler.removeCallbacks(statusTick)
    }

    // ------------------------------------------------------------------ adapter

    private fun refreshDevices() {
        val um = app.usbManager
        devices.clear()
        devices.addAll(um.deviceList.values)
        deviceAdapter.clear()
        if (devices.isEmpty()) {
            deviceAdapter.add("(no USB devices - plug the adapter in)")
        } else {
            devices.forEachIndexed { i, d ->
                deviceAdapter.add("#%d %04X:%04X %s".format(
                    i, d.vendorId, d.productId, d.productName ?: d.deviceName))
            }
        }
        deviceAdapter.notifyDataSetChanged()
        statusView.text = app.adapterName?.let { "$it - ${app.logBus.lastStatus}" }
            ?: "no adapter - ${app.logBus.lastStatus}"
    }

    private fun onDevicePicked(device: UsbDevice) {
        try {
            app.logBus.log("--- descriptors ---")
            app.logBus.log(hci.dumpDescriptors(app.usbManager, device))
            if (app.usbManager.hasPermission(device)) {
                app.openAdapter(device)
            } else {
                app.logBus.log("Requesting USB permission ...")
                app.requestPermission(device)
            }
        } catch (e: Exception) {
            app.logBus.log("onDevicePicked error: ${e.stackTraceToString().take(800)}")
            Toast.makeText(this, "Adapter open failed (see log)", Toast.LENGTH_LONG).show()
        }
    }

    // ------------------------------------------------------------------ discovery

    private fun refreshBtstackScanResults() {
        if (!app.btstackActive || app.btstackFound.isEmpty()) return
        val found = app.btstackFound.toList()
        val labels = found.map { d ->
            val name = d.name.ifBlank { "Name not yet available" }
            "$name\\n${d.address}  RSSI ${d.rssi} dBm"
        }
        val current = (0 until scanAdapter.count).map { scanAdapter.getItem(it) }
        if (labels == current) return
        scanResults.clear()
        scanResults.addAll(found.map { A2dpSource.DiscoveredDevice(it.address, it.name.takeIf { n -> n.isNotBlank() }) })
        scanAdapter.clear()
        labels.forEach { scanAdapter.add(it) }
        scanAdapter.notifyDataSetChanged()
    }

    private fun onScan() {
        if (scanInProgress) {
            if (app.btstackActive) app.btstack.stopInquiry() else a2dp.inquiryCancel()
            finishScanUi("Scan cancelled. Select a result or scan again.")
            return
        }
        if (!hci.isOpen) {
            Toast.makeText(this, "Connect the USB Bluetooth transmitter first", Toast.LENGTH_SHORT).show()
            return
        }
        scanInProgress = true
        scanButton.text = "Stop scan"
        scanResults.clear()
        app.btstackFound.clear()
        scanAdapter.clear()
        scanAdapter.add("Searching nearby Bluetooth devices…")
        scanAdapter.notifyDataSetChanged()
        pairingHint.text = "Searching nearby. Put your earbuds in pairing mode; discovered names will appear here."
        statusHandler.removeCallbacks(scanTimeout)
        statusHandler.postDelayed(scanTimeout, 30_000)
        if (app.btstackActive) {
            if (!app.btstack.startInquiry(4)) finishScanUi("Bluetooth host is not ready. Wait a moment and retry.")
            return
        }
        a2dp.inquiry(4) { found ->
            runOnUiThread {
                finishScanUi(if (found.isEmpty()) "No headphones found. Put them in pairing mode and try again." else "Found ${found.size} device(s). Tap your headphones, then Pair & connect.")
                scanResults.clear()
                scanResults.addAll(found)
                scanAdapter.clear()
                if (found.isEmpty()) scanAdapter.add("No devices found. Try again with headphones in pairing mode.")
                else found.forEach { device ->
                    val label = device.name?.takeIf { it.isNotBlank() } ?: "Name unavailable"
                    scanAdapter.add("$label\\n${device.address}")
                }
                scanAdapter.notifyDataSetChanged()
                app.logBus.log("Scan done: ${found.size} device(s). Select one, then Pair & connect.")
            }
        }
    }

    private fun onConnect() {
        val addr = addrInput.text.toString().trim().ifEmpty { selectedAddr }
        if (addr == null) {
            Toast.makeText(this, "Enter or scan a BD_ADDR first", Toast.LENGTH_SHORT).show()
            return
        }
        if (!hci.isOpen) {
            Toast.makeText(this, "Open an adapter first", Toast.LENGTH_SHORT).show()
            return
        }
        prefs.edit().putString("lastAddr", addr).apply()
        app.logBus.log("Connect requested: $addr (mode=${a2dp.mode.name} " +
            "${a2dp.bitrate} bps cfg=0x%02X)".format(a2dp.mode.configByte))
        connectButton.isEnabled = false
        connectButton.text = "Connecting…"
        pairingHint.text = "Connecting to $addr. Keep the earbuds awake and nearby."
        if (app.btstackActive) {
            app.btstack.configureAudio(a2dp.mode, a2dp.bitrate) { a2dp.pcmSource }
            if (!app.btstack.connect(addr)) {
                app.logBus.log("BTstack connection request was rejected; wait for its ready status and retry")
                Toast.makeText(this, "BTstack is not ready yet; wait a moment and retry", Toast.LENGTH_LONG).show()
            }
        } else a2dp.connect(addr)
        statusHandler.postDelayed({ if (!isFinishing) { connectButton.isEnabled = true; connectButton.text = "Pair & connect" } }, 1500)
    }

    private fun onDisconnect() {
        if (app.btstackActive) app.btstack.disconnect() else a2dp.disconnect()
    }

    // ------------------------------------------------------------------ codec

    private fun applyCodecSelection(idx: Int, persist: Boolean = true) {
        val mode = codecModes[idx]
        if (app.player.isPlaying || app.player.hasPendingPcm) {
            Toast.makeText(this, "Stop playback before changing the SSC output mode", Toast.LENGTH_LONG).show()
            renderCodecModes(codecModes.indexOfFirst { it.configByte == a2dp.mode.configByte }.coerceAtLeast(0))
            return
        }
        val savedBitrate = prefs.getInt("sscBitrate_${mode.configByte}", mode.defaultBitrate)
        val restoredBitrate = mode.bitrates.firstOrNull { it == savedBitrate } ?: mode.defaultBitrate
        if (persist) prefs.edit().putInt("sscModeConfig", mode.configByte).apply()
        a2dp.mode = mode
        a2dp.bitrate = restoredBitrate
        renderCodecModes(idx)
        updateBitrateSpinner(mode, restoredBitrate)
        if (app.btstackActive) {
            app.btstack.configureAudio(mode, mode.defaultBitrate) { a2dp.pcmSource }
        } else if (a2dp.connectedAddress != null) {
            app.logBus.log("SSC mode changed on legacy backend; disconnect and reconnect to renegotiate")
            a2dp.disconnect()
            Toast.makeText(this, "Codec changed. Reconnect your headphones to renegotiate SSC.", Toast.LENGTH_LONG).show()
        }
        app.logBus.log("SSC output selected: ${mode.name}, ${mode.sampleRate} Hz / ${mode.bitsPerSample}-bit")
    }

    private fun renderCodecModes(selectedIndex: Int) {
        modeCards.removeAllViews()
        codecModes.forEachIndexed { index, mode ->
            val selected = index == selectedIndex
            val card = com.google.android.material.card.MaterialCardView(this).apply {
                setRadius(dp(13).toFloat())
                setCardElevation(0f)
                setStrokeWidth(dp(if (selected) 2 else 1))
                setStrokeColor(if (selected) 0xFFB8F36B.toInt() else 0xFF303742.toInt())
                setCardBackgroundColor(if (selected) 0xFF202A1B.toInt() else 0xFF171A20.toInt())
                isClickable = true
                isFocusable = true
                contentDescription = "${mode.name}, ${if (selected) "selected" else "not selected"}"
                setOnClickListener { applyCodecSelection(index) }
            }
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = android.view.Gravity.CENTER_VERTICAL
                setPadding(dp(13), dp(11), dp(13), dp(11))
            }
            val marker = TextView(this).apply {
                text = if (selected) "●" else "○"
                textSize = 19f
                setTextColor(if (selected) 0xFFB8F36B.toInt() else 0xFF7D8794.toInt())
                setPadding(0, 0, dp(12), 0)
            }
            val textColumn = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            }
            val title = TextView(this).apply {
                text = when (mode.configByte) {
                    0x20 -> "SSC Standard · 44.1 kHz"
                    0x10 -> "SSC Standard · 48 kHz"
                    0x04 -> "SSC HiFi · 48 kHz"
                    else -> "SSC UHQ · 96 kHz"
                }
                textSize = 14f
                setTypeface(typeface, android.graphics.Typeface.BOLD)
                setTextColor(0xFFF2F3F5.toInt())
            }
            val detail = TextView(this).apply {
                text = "${mode.bitsPerSample}-bit PCM  ·  ${mode.bitrates.joinToString(" / ") { "${it / 1000}" }} kbps"
                textSize = 11f
                setTextColor(0xFF9AA1AD.toInt())
                setPadding(0, dp(3), 0, 0)
            }
            textColumn.addView(title)
            textColumn.addView(detail)
            row.addView(marker)
            row.addView(textColumn)
            card.addView(row)
            modeCards.addView(card, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(7) })
        }
    }

    private fun settingsActionButton(label: String, onClick: () -> Unit) =
        com.google.android.material.button.MaterialButton(this).apply {
            text = label
            textSize = 13f
            isAllCaps = false
            cornerRadius = dp(13)
            insetTop = dp(2)
            insetBottom = dp(2)
            setTextColor(0xFFE9EDF2.toInt())
            backgroundTintList = android.content.res.ColorStateList.valueOf(0xFF252B34.toInt())
            strokeWidth = dp(1)
            strokeColor = android.content.res.ColorStateList.valueOf(0xFF39424E.toInt())
            setOnClickListener { onClick() }
            layoutParams = android.view.ViewGroup.MarginLayoutParams(
                android.view.ViewGroup.LayoutParams.MATCH_PARENT, dp(48)).apply {
                bottomMargin = dp(7)
            }
        }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    private fun updateBitrateSpinner(m: A2dpSource.Mode, selectedBitrate: Int = a2dp.bitrate) {
        val names = m.bitrates.map { "%d kbps".format(it / 1000) }
        bitrateSpinner.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_item, names).apply {
            setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
        }
        val selectedIndex = m.bitrates.indexOf(selectedBitrate).takeIf { it >= 0 }
            ?: m.bitrates.indexOf(m.defaultBitrate).coerceAtLeast(0)
        bitrateSpinner.setSelection(selectedIndex, false)
        bitrateSpinner.onItemSelectedListener =
            object : android.widget.AdapterView.OnItemSelectedListener {
                override fun onItemSelected(p: android.widget.AdapterView<*>?, v: android.view.View?, pos: Int, id: Long) {
                    if (pos !in m.bitrates.indices) return
                    val chosen = m.bitrates[pos]
                    if (chosen == a2dp.bitrate) return
                    a2dp.bitrate = chosen
                    prefs.edit().putInt("sscBitrate_${m.configByte}", chosen).apply()
                    showCfg(m)
                    app.logBus.log("SSC bitrate selected: ${m.name}, ${chosen / 1000} kbps")
                    if (app.btstackActive) app.btstack.configureAudio(m, chosen) { a2dp.pcmSource }
                    else if (a2dp.connectedAddress != null) app.logBus.log("Bitrate changed on legacy backend; reconnect required to renegotiate")
                }
                override fun onNothingSelected(p: android.widget.AdapterView<*>?) {}
            }
        showCfg(m)
    }

    private fun showCfg(m: A2dpSource.Mode) {
        cfgLabel.text = "AVDTP mode 0x%02X  ·  %d Hz  ·  %d-bit  ·  %d kbps top rate".format(
            m.configByte, m.sampleRate, m.bitsPerSample, a2dp.bitrate / 1000)
    }
}