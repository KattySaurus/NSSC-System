package com.ssc.transmitter

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Typeface
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.View
import android.widget.ArrayAdapter
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import com.google.android.material.button.MaterialButton
import com.google.android.material.card.MaterialCardView

/** Simple, system-first UI for NSSC System. */
class SystemAudioActivity : AppCompatActivity() {
    private val app get() = application as SscApp
    private val prefs by lazy { getSharedPreferences("ssc_transmitter", MODE_PRIVATE) }

    private lateinit var adapterStatus: TextView
    private lateinit var connectionStatus: TextView
    private lateinit var captureStatus: TextView
    private lateinit var scanButton: MaterialButton
    private lateinit var disconnectButton: MaterialButton
    private lateinit var captureButton: MaterialButton
    private lateinit var modeSpinner: Spinner
    private lateinit var bitrateSpinner: Spinner
    private lateinit var pairedList: LinearLayout
    private lateinit var nearbyList: LinearLayout

    private val modes = listOf(A2dpSource.MODE_44, A2dpSource.MODE_48,
        A2dpSource.MODE_HIFI48, A2dpSource.MODE_UHQ96)
    private var selectedModeIndex = 0
    private var selectedBitrate = 0
    private var updatingOutput = false
    private var lastDeviceSignature = ""
    private val handler = Handler(Looper.getMainLooper())
    private val refreshTask = object : Runnable {
        override fun run() {
            if (!isFinishing) {
                refreshStatus()
                handler.postDelayed(this, 700)
            }
        }
    }

    private val recordAudioPermissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            if (granted) requestProjection()
            else Toast.makeText(this,
                "Android's audio permission is required for playback capture. NSSC does not record your microphone.",
                Toast.LENGTH_LONG).show()
        }

    private val projectionLauncher =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
            if (result.resultCode == Activity.RESULT_OK && result.data != null) {
                SystemAudioCaptureService.start(this, result.resultCode, result.data!!)
                captureStatus.text = "Starting capture…"
                captureButton.text = "Stop system audio"
            } else {
                Toast.makeText(this, "Capture permission was not granted", Toast.LENGTH_LONG).show()
                refreshStatus()
            }
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.statusBarColor = getColor(R.color.bg)
        window.navigationBarColor = getColor(R.color.bg)
        window.decorView.systemUiVisibility = 0
        buildInterface()
        app.maybeAutoConnect()
    }

    private fun buildInterface() {
        val scroll = ScrollView(this).apply { clipToPadding = false }
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(22), dp(20), dp(30))
            setBackgroundColor(getColor(R.color.bg))
        }
        scroll.addView(root)
        setContentView(scroll)

        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val brand = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; layoutParams = LinearLayout.LayoutParams(0, -2, 1f) }
        brand.addView(TextView(this).apply {
            text = "NSSC"
            textSize = 32f
            letterSpacing = -.035f
            setTextColor(getColor(R.color.brand))
            setTypeface(typeface, Typeface.BOLD)
        })
        brand.addView(TextView(this).apply {
            text = "SYSTEM AUDIO"
            textSize = 11f
            letterSpacing = .2f
            setTextColor(getColor(R.color.text_secondary))
            setTypeface(typeface, Typeface.BOLD)
        })
        header.addView(brand)
        header.addView(TextView(this).apply {
            text = "BETA"
            textSize = 10f
            letterSpacing = .12f
            setTextColor(getColor(R.color.brand))
            setPadding(dp(12), dp(7), dp(12), dp(7))
            background = roundedBackground(R.color.brand_soft, 30)
            setTypeface(typeface, Typeface.BOLD)
        })
        root.addView(header)
        root.addView(TextView(this).apply {
            text = "Your Android audio, transmitted over Samsung Seamless Codec."
            textSize = 15f
            setTextColor(getColor(R.color.text_secondary))
            setPadding(0, dp(10), 0, dp(20))
        })

        val overview = card(root)
        overview.addView(label("SYSTEM STATUS"))
        adapterStatus = TextView(this).apply {
            textSize = 14f
            setTextColor(getColor(R.color.text_primary))
            setPadding(0, dp(8), 0, dp(5))
        }
        overview.addView(adapterStatus)
        connectionStatus = TextView(this).apply {
            textSize = 13f
            setTextColor(getColor(R.color.text_secondary))
        }
        overview.addView(connectionStatus)

        section(root, "01  ·  HEADPHONES")
        val bluetooth = card(root)
        bluetooth.addView(TextView(this).apply {
            text = "Connect your Galaxy Buds"
            textSize = 17f
            setTextColor(getColor(R.color.text_primary))
            setTypeface(typeface, Typeface.BOLD)
        })
        bluetooth.addView(TextView(this).apply {
            text = "Put your headphones into Bluetooth pairing mode, then scan and select them. NSSC handles the Bluetooth pairing handshake and saves the link key, so the last-used headphones can be reconnected with one tap."
            textSize = 13f
            setTextColor(getColor(R.color.text_secondary))
            setPadding(0, dp(6), 0, dp(12))
        })
        scanButton = button("Scan for headphones", primary = true) { scanBluetooth() }
        bluetooth.addView(scanButton, matchWrap())
        pairedList = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        bluetooth.addView(pairedList)
        nearbyList = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        bluetooth.addView(nearbyList)
        disconnectButton = button("Disconnect headphones", primary = false) { disconnect() }
        bluetooth.addView(disconnectButton, matchWrap())

        section(root, "02  ·  SSC QUALITY")
        val output = card(root)
        output.addView(TextView(this).apply {
            text = "Audio output"
            textSize = 17f
            setTextColor(getColor(R.color.text_primary))
            setTypeface(typeface, Typeface.BOLD)
        })
        output.addView(label("CODEC MODE"))
        modeSpinner = Spinner(this)
        output.addView(modeSpinner, matchWrap())
        output.addView(label("BITRATE"))
        bitrateSpinner = Spinner(this)
        output.addView(bitrateSpinner, matchWrap())
        output.addView(TextView(this).apply {
            text = "Higher bitrates use more Bluetooth bandwidth. The selected mode and bitrate are saved independently."
            textSize = 12f
            setTextColor(getColor(R.color.text_secondary))
            setPadding(0, dp(6), 0, 0)
        })
        setupOutputSelectors()

        section(root, "03  ·  SYSTEM AUDIO")
        val capture = card(root)
        captureStatus = TextView(this).apply {
            textSize = 16f
            setTextColor(getColor(R.color.text_primary))
            setTypeface(typeface, Typeface.BOLD)
        }
        capture.addView(captureStatus)
        capture.addView(TextView(this).apply {
            text = "Capture eligible audio from other apps and send it to your headphones. Android will ask for permission each time capture starts. This copies the audio stream; it does not replace the phone's normal speaker or Bluetooth output."
            textSize = 13f
            setTextColor(getColor(R.color.text_secondary))
            setPadding(0, dp(7), 0, dp(14))
        })
        captureButton = button("Start system audio", primary = true) { toggleCapture() }
        capture.addView(captureButton, matchWrap())

        section(root, "MORE")
        val more = card(root)
        more.addView(button("Bluetooth settings & diagnostics", primary = false) {
            startActivity(Intent(this, SettingsActivity::class.java))
        }, matchWrap())
        more.addView(button("Open local music player", primary = false) {
            startActivity(Intent(this, PlayerActivity::class.java))
        }, matchWrap())
        more.addView(TextView(this).apply {
            text = "NSSC System · External USB Bluetooth adapter required"
            textSize = 11f
            setTextColor(getColor(R.color.text_secondary))
            gravity = Gravity.CENTER
            setPadding(0, dp(12), 0, 0)
        })
    }

    private fun setupOutputSelectors() {
        updatingOutput = true
        val modeAdapter = ArrayAdapter(this, android.R.layout.simple_spinner_item,
            modes.map { mode -> mode.name })
        modeAdapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
        modeSpinner.adapter = modeAdapter
        val savedConfig = prefs.getInt("sscModeConfig", A2dpSource.MODE_HIFI48.configByte)
        selectedModeIndex = modes.indexOfFirst { it.configByte == savedConfig }.coerceAtLeast(0)
        modeSpinner.setSelection(selectedModeIndex)
        rebuildBitrateSelector()
        modeSpinner.onItemSelectedListener = object : android.widget.AdapterView.OnItemSelectedListener {
            override fun onNothingSelected(parent: android.widget.AdapterView<*>?) = Unit
            override fun onItemSelected(parent: android.widget.AdapterView<*>?, view: View?, position: Int, id: Long) {
                if (updatingOutput || position == selectedModeIndex) return
                if (SystemAudioCaptureService.isCapturing()) {
                    modeSpinner.setSelection(selectedModeIndex)
                    Toast.makeText(this@SystemAudioActivity, "Stop capture before changing codec mode", Toast.LENGTH_SHORT).show()
                    return
                }
                selectedModeIndex = position
                val mode = modes[position]
                val saved = prefs.getInt("sscBitrate_${mode.configByte}", mode.defaultBitrate)
                selectedBitrate = mode.bitrates.firstOrNull { it == saved } ?: mode.defaultBitrate
                prefs.edit().putInt("sscModeConfig", mode.configByte)
                    .putString("sscModeName", mode.name).apply()
                updatingOutput = true
                rebuildBitrateSelector()
                updatingOutput = false
                applyOutputSettings()
            }
        }
        bitrateSpinner.onItemSelectedListener = object : android.widget.AdapterView.OnItemSelectedListener {
            override fun onNothingSelected(parent: android.widget.AdapterView<*>?) = Unit
            override fun onItemSelected(parent: android.widget.AdapterView<*>?, view: View?, position: Int, id: Long) {
                if (updatingOutput) return
                val mode = modes[selectedModeIndex]
                val bitrate = mode.bitrates.getOrNull(position) ?: return
                if (bitrate == selectedBitrate) return
                selectedBitrate = bitrate
                prefs.edit().putInt("sscBitrate_${mode.configByte}", bitrate).apply()
                applyOutputSettings()
            }
        }
        updatingOutput = false
    }

    private fun rebuildBitrateSelector() {
        val mode = modes[selectedModeIndex]
        if (selectedBitrate == 0) {
            val saved = prefs.getInt("sscBitrate_${mode.configByte}", mode.defaultBitrate)
            selectedBitrate = mode.bitrates.firstOrNull { it == saved } ?: mode.defaultBitrate
        }
        val adapter = ArrayAdapter(this, android.R.layout.simple_spinner_item,
            mode.bitrates.map { "${it / 1000} kbps" })
        adapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
        bitrateSpinner.adapter = adapter
        val index = mode.bitrates.indexOf(selectedBitrate).coerceAtLeast(0)
        bitrateSpinner.setSelection(index)
        prefs.edit().putInt("sscBitrate_${mode.configByte}", selectedBitrate).apply()
    }

    private fun applyOutputSettings() {
        val mode = modes[selectedModeIndex]
        val bitrate = selectedBitrate
        prefs.edit().putInt("sscModeConfig", mode.configByte)
            .putString("sscModeName", mode.name)
            .putInt("sscBitrate_${mode.configByte}", bitrate).apply()
        if (app.btstackActive) {
            app.btstack.configureAudio(mode, bitrate) { SystemAudioCaptureService.activeSource }
        }
        Toast.makeText(this, "${mode.sampleRate / 1000.0} kHz · ${bitrate / 1000} kbps", Toast.LENGTH_SHORT).show()
    }

    private fun scanBluetooth() {
        if (app.bluetoothScanActive) {
            app.btstack.stopInquiry()
            app.bluetoothScanActive = false
            scanButton.text = "Scan for headphones"
            return
        }
        if (!app.hci.isOpen || !app.btstackActive || !app.btstack.hostReady) {
            Toast.makeText(this, "Connect the USB adapter and wait for BTstack to initialise", Toast.LENGTH_LONG).show()
            return
        }
        app.btstackFound.clear()
        lastDeviceSignature = ""
        refreshDeviceLists()
        app.bluetoothScanActive = true
        scanButton.text = "Stop scanning"
        if (!app.btstack.startInquiry(8)) {
            app.bluetoothScanActive = false
            scanButton.text = "Scan for headphones"
            Toast.makeText(this, "Bluetooth scan could not start. Check the adapter status above.", Toast.LENGTH_LONG).show()
        }
    }

    private fun connect(address: String, name: String) {
        if (!app.hci.isOpen || !app.btstackActive || !app.btstack.hostReady) {
            Toast.makeText(this, "The USB Bluetooth transmitter is not ready yet", Toast.LENGTH_LONG).show()
            return
        }
        if (app.bluetoothScanActive) {
            app.btstack.stopInquiry()
            app.bluetoothScanActive = false
        }
        val mode = modes[selectedModeIndex]
        prefs.edit().putString("lastAddr", address)
            .putString("deviceName_${address}", name).apply()
        app.btstack.configureAudio(mode, selectedBitrate) { SystemAudioCaptureService.activeSource }
        if (app.btstack.connect(address)) {
            connectionStatus.text = "Connecting to $name…"
            Toast.makeText(this, "Connecting to $name. Confirm pairing on the headphones or phone if prompted.", Toast.LENGTH_LONG).show()
        } else {
            Toast.makeText(this, "Connection request failed. Check Bluetooth diagnostics.", Toast.LENGTH_LONG).show()
        }
        refreshStatus()
    }

    private fun disconnect() {
        if (SystemAudioCaptureService.isCapturing()) {
            Toast.makeText(this, "Stop system audio capture before disconnecting", Toast.LENGTH_LONG).show()
            return
        }
        app.btstack.disconnect()
        app.bluetoothFlowStatus = "Disconnected · ready to connect"
        refreshStatus()
    }

    private fun toggleCapture() {
        if (SystemAudioCaptureService.isCapturing()) {
            SystemAudioCaptureService.stop(this)
            captureStatus.text = "Stopping system audio…"
            captureButton.text = "Start system audio"
            return
        }
        if (Build.VERSION.SDK_INT < 29) {
            Toast.makeText(this, "System playback capture requires Android 10 or newer", Toast.LENGTH_LONG).show()
            return
        }
        if (!app.hci.isOpen || !app.btstackActive || !app.btstack.hostReady) {
            Toast.makeText(this, "Connect the USB Bluetooth adapter first", Toast.LENGTH_LONG).show()
            return
        }
        if (!app.btstack.sscReady) {
            Toast.makeText(this, "Connect your headphones before starting system audio", Toast.LENGTH_LONG).show()
            return
        }
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            recordAudioPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
        } else requestProjection()
    }

    private fun requestProjection() {
        val manager = getSystemService(MediaProjectionManager::class.java)
        projectionLauncher.launch(manager.createScreenCaptureIntent())
    }

    private fun refreshStatus() {
        if (!::adapterStatus.isInitialized) return
        val usbReady = app.hci.isOpen
        adapterStatus.text = when {
            !usbReady -> "USB adapter not connected"
            !app.btstackActive -> "USB connected · starting Bluetooth host…"
            !app.btstack.hostReady -> "USB connected · initialising BTstack…"
            else -> "USB adapter ready · ${app.adapterName ?: "Bluetooth transmitter"}"
        }
        adapterStatus.setTextColor(getColor(if (usbReady && app.btstackActive && app.btstack.hostReady) R.color.good else R.color.text_secondary))
        connectionStatus.text = app.bluetoothFlowStatus
        val connected = app.btstack.sscReady
        disconnectButton.visibility = if (connected || app.bluetoothFlowStatus.contains("Connecting", true) ||
            app.bluetoothFlowStatus.contains("connected", true)) View.VISIBLE else View.GONE
        scanButton.isEnabled = usbReady && app.btstackActive && app.btstack.hostReady
        scanButton.alpha = if (scanButton.isEnabled) 1f else .48f
        modeSpinner.isEnabled = !SystemAudioCaptureService.isCapturing()
        bitrateSpinner.isEnabled = !SystemAudioCaptureService.isCapturing()
        if (SystemAudioCaptureService.isCapturing()) {
            captureStatus.text = "System audio is live"
            captureStatus.setTextColor(getColor(R.color.good))
            captureButton.text = "Stop system audio"
        } else {
            captureStatus.text = "Ready to capture"
            captureStatus.setTextColor(getColor(R.color.text_primary))
            captureButton.text = "Start system audio"
        }
        scanButton.text = if (app.bluetoothScanActive) "Stop scanning" else "Scan for headphones"
        refreshDeviceLists()
    }

    private fun refreshDeviceLists() {
        if (!::pairedList.isInitialized) return
        val savedAddresses = (app.pairedAddresses() + listOfNotNull(prefs.getString("lastAddr", null)))
            .distinct()
        val discovered = app.btstackFound.toList()
        val signature = savedAddresses.joinToString(",") + "|" +
            discovered.joinToString("|") { "${it.address}:${it.name}:${it.rssi}" }
        if (signature == lastDeviceSignature) return
        lastDeviceSignature = signature
        pairedList.removeAllViews()
        if (savedAddresses.isNotEmpty()) {
            pairedList.addView(label("SAVED DEVICES"))
            savedAddresses.forEach { address ->
                val name = prefs.getString("deviceName_${address}", null) ?: "Previously used headphones"
                pairedList.addView(deviceButton("↻  $name", address) { connect(address, name) }, matchWrap())
            }
        }
        nearbyList.removeAllViews()
        if (discovered.isNotEmpty()) {
            nearbyList.addView(label("NEARBY DEVICES"))
            discovered.sortedByDescending { it.rssi }.forEach { device ->
                val name = device.name.ifBlank { "Unknown device" }
                nearbyList.addView(deviceButton(name, device.address) {
                    connect(device.address, name)
                }, matchWrap())
            }
        } else if (app.bluetoothScanActive) {
            nearbyList.addView(TextView(this).apply {
                text = "Searching nearby…"
                textSize = 13f
                setTextColor(getColor(R.color.text_secondary))
                setPadding(0, dp(8), 0, dp(8))
            })
        }
    }

    private fun deviceButton(name: String, address: String, click: () -> Unit) =
        button("$name\n$address", primary = false, click = click).apply {
            textAlignment = View.TEXT_ALIGNMENT_VIEW_START
            gravity = Gravity.CENTER_VERTICAL
        }

    private fun section(parent: LinearLayout, title: String) {
        parent.addView(TextView(this).apply {
            text = title
            textSize = 11f
            letterSpacing = .12f
            setTextColor(getColor(R.color.brand))
            setTypeface(typeface, Typeface.BOLD)
            setPadding(dp(2), dp(17), 0, dp(8))
        })
    }

    private fun label(value: String) = TextView(this).apply {
        text = value
        textSize = 10f
        letterSpacing = .13f
        setTextColor(getColor(R.color.brand))
        setTypeface(typeface, Typeface.BOLD)
        setPadding(0, dp(12), 0, dp(6))
    }

    private fun card(parent: LinearLayout): LinearLayout {
        val card = MaterialCardView(this).apply {
            setRadius(dp(18).toFloat())
            cardElevation = 0f
            strokeWidth = dp(1)
            setStrokeColor(getColor(R.color.outline))
            setCardBackgroundColor(getColor(R.color.surface))
            layoutParams = LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(5) }
        }
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(15), dp(16), dp(15))
        }
        card.addView(content)
        parent.addView(card)
        return content
    }

    private fun button(title: String, primary: Boolean, click: () -> Unit) =
        MaterialButton(this, null, com.google.android.material.R.attr.materialButtonStyle).apply {
            text = title
            isAllCaps = false
            textSize = 14f
            cornerRadius = dp(13)
            insetTop = 0
            insetBottom = 0
            minHeight = dp(48)
            setOnClickListener { click() }
            if (primary) {
                backgroundTintList = android.content.res.ColorStateList.valueOf(getColor(R.color.brand))
                setTextColor(getColor(R.color.on_brand))
            } else {
                backgroundTintList = android.content.res.ColorStateList.valueOf(getColor(R.color.surface_raised))
                strokeWidth = dp(1)
                setStrokeColor(android.content.res.ColorStateList.valueOf(getColor(R.color.outline)))
                setTextColor(getColor(R.color.text_primary))
            }
        }

    private fun matchWrap() = LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(7) }

    private fun roundedBackground(color: Int, radius: Int) =
        android.graphics.drawable.GradientDrawable().apply {
            setColor(getColor(color))
            cornerRadius = dp(radius).toFloat()
        }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    override fun onResume() {
        super.onResume()
        if (::adapterStatus.isInitialized) handler.post(refreshTask)
    }

    override fun onPause() {
        handler.removeCallbacks(refreshTask)
        super.onPause()
    }

    override fun onDestroy() {
        handler.removeCallbacks(refreshTask)
        super.onDestroy()
    }
}
