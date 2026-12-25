package com.ssc.transmitter

import android.Manifest
import android.app.Activity
import android.content.pm.PackageManager
import android.content.Intent
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Spinner
import android.widget.ArrayAdapter
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import androidx.appcompat.app.AppCompatActivity

/** System-audio-first NSSC interface. The local-file player remains available separately. */
class SystemAudioActivity : AppCompatActivity() {
    private val app get() = application as SscApp
    private lateinit var statusText: TextView
    private lateinit var captureText: TextView
    private lateinit var devices: LinearLayout
    private lateinit var captureButton: Button
    private lateinit var scanButton: Button
    private lateinit var modeSpinner: Spinner
    private val handler = Handler(Looper.getMainLooper())
    private val modes = listOf(A2dpSource.MODE_44, A2dpSource.MODE_48,
        A2dpSource.MODE_HIFI48, A2dpSource.MODE_UHQ96)
    private var selectedModeIndex = 0
    private var lastDeviceSignature = ""
    private val refreshTask = object : Runnable {
        override fun run() { refreshStatus(); handler.postDelayed(this, 1000) }
    }

    private val recordAudioPermissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            if (granted) requestProjection() else
                Toast.makeText(this, "Android requires the audio permission for playback capture. No microphone recording is used.", Toast.LENGTH_LONG).show()
        }

    private val projectionLauncher =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
            if (result.resultCode == Activity.RESULT_OK && result.data != null) {
                SystemAudioCaptureService.start(this, result.resultCode, result.data!!)
                captureText.text = "Starting system audio capture…"
                captureButton.text = "Stop system audio"
            } else {
                Toast.makeText(this, "System audio capture permission was not granted", Toast.LENGTH_LONG).show()
            }
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.statusBarColor = getColor(R.color.bg)
        window.navigationBarColor = getColor(R.color.bg)
        buildInterface()
        app.maybeAutoConnect()
        handler.post(refreshTask)
    }

    private fun buildInterface() {
        val scroll = ScrollView(this)
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(22), dp(28), dp(22), dp(28))
            setBackgroundColor(getColor(R.color.bg))
        }
        scroll.addView(root)
        setContentView(scroll)

        root.addView(TextView(this).apply {
            text = "NSSC"
            textSize = 34f
            setTextColor(getColor(R.color.brand))
            setTypeface(typeface, android.graphics.Typeface.BOLD)
        })
        root.addView(TextView(this).apply {
            text = "SYSTEM"
            textSize = 13f
            letterSpacing = .24f
            setTextColor(getColor(R.color.text_secondary))
        })
        root.addView(TextView(this).apply {
            text = "Send Android playback to your Galaxy Buds using Samsung Seamless Codec."
            textSize = 15f
            setTextColor(getColor(R.color.text_primary))
            setPadding(0, dp(12), 0, dp(22))
        })

        section(root, "BLUETOOTH TRANSMITTER")
        statusText = body(root, "Waiting for USB Bluetooth adapter…")
        scanButton = action(root, "Scan for headphones") { scanBluetooth() }
        devices = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        root.addView(devices)

        section(root, "SSC OUTPUT")
        modeSpinner = Spinner(this)
        modeSpinner.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item,
            modes.map { it.name })
        val prefs = getSharedPreferences("ssc_transmitter", MODE_PRIVATE)
        val savedMode = prefs.getInt("sscModeConfig", A2dpSource.MODE_HIFI48.configByte)
        selectedModeIndex = modes.indexOfFirst { it.configByte == savedMode }.coerceAtLeast(0)
        modeSpinner.setSelection(selectedModeIndex)
        modeSpinner.onItemSelectedListener = object : android.widget.AdapterView.OnItemSelectedListener {
            override fun onNothingSelected(parent: android.widget.AdapterView<*>?) {}
            override fun onItemSelected(parent: android.widget.AdapterView<*>?, view: View?, position: Int, id: Long) {
                if (position == selectedModeIndex) return
                if (SystemAudioCaptureService.isCapturing()) {
                    modeSpinner.setSelection(selectedModeIndex)
                    Toast.makeText(this@SystemAudioActivity, "Stop system capture before changing SSC mode", Toast.LENGTH_SHORT).show()
                    return
                }
                selectedModeIndex = position
                val mode = modes[position]
                prefs.edit().putInt("sscModeConfig", mode.configByte)
                    .putString("sscModeName", mode.name).apply()
                if (app.btstackActive) {
                    val rate = prefs.getInt("sscBitrate_${mode.configByte}", mode.defaultBitrate)
                    app.btstack.configureAudio(mode, rate) { SystemAudioCaptureService.activeSource }
                }
            }
        }
        root.addView(modeSpinner, matchWrap())

        section(root, "SYSTEM AUDIO")
        captureText = body(root, if (SystemAudioCaptureService.isCapturing())
            "Capture is active" else "Capture is stopped")
        captureButton = action(root,
            if (SystemAudioCaptureService.isCapturing()) "Stop system audio" else "Start system audio") {
            toggleCapture()
        }
        root.addView(TextView(this).apply {
            text = "Android will ask for audio permission and screen-recording permission. NSSC copies eligible app playback as PCM and sends it through SSC. This does not reroute Android's normal output, so the phone may continue playing the same audio. Protected or capture-blocked apps may remain silent."
            textSize = 12f
            setTextColor(getColor(R.color.text_secondary))
            setPadding(0, dp(8), 0, dp(12))
        })

        section(root, "MORE")
        action(root, "Bluetooth settings & diagnostics") {
            startActivity(Intent(this, SettingsActivity::class.java))
        }
        action(root, "Open local music player") {
            startActivity(Intent(this, PlayerActivity::class.java))
        }
    }

    private fun scanBluetooth() {
        if (app.bluetoothScanActive) {
            app.btstack.stopInquiry()
            app.bluetoothScanActive = false
            scanButton.text = "Scan for headphones"
            return
        }
        if (!app.hci.isOpen || !app.btstackActive || !app.btstack.hostReady) {
            Toast.makeText(this, "Connect the USB Bluetooth adapter and wait for BTstack to initialise", Toast.LENGTH_LONG).show()
            return
        }
        app.btstackFound.clear()
        app.bluetoothScanActive = true
        scanButton.text = "Stop scanning"
        if (!app.btstack.startInquiry(6)) {
            app.bluetoothScanActive = false
            scanButton.text = "Scan for headphones"
            Toast.makeText(this, "Bluetooth scan could not start", Toast.LENGTH_LONG).show()
        }
    }

    private fun connect(address: String) {
        val prefs = getSharedPreferences("ssc_transmitter", MODE_PRIVATE)
        val mode = modes.firstOrNull { it.configByte == prefs.getInt("sscModeConfig", A2dpSource.MODE_HIFI48.configByte) }
            ?: A2dpSource.MODE_HIFI48
        val saved = prefs.getInt("sscBitrate_${mode.configByte}", mode.defaultBitrate)
        val bitrate = mode.bitrates.firstOrNull { it == saved } ?: mode.defaultBitrate
        if (app.bluetoothScanActive) app.btstack.stopInquiry()
        app.btstack.configureAudio(mode, bitrate) { SystemAudioCaptureService.activeSource }
        if (app.btstack.connect(address)) {
            prefs.edit().putString("lastAddr", address).apply()
            Toast.makeText(this, "Connecting to headphones…", Toast.LENGTH_SHORT).show()
        } else Toast.makeText(this, "Connection request failed", Toast.LENGTH_LONG).show()
    }

    private fun toggleCapture() {
        if (SystemAudioCaptureService.isCapturing()) {
            SystemAudioCaptureService.stop(this)
            captureText.text = "Stopping capture…"
            captureButton.text = "Start system audio"
            return
        }
        if (Build.VERSION.SDK_INT < 29) {
            Toast.makeText(this, "System playback capture requires Android 10 or newer", Toast.LENGTH_LONG).show()
            return
        }
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            recordAudioPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
        } else {
            requestProjection()
        }
    }

    private fun requestProjection() {
        val manager = getSystemService(MediaProjectionManager::class.java)
        projectionLauncher.launch(manager.createScreenCaptureIntent())
    }

    private fun refreshStatus() {
        if (isFinishing) return
        statusText.text = buildString {
            append("USB: ").append(app.adapterName ?: if (app.hci.isOpen) "Connected" else "Not connected")
            append("\nBTstack: ").append(if (app.btstackActive) app.btstackStatus else "Waiting for adapter")
            append("\nHeadphones: ").append(app.bluetoothFlowStatus)
        }
        modeSpinner.isEnabled = !SystemAudioCaptureService.isCapturing()
        if (SystemAudioCaptureService.isCapturing()) {
            captureText.text = "Capturing Android playback · PCM input active"
            captureButton.text = "Stop system audio"
        } else if (captureButton.text.toString() != "Start system audio") {
            captureText.text = "Capture is stopped"
            captureButton.text = "Start system audio"
        }
        scanButton.text = if (app.bluetoothScanActive) "Stop scanning" else "Scan for headphones"
        val discovered = app.btstackFound.toList()
        val signature = discovered.joinToString("|") { "${it.address}:${it.name}" }
        if (signature != lastDeviceSignature) {
            lastDeviceSignature = signature
            devices.removeAllViews()
            discovered.forEach { device ->
                val button = Button(this).apply {
                    text = "${device.name.ifBlank { "Unknown device" }}  ·  ${device.address}"
                    isAllCaps = false
                    setOnClickListener { connect(device.address) }
                }
                devices.addView(button, matchWrap())
            }
        }
    }

    private fun section(parent: LinearLayout, title: String) {
        parent.addView(TextView(this).apply {
            text = title
            textSize = 11f
            letterSpacing = .12f
            setTextColor(getColor(R.color.brand_variant))
            setPadding(0, dp(18), 0, dp(8))
            setTypeface(typeface, android.graphics.Typeface.BOLD)
        })
    }

    private fun body(parent: LinearLayout, value: String): TextView =
        TextView(this).apply {
            text = value
            textSize = 14f
            setTextColor(getColor(R.color.text_primary))
            setPadding(0, dp(4), 0, dp(12))
            parent.addView(this)
        }

    private fun action(parent: LinearLayout, title: String, click: () -> Unit): Button =
        Button(this).apply {
            text = title
            isAllCaps = false
            setOnClickListener { click() }
            parent.addView(this, matchWrap())
        }

    private fun matchWrap() = LinearLayout.LayoutParams(
        LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
        bottomMargin = dp(8)
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    override fun onDestroy() {
        handler.removeCallbacks(refreshTask)
        super.onDestroy()
    }
}
