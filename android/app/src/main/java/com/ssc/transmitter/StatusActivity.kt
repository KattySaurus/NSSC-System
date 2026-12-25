package com.ssc.transmitter

import android.content.Intent
import android.graphics.Typeface
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.ViewGroup
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat

/**
 * Live diagnostics dashboard: proves whether SSC is actually in use and at
 * what sample rate / bitrate, plus link, adapter and player state.
 * Refreshes once per second from the app-scoped singletons.
 */
class StatusActivity : AppCompatActivity() {

    private val app get() = applicationContext as SscApp
    private val handler = Handler(Looper.getMainLooper())
    private lateinit var body: TextView

    private val tick = object : Runnable {
        override fun run() {
            update()
            handler.postDelayed(this, 1000)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(16), dp(16), dp(16))
        }
        // Edge-to-edge: keep content above the navigation bar.
        ViewCompat.setOnApplyWindowInsetsListener(root) { v, insets ->
            val bars = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            v.setPadding(v.paddingLeft, v.paddingTop, v.paddingRight,
                maxOf(v.paddingBottom, bars.bottom))
            insets
        }

        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        header.addView(TextView(this).apply {
            text = "NSSC STATUS"
            textSize = 20f
            setTypeface(typeface, android.graphics.Typeface.BOLD)
            setTextColor(0xFFFFFFFF.toInt())
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        })
        header.addView(Button(this, null, 0).apply {
            text = "Close"
            setOnClickListener { finish() }
        })
        root.addView(header)

        body = TextView(this).apply {
            textSize = 12f
            typeface = Typeface.MONOSPACE
            setTextColor(0xFFB0BEC5.toInt())
            setPadding(0, dp(10), 0, 0)
            text = "gathering..."
        }
        val scroll = ScrollView(this).apply {
            addView(body, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
        }
        root.addView(scroll)

        val footer = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(8), 0, 0)
        }
        footer.addView(Button(this, null, 0).apply {
            text = "Copy diagnostics"
            textSize = 12f
            setOnClickListener { copyDiagnostics() }
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        })
        footer.addView(Button(this, null, 0).apply {
            text = "Share diagnostics"
            textSize = 12f
            setOnClickListener { shareDiagnostics() }
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        })
        root.addView(footer)

        setContentView(root)
    }

    override fun onResume() {
        super.onResume()
        handler.post(tick)
    }

    override fun onPause() {
        super.onPause()
        handler.removeCallbacks(tick)
    }

    private fun update() {
        val a = app.a2dp
        val h = app.hci
        val p = app.player
        val sb = StringBuilder()

        // --- Codec: the headline question ---
        if (a.negotiatedConfig != null && a.a2dpStarted) {
            sb.append("CODEC   SSC ACTIVE\n")
            sb.append("        cfg 0x%02X  (sink caps 0x%02X)\n"
                .format(a.negotiatedConfig ?: 0, a.sinkCapsByte ?: 0))
            sb.append("        %s | %d kHz | %d kbps live%s\n".format(
                a.mode.name, a.mode.sampleRate / 1000, a.streamBitrate / 1000,
                if (a.adaptiveBitrate) "  [ABR on]" else ""))
            sb.append("        frames %d | underruns %d\n\n".format(a.framesSent, a.underrunCount))
        } else if (a.connectedAddress != null) {
            sb.append("CODEC   not negotiated yet - link up, audio stream not started\n\n")
        } else {
            sb.append("CODEC   NOT CONNECTED - no headphones, SSC not in use\n\n")
        }

        // --- Link ---
        val link = when {
            a.connectedAddress == null -> "none"
            a.a2dpStarted -> "%s  STREAMING".format(a.connectedAddress)
            a.a2dpOpen -> "%s  connected, not streaming".format(a.connectedAddress)
            else -> "%s  ACL only".format(a.connectedAddress)
        }
        sb.append("LINK    %s\n".format(link))

        // --- Adapter ---
        if (h.isOpen) {
            sb.append("ADAPT   %s  %s\n".format(app.adapterName ?: "?", h.adapterVidPid ?: "?"))
            sb.append("        HCI init responses: %d\n".format(h.initCcCount))
            if (h.initCcCount == 0) {
                sb.append("        WARNING: adapter answered zero HCI commands\n")
            }
        } else {
            sb.append("ADAPT   not open\n")
        }
        sb.append('\n')

        // --- Player ---
        sb.append("PLAYER  ").append(
            if (p.isPlaying) "playing: %s | buffer %d%%".format(p.fileName, p.bufferFillPct)
            else "stopped").append('\n')

        val bonds = app.pairedAddresses()
        if (bonds.isNotEmpty()) sb.append("PAIRED  ").append(bonds.joinToString(", ")).append('\n')

        body.text = sb.toString()
    }

    private fun diagnosticsText(): String = buildString {
        append("--- STATUS SNAPSHOT ---\n")
        append(body.text).append("\n\n")
        append(app.hci.lastDescriptorDump ?: "(no descriptor dump yet)\n\n")
        append(app.logBus.file?.readText() ?: "(no log file yet)")
    }

    private fun copyDiagnostics() {
        val cm = getSystemService(android.content.Context.CLIPBOARD_SERVICE)
            as android.content.ClipboardManager
        cm.setPrimaryClip(android.content.ClipData.newPlainText("nssc-diagnostics",
            diagnosticsText()))
        android.widget.Toast.makeText(this, "Diagnostics copied", android.widget.Toast.LENGTH_LONG)
            .show()
    }

    private fun shareDiagnostics() {
        val i = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_SUBJECT, "NSSC diagnostics")
            putExtra(Intent.EXTRA_TEXT, diagnosticsText())
        }
        startActivity(Intent.createChooser(i, "Share NSSC diagnostics"))
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()
}