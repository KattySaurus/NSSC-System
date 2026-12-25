package com.ssc.transmitter

import android.content.Intent
import android.content.BroadcastReceiver
import android.content.IntentFilter
import android.graphics.Bitmap
import android.net.Uri
import android.os.Bundle
import android.widget.Button
import android.widget.CheckBox
import android.widget.ImageView
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import android.os.Handler
import android.os.Looper
import android.provider.OpenableColumns
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import kotlin.math.roundToInt

/**
 * NSSC main screen: a clean local music player.
 *
 * The Bluetooth transmitter side lives in [SettingsActivity] and in the
 * application-scoped singletons ([SscApp]); the adapter is opened
 * automatically when plugged in (permission asked once), and playback simply
 * feeds PCM into whatever SSC stream is connected.
 */
class MainActivity : AppCompatActivity() {

    private val app get() = applicationContext as SscApp
    private val a2dp get() = app.a2dp
    private val player get() = app.player

    private lateinit var statusChip: TextView
    private lateinit var artView: ImageView
    private lateinit var nowTitle: TextView
    private lateinit var nowSub: TextView
    private lateinit var sourceSpecs: TextView
    private lateinit var trackProgress: SeekBar
    private lateinit var timeCurrent: TextView
    private lateinit var timeRemaining: TextView
    private lateinit var btnPlay: Button
    private lateinit var btnPrev: Button
    private lateinit var btnNext: Button
    private lateinit var loopCheck: CheckBox
    private lateinit var volumeSeek: SeekBar
    private lateinit var volumeLabel: TextView
    private lateinit var btnPickFolder: Button
    private lateinit var libLabel: TextView
    private lateinit var libraryList: RecyclerView

    private val tracks = mutableListOf<Track>()
    private var trackAdapter: TrackAdapter? = null
    private var currentIndex = -1
    private var scanning = false
    private var playGen = 0 // guards stale onFinished callbacks
    private var paused = false
    private var pausedPositionMs = 0L
    private var seeking = false
    private val progressHandler = Handler(Looper.getMainLooper())
    private val progressTick = object : Runnable {
        override fun run() {
            updatePlaybackProgress()
            progressHandler.postDelayed(this, 500L)
        }
    }

    private val prefs by lazy { getSharedPreferences("ssc_transmitter", MODE_PRIVATE) }

    private val folderPicker =
        registerForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
            if (uri != null) {
                try {
                    contentResolver.takePersistableUriPermission(uri,
                        Intent.FLAG_GRANT_READ_URI_PERMISSION)
                } catch (_: Exception) {}
                prefs.edit().putString("libFolder", uri.toString()).apply()
                app.logBus.log("Library folder: $uri")
                scanLibrary(uri)
            }
        }

    private val statusListener: (String) -> Unit = { updateChip() }

    // AVRCP operation IDs from BTstack. Earbuds send press and release;
    // only the press edge should trigger a player action.
    private val remoteCommandListener: (Int, Boolean) -> Unit = { operation, pressed ->
        if (pressed) runOnUiThread {
            when (operation) {
                0x41 -> setVolumePercent(player.volumePercent + 10) // VOLUME_UP
                0x42 -> setVolumePercent(player.volumePercent - 10) // VOLUME_DOWN
                0x44 -> if (!player.isPlaying) onPlayStop() // PLAY
                0x46, 0x45 -> if (player.isPlaying) onPlayStop() // PAUSE / STOP
                0x4B -> if (tracks.isNotEmpty()) playTrack((currentIndex + 1).coerceAtLeast(0) % tracks.size) // FORWARD
                0x4C -> if (tracks.isNotEmpty()) playTrack(
                    if (currentIndex < 0) 0 else (currentIndex - 1 + tracks.size) % tracks.size) // BACKWARD
            }
        }
    }

    private val mediaCommandReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: android.content.Context?, intent: Intent?) {
            when (intent?.getStringExtra(PlaybackService.EXTRA_COMMAND)) {
                "play" -> if (!player.isPlaying) onPlayStop()
                "pause" -> if (player.isPlaying) onPlayStop()
                "next" -> if (tracks.isNotEmpty()) playTrack((currentIndex + 1).coerceAtLeast(0) % tracks.size)
                "previous" -> if (tracks.isNotEmpty()) playTrack(
                    if (currentIndex < 0) 0 else (currentIndex - 1 + tracks.size) % tracks.size)
                "seek" -> if (currentIndex in tracks.indices) {
                    val target = intent.getLongExtra(PlaybackService.EXTRA_POSITION, 0L)
                    playTrack(currentIndex, target.coerceIn(0L, tracks[currentIndex].durationMs))
                }
                "volume" -> {
                    val value = intent.getIntExtra(PlaybackService.EXTRA_VOLUME, 30).coerceIn(0, 100)
                    volumeSeek.progress = value
                    volumeLabel.text = "$value%"
                    player.volumePercent = value
                    prefs.edit().putInt("volumePercent", value).apply()
                }
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_player)
        // Edge-to-edge (targetSdk 36): keep content above the navigation bar.
        androidx.core.view.ViewCompat.setOnApplyWindowInsetsListener(
            findViewById<android.view.View>(R.id.rootView)) { v, insets ->
            val bars = insets.getInsets(
                androidx.core.view.WindowInsetsCompat.Type.systemBars())
            v.setPadding(v.paddingLeft, v.paddingTop, v.paddingRight,
                maxOf(v.paddingBottom, bars.bottom))
            insets
        }

        statusChip = findViewById(R.id.statusChip)
        artView = findViewById(R.id.artView)
        nowTitle = findViewById(R.id.nowTitle)
        nowSub = findViewById(R.id.nowSub)
        sourceSpecs = findViewById(R.id.sourceSpecs)
        trackProgress = findViewById(R.id.trackProgress)
        timeCurrent = findViewById(R.id.timeCurrent)
        timeRemaining = findViewById(R.id.timeRemaining)
        btnPlay = findViewById(R.id.btnPlay)
        btnPrev = findViewById(R.id.btnPrev)
        btnNext = findViewById(R.id.btnNext)
        loopCheck = findViewById(R.id.loopCheck)
        volumeSeek = findViewById(R.id.volumeSeek)
        volumeLabel = findViewById(R.id.volumeLabel)
        btnPickFolder = findViewById(R.id.btnPickFolder)
        libLabel = findViewById(R.id.libLabel)
        libraryList = findViewById(R.id.libraryList)
        androidx.core.content.ContextCompat.registerReceiver(this, mediaCommandReceiver,
            IntentFilter(PlaybackService.ACTION_COMMAND),
            androidx.core.content.ContextCompat.RECEIVER_NOT_EXPORTED)

        // Library list
        trackAdapter = TrackAdapter(tracks) { pos -> playTrack(pos) }
        trackAdapter?.let { a -> a.artLoader = { t, pos -> loadArtLazy(t, pos) } }
        findViewById<android.widget.Button>(R.id.libStopBtn).setOnClickListener {
            Library.cancelled = true
            app.logBus.log("scan stop requested")
        }
        libraryList.layoutManager = LinearLayoutManager(this)
        libraryList.adapter = trackAdapter

        findViewById<Button>(R.id.btnStatus).setOnClickListener {
            startActivity(Intent(this, StatusActivity::class.java))
        }
        findViewById<Button>(R.id.btnSettings).setOnClickListener {
            startActivity(Intent(this, SettingsActivity::class.java))
        }
        btnPickFolder.setOnClickListener { folderPicker.launch(null) }
        btnPlay.setOnClickListener { onPlayStop() }
        trackProgress.max = 1000
        trackProgress.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                if (fromUser && currentIndex in tracks.indices) {
                    val duration = tracks[currentIndex].durationMs
                    if (duration > 0L) {
                        val target = duration * progress / 1000L
                        timeCurrent.text = formatTime(target)
                        timeRemaining.text = "-${formatTime((duration - target).coerceAtLeast(0L))}"
                    }
                }
            }
            override fun onStartTrackingTouch(seekBar: SeekBar?) { seeking = true }
            override fun onStopTrackingTouch(seekBar: SeekBar?) {
                seeking = false
                if (currentIndex !in tracks.indices) return
                val duration = tracks[currentIndex].durationMs
                if (duration <= 0L) return
                val target = duration * (seekBar?.progress ?: 0) / 1000L
                if (paused) {
                    pausedPositionMs = target
                    updatePlaybackProgress()
                } else if (player.isPlaying) {
                    playTrack(currentIndex, target)
                }
            }
        })
        btnPrev.setOnClickListener {
            playTrack(if (tracks.isEmpty()) -1 else
                (currentIndex - 1 + tracks.size) % tracks.size)
        }
        btnNext.setOnClickListener {
            playTrack(if (tracks.isEmpty()) -1 else (currentIndex + 1) % tracks.size)
        }
        loopCheck.isChecked = prefs.getBoolean("loop", true)
        loopCheck.setOnCheckedChangeListener { _, v ->
            prefs.edit().putBoolean("loop", v).apply()
        }

        // USB Bluetooth uses NSSC's own A2DP stack, so Android's hardware
        // media-volume keys cannot control the remote stream. Apply digital
        // gain to PCM immediately before SSC encoding instead.
        val savedVolume = prefs.getInt("volumePercent", 30).coerceIn(0, 100)
        player.volumePercent = savedVolume
        volumeSeek.max = 100
        volumeSeek.progress = savedVolume
        volumeLabel.text = "$savedVolume%"
        volumeSeek.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                volumeLabel.text = "$progress%"
                player.volumePercent = progress
                PlaybackService.updateVolumeFromUi(progress)
            }
            override fun onStartTrackingTouch(seekBar: SeekBar?) {}
            override fun onStopTrackingTouch(seekBar: SeekBar?) {
                prefs.edit().putInt("volumePercent", volumeSeek.progress).apply()
            }
        })

        // Auto-advance when the current track reaches EOF (only while this
        // screen is alive; see onResume/onPause).
        player.onFinished = {
            val gen = playGen
            runOnUiThread { if (gen == playGen) onTrackFinished() }
        }

        // Keep remote controls active while Settings is displayed over this activity.
        app.btstack.onRemoteCommand = remoteCommandListener

        // Adapter auto-connect on app start (permission dialog once if needed)
        app.maybeAutoConnect()

        // Auto-rescan the remembered folder
        prefs.getString("libFolder", null)?.let { s ->
            try { scanLibrary(Uri.parse(s)) } catch (_: Exception) {
                libLabel.text = "stored folder unavailable - pick again"
            }
        }
        updateChip()
        updatePlaybackProgress()
    }

    override fun onResume() {
        super.onResume()
        app.logBus.addStatusListener(statusListener)
        progressHandler.removeCallbacks(progressTick)
        progressHandler.post(progressTick)
        updateChip()
    }

    override fun onDestroy() {
        try { unregisterReceiver(mediaCommandReceiver) } catch (_: Exception) {}
        if (app.btstack.onRemoteCommand === remoteCommandListener) app.btstack.onRemoteCommand = null
        super.onDestroy()
    }

    override fun onPause() {
        super.onPause()
        app.logBus.removeStatusListener(statusListener)
        progressHandler.removeCallbacks(progressTick)
    }

    private fun updateChip() {
        statusChip.text = buildString {
            append(app.adapterName ?: "no adapter")
            append(" - ")
            append(app.logBus.lastStatus)
        }
    }

    // ------------------------------------------------------------------ library

    private val artExec = java.util.concurrent.Executors.newSingleThreadExecutor()

    /** Lazy list art: one background loader, never during the scan itself. */
    private fun loadArtLazy(t: Track, pos: Int) {
        if (t.thumbnailArt != null) return
        artExec.execute {
            try {
                val art = Library.loadArtwork(this, t.uri, Library.ART_PX)
                if (art != null) {
                    t.thumbnailArt = art
                    runOnUiThread {
                        trackAdapter?.let { a ->
                            if (pos in 0 until a.itemCount) a.notifyItemChanged(pos)
                        }
                    }
                }
            } catch (_: Throwable) {}
        }
    }

    private fun scanLibrary(folder: Uri) {
        if (scanning) {
            Library.cancelled = true
            return
        }
        scanning = true
        Library.cancelled = false
        libLabel.text = "scanning..."
        Thread {
            val found = try {
                Library.scan(this, folder,
                    onProgress = { n ->
                        runOnUiThread { libLabel.text = "scanning... $n tracks" }
                    },
                    onSkip = { path, e ->
                        app.logBus.log("scan: skipped $path (${e.javaClass.simpleName}: ${e.message})")
                    },
                    onInfo = { msg -> app.logBus.log("scan: $msg") },
                    onFolder = { p, n ->
                        runOnUiThread { libLabel.text = "scanning: $p ($n tracks)" }
                    })
            } catch (e: Throwable) {
                runOnUiThread {
                    libLabel.text = "scan failed"
                    app.logBus.log("Library scan failed: ${e.stackTraceToString().take(800)}")
                }
                null
            }
            runOnUiThread {
                scanning = false
                if (found == null) return@runOnUiThread
                tracks.clear()
                tracks.addAll(found)
                trackAdapter?.notifyDataSetChanged()
                trackAdapter?.current = -1
                currentIndex = -1
                libLabel.text = if (Library.cancelled) "scan cancelled - ${tracks.size} tracks found"
                    else "%d tracks".format(tracks.size)
                app.logBus.log("Library scan: ${tracks.size} tracks" + if (Library.cancelled) " (cancelled)" else "")
                if (tracks.isEmpty()) {
                    nowTitle.text = "no audio files found in folder"
                }
            }
        }.start()
    }

    private fun playTrack(idx: Int, startPositionMs: Long = 0L) {
        if (idx < 0 || idx >= tracks.size) return
        val t = tracks[idx]
        playGen++
        try {
            val sourceFormat = player.inspect(t.uri)
            // The user-selected SSC mode is fixed for the session. Every source
            // is decoded and converted to this mode; tracks never renegotiate AVDTP.
            val selectedMode = a2dp.mode
            player.open(t.uri, selectedMode.sampleRate, startPositionMs, sourceFormat)
            player.looping = false // playlist handles continuation
            a2dp.pcmSource = player
            if (app.btstackActive) {
                app.btstack.configureAudio(selectedMode, a2dp.bitrate) { a2dp.pcmSource }
            }
            app.logBus.log("Source format: ${sourceFormat.sampleRate} Hz / ${sourceFormat.bitsPerSample}-bit / ${sourceFormat.channels} ch; converting to fixed SSC: ${selectedMode.name}")
            currentIndex = idx
            paused = false
            pausedPositionMs = 0L
            trackAdapter?.current = idx
            btnPlay.text = "Pause"
            nowTitle.text = t.title
            nowSub.text = buildString {
                append(t.artist)
                if (t.album.isNotBlank()) append("  -  ")
                if (t.album.isNotBlank()) append(t.album)
            }
            val sizeBytes = try {
                contentResolver.query(t.uri, arrayOf(OpenableColumns.SIZE), null, null, null)?.use { cursor ->
                    if (cursor.moveToFirst()) cursor.getLong(cursor.getColumnIndexOrThrow(OpenableColumns.SIZE)) else -1L
                } ?: -1L
            } catch (_: Exception) { -1L }
            val averageKbps = if (sizeBytes > 0L && t.durationMs > 0L)
                (sizeBytes * 8L / t.durationMs).toInt() else 0
            sourceSpecs.text = buildString {
                append(if (t.name.substringAfterLast('.', "").equals("flac", true)) "FLAC" else t.name.substringAfterLast('.', "AUDIO").uppercase())
                append(" · ")
                append(sourceFormat.bitsPerSample)
                append("-bit · ")
                append("%.1f kHz".format(sourceFormat.sampleRate / 1000.0))
                if (averageKbps > 0) append(" · ${averageKbps} kbps")
                if (sourceFormat.channels > 2) append(" · ${sourceFormat.channels} ch")
            }
            loadNowArt(t)
            trackProgress.isEnabled = t.durationMs > 0L
            updatePlaybackProgress()
            PlaybackService.publishTrack(this, t.title, t.artist, t.album, t.durationMs,
                t.uri.toString(), player.positionMs)
            app.logBus.log("Playing [%d/%d] %s: source %d Hz/%d-bit -> fixed SSC %d Hz/%d-bit at %d bps".format(
                idx + 1, tracks.size, t.name, sourceFormat.sampleRate, sourceFormat.bitsPerSample,
                selectedMode.sampleRate, selectedMode.bitsPerSample, a2dp.bitrate))
        } catch (e: Exception) {
            app.logBus.log("Playback open failed (%s): %s".format(t.name, e.message))
            Toast.makeText(this, "Cannot open: ${e.message}", Toast.LENGTH_LONG).show()
            // skip to next automatically
            if (tracks.size > 1) playTrack((idx + 1) % tracks.size)
        }
    }

    private fun loadNowArt(t: Track) {
        if (t.largeArt != null) {
            artView.setImageBitmap(t.largeArt)
            return
        }
        artView.setImageResource(android.R.drawable.ic_menu_report_image)
        Thread {
            val bmp: Bitmap? = Library.loadLargeArt(this, t.uri)
            t.largeArt = bmp
            t.largeArtLoaded = true
            runOnUiThread {
                if (bmp != null) artView.setImageBitmap(bmp)
            }
        }.start()
    }

    private fun setVolumePercent(value: Int) {
        val percent = value.coerceIn(0, 100)
        player.volumePercent = percent
        volumeSeek.progress = percent
        volumeLabel.text = "$percent%"
        prefs.edit().putInt("volumePercent", percent).apply()
        PlaybackService.updateVolumeFromUi(percent)
    }

    private fun onTrackFinished() {
        if (loopCheck.isChecked && currentIndex >= 0) {
            playTrack(currentIndex) // repeat current
        } else if (tracks.size > 0) {
            playTrack((currentIndex + 1) % tracks.size) // next, wrapping
        } else {
            btnPlay.text = "Play"
        }
    }

    private fun onPlayStop() {
        if (player.isPlaying) {
            pausedPositionMs = player.positionMs
            playGen++
            player.close()
            paused = true
            btnPlay.text = "Resume"
            nowSub.text = "${nowSub.text} · Paused"
            updatePlaybackProgress()
            PlaybackService.publishState(this, false, pausedPositionMs)
            return
        }
        if (paused && currentIndex in tracks.indices) {
            playTrack(currentIndex, pausedPositionMs)
            return
        }
        if (tracks.isEmpty()) {
            Toast.makeText(this, "Pick and scan a folder first", Toast.LENGTH_SHORT).show()
            return
        }
        playTrack(if (currentIndex in tracks.indices) currentIndex else 0, 0L)
    }

    private fun updatePlaybackProgress() {
        if (!::trackProgress.isInitialized) return
        val track = tracks.getOrNull(currentIndex)
        val duration = track?.durationMs ?: 0L
        if (duration <= 0L) {
            trackProgress.progress = 0
            timeCurrent.text = "0:00"
            timeRemaining.text = "--:--"
            return
        }
        val position = (if (paused) pausedPositionMs else player.positionMs).coerceIn(0L, duration)
        if (!seeking) trackProgress.progress = ((position * 1000L) / duration).toInt().coerceIn(0, 1000)
        timeCurrent.text = formatTime(position)
        timeRemaining.text = "-${formatTime((duration - position).coerceAtLeast(0L))}"
    }

    private fun formatTime(ms: Long): String {
        val totalSeconds = (ms / 1000L).coerceAtLeast(0L)
        val hours = totalSeconds / 3600L
        val minutes = (totalSeconds % 3600L) / 60L
        val seconds = totalSeconds % 60L
        return if (hours > 0L) "%d:%02d:%02d".format(hours, minutes, seconds)
            else "%d:%02d".format(minutes, seconds)
    }
}