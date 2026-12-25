package com.ssc.transmitter

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.OpenableColumns
import android.widget.Toast
import org.json.JSONArray
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import kotlin.math.roundToInt
import kotlin.random.Random
import java.util.concurrent.Executors
import java.util.concurrent.ConcurrentHashMap

/** Compose front end for the existing application-scoped SSC audio engine. */
class PlayerActivity : AppCompatActivity() {
    private val app get() = application as SscApp
    private val player get() = app.player
    private val a2dp get() = app.a2dp
    private val prefs by lazy { getSharedPreferences("ssc_transmitter", MODE_PRIVATE) }

    private val ui = androidx.compose.runtime.mutableStateOf(PlayerUiState())
    private val libraryTracks = mutableListOf<Track>()
    private val playbackQueue = PlaybackQueue<Track>({ it.uri.toString() }, { it.folderPath })
    private var libraryUri: Uri? = null
    private var currentTrack: Track? = null
    private var paused = false
    private var pausedPositionMs = 0L
    private var absoluteVolumeActive = false
    private var currentFolder = ""
    private var sourceSpecs = ""
    private var volumePercent = 100
    private var replayGainEnabled = true
    private var scanGeneration = 0
    private var lastSessionPersistAtMs = 0L
    private val artworkExecutor = Executors.newFixedThreadPool(4) { runnable ->
        Thread(runnable, "nssc-artwork-worker").apply { isDaemon = true }
    }
    private val pendingArtwork = ConcurrentHashMap.newKeySet<String>()

    private val handler = Handler(Looper.getMainLooper())
    private val progressTask = object : Runnable {
        override fun run() {
            if (player.isPlaying) {
                val position = player.positionMs
                ui.value = ui.value.copy(positionMs = position,
                    durationMs = currentTrack?.durationMs ?: 0L)
                val now = System.currentTimeMillis()
                if (now - lastSessionPersistAtMs >= 5_000L) {
                    persistPlaybackSession(position)
                    lastSessionPersistAtMs = now
                }
            }
            handler.postDelayed(this, 500L)
        }
    }

    private val notificationPermission =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            app.logBus.log(if (granted) "Notification permission granted" else
                "Notification permission denied; lock-screen notification visibility may be limited")
        }

    private val folderPicker =
        registerForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
            if (uri != null) {
                try {
                    contentResolver.takePersistableUriPermission(uri,
                        Intent.FLAG_GRANT_READ_URI_PERMISSION)
                } catch (_: Exception) {}
                libraryUri = uri
                prefs.edit().putString("libFolder", uri.toString()).apply()
                scanLibrary(uri)
            }
        }

    private val importPlaylistPicker =
        registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
            if (uri != null) importM3u(uri)
        }

    private val exportPlaylistPicker =
        registerForActivityResult(ActivityResultContracts.CreateDocument("audio/x-mpegurl")) { uri ->
            if (uri != null) exportM3u(uri)
        }

    private val statusListener: (String) -> Unit = { runOnUiThread { refreshUi() } }
    private val remoteCommand: (Int, Boolean) -> Unit = { operation, pressed ->
        if (pressed) runOnUiThread {
            when (operation) {
                0x41 -> setVolume(volumePercent + 5)
                0x42 -> setVolume(volumePercent - 5)
                // AVRCP PLAY and PAUSE are separate commands, not toggles.
                // Idempotence prevents duplicate press reports reversing the action.
                0x44 -> if (!player.isPlaying) togglePlayback()
                0x45, 0x46 -> if (player.isPlaying) togglePlayback()
                0x4B -> nextTrack()
                0x4C -> previousTrack()
                else -> app.logBus.log("Unhandled AVRCP passthrough operation 0x%02X".format(operation))
            }
        }
    }

    private val mediaReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            when (intent?.getStringExtra(PlaybackService.EXTRA_COMMAND)) {
                "play" -> if (!player.isPlaying) togglePlayback()
                "pause" -> if (player.isPlaying) togglePlayback()
                "sleepTimer" -> if (player.isPlaying) {
                    pausedPositionMs = player.positionMs
                    player.close()
                    paused = true
                    persistPlaybackSession(pausedPositionMs)
                    PlaybackService.publishState(this@PlayerActivity, false, pausedPositionMs)
                    Toast.makeText(this@PlayerActivity, "Sleep timer paused playback", Toast.LENGTH_SHORT).show()
                    refreshUi()
                }
                "next" -> nextTrack()
                "previous" -> previousTrack()
                "seek" -> seekTo(intent.getLongExtra(PlaybackService.EXTRA_POSITION, 0L))
                "volume" -> applySystemVolume(intent.getIntExtra(PlaybackService.EXTRA_VOLUME, 30))
            }
        }
    }

    private var activeDecoderErrorListener: ((String) -> Unit)? = null

    private fun decoderErrorListenerFor(track: Track): (String) -> Unit = { message ->
        runOnUiThread {
            // A slow decoder thread from the previous track must never skip the
            // new track after a rapid user-initiated track change.
            if (currentTrack?.uri != track.uri) return@runOnUiThread
            app.logBus.log("Playback decoder error for " + track.name + ": " + message)
            player.close()
            paused = false
            Toast.makeText(this, "Skipping unreadable track: " + track.title,
                Toast.LENGTH_LONG).show()
            val next = playbackQueue.next()
            if (next != null) handler.post { playTrack(next) }
            else {
                PlaybackService.publishState(this, false, 0L)
                refreshUi()
            }
        }
    }

    private val finishedListener: () -> Unit = {
        runOnUiThread {
            val next = playbackQueue.next()
            if (next != null) playTrack(next)
            else {
                paused = false
                ui.value = ui.value.copy(isPlaying = false,
                    positionMs = currentTrack?.durationMs ?: 0L)
                persistPlaybackSession(currentTrack?.durationMs ?: 0L)
                PlaybackService.publishState(this, false, currentTrack?.durationMs ?: 0L)
            }
        }
    }

    private fun hideSystemNavigationBar() {
        WindowInsetsControllerCompat(window, window.decorView).apply {
            hide(WindowInsetsCompat.Type.navigationBars())
            systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        hideSystemNavigationBar()
        val savedConfig = prefs.getInt("sscModeConfig", -1)
        a2dp.mode = when (savedConfig) {
            A2dpSource.MODE_44.configByte -> A2dpSource.MODE_44
            A2dpSource.MODE_48.configByte -> A2dpSource.MODE_48
            A2dpSource.MODE_HIFI48.configByte -> A2dpSource.MODE_HIFI48
            A2dpSource.MODE_UHQ96.configByte -> A2dpSource.MODE_UHQ96
            else -> when (prefs.getString("sscModeName", null)) {
                A2dpSource.MODE_44.name -> A2dpSource.MODE_44
                A2dpSource.MODE_48.name -> A2dpSource.MODE_48
                A2dpSource.MODE_HIFI48.name -> A2dpSource.MODE_HIFI48
                else -> A2dpSource.MODE_UHQ96
            }
        }
        val savedBitrate = prefs.getInt("sscBitrate_${a2dp.mode.configByte}", a2dp.mode.defaultBitrate)
        a2dp.bitrate = a2dp.mode.bitrates.firstOrNull { it == savedBitrate } ?: a2dp.mode.defaultBitrate
        prefs.edit().putInt("sscModeConfig", a2dp.mode.configByte).apply()
        volumePercent = prefs.getInt("volumePercent", 100).coerceIn(0, 100)
        replayGainEnabled = prefs.getBoolean("replayGainEnabled", true)
        player.volumePercent = volumePercent
        if (Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED) {
            notificationPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
        ContextCompat.registerReceiver(this, mediaReceiver,
            IntentFilter(PlaybackService.ACTION_COMMAND), ContextCompat.RECEIVER_NOT_EXPORTED)

        setContent {
            NsscPlayerTheme {
                NsscPlayerScreen(
                    state = ui.value,
                    onTabChange = { ui.value = ui.value.copy(tab = it) },
                    onPlayPause = ::togglePlayback,
                    onPrevious = ::previousTrack,
                    onNext = ::nextTrack,
                    onSeek = ::seekTo,
                    onVolume = ::setVolume,
                    onPickFolder = { folderPicker.launch(null) },
                    onRescan = { libraryUri?.let(::scanLibrary) },
                    onImportPlaylist = { importPlaylistPicker.launch(arrayOf("audio/x-mpegurl", "audio/mpegurl", "audio/x-m3u", "text/plain")) },
                    onExportPlaylist = { exportPlaylistPicker.launch("NSSC-Queue.m3u8") },
                    onSleepTimer = { minutes ->
                        if (player.isPlaying) {
                            PlaybackService.setSleepTimer(this, minutes)
                            Toast.makeText(this, if (minutes == 0) "Sleep timer cancelled"
                                else "Sleep timer set for $minutes minutes", Toast.LENGTH_SHORT).show()
                        } else {
                            Toast.makeText(this, "Start playback before setting a sleep timer",
                                Toast.LENGTH_SHORT).show()
                        }
                    },
                    onFolderClick = { path ->
                        currentFolder = path
                        refreshUi()
                        loadVisibleTrackArtwork()
                    },
                    onFolderPlay = ::playFolder,
                    onTrackClick = ::playSelectedTrack,
                    onShuffleAll = ::shuffleAll,
                    onQueueTrack = ::enqueueTrack,
                    onRemoveQueuedTrack = ::removeQueuedTrack,
                    onMoveQueuedTrack = ::moveQueuedTrack,
                    onScanBluetooth = ::scanBluetooth,
                    onConnectBluetooth = ::connectBluetooth,
                    onSelectSscMode = ::selectSscMode,
                    onDisconnectBluetooth = {
                        try { app.btstack.disconnect() }
                        catch (t: Throwable) { app.logBus.log("Disconnect failed: ${t.message}") }
                        app.bluetoothFlowStatus = "Disconnect requested"
                        refreshUi()
                    },
                    onEqualizer = {
                        startActivity(Intent(this, AudioDspActivity::class.java))
                    },
                    onSettings = {
                        startActivity(Intent(this, SettingsActivity::class.java))
                    }
                )
            }
        }

        player.onFinished = finishedListener
        app.btstack.onRemoteCommand = remoteCommand
        app.maybeAutoConnect()

        prefs.getString("libFolder", null)?.let {
            try {
                libraryUri = Uri.parse(it)
                scanLibrary(libraryUri!!)
            } catch (_: Exception) {
                app.logBus.log("Stored music folder is unavailable; choose it again")
            }
        }
        refreshUi()
    }

    override fun onResume() {
        super.onResume()
        hideSystemNavigationBar()
        val savedReplayGain = prefs.getBoolean("replayGainEnabled", true)
        if (savedReplayGain != replayGainEnabled) setReplayGainEnabled(savedReplayGain)
        app.logBus.addStatusListener(statusListener)
        handler.removeCallbacks(progressTask)
        handler.post(progressTask)
        refreshUi()
    }

    override fun onPause() {
        persistPlaybackSession()
        app.logBus.removeStatusListener(statusListener)
        handler.removeCallbacks(progressTask)
        super.onPause()
    }

    override fun onDestroy() {
        persistPlaybackSession()
        handler.removeCallbacks(progressTask)
        try { unregisterReceiver(mediaReceiver) } catch (_: Exception) {}
        if (app.btstack.onRemoteCommand === remoteCommand) app.btstack.onRemoteCommand = null
        if (player.onFinished === finishedListener) player.onFinished = null
        activeDecoderErrorListener?.let { if (player.onError === it) player.onError = null }
        super.onDestroy()
    }

    private fun refreshUi() {
        val status = app.logBus.lastStatus
        val ready = app.btstackActive && app.btstack.hostReady
        ui.value = ui.value.copy(
            tracks = libraryTracks.toList(),
            currentTrack = currentTrack,
            isPlaying = player.isPlaying,
            positionMs = if (player.isPlaying) player.positionMs else pausedPositionMs,
            durationMs = currentTrack?.durationMs ?: 0L,
            volumePercent = volumePercent,
            replayGainEnabled = replayGainEnabled,
            sourceSpecs = sourceSpecs,
            libraryName = libraryUri?.lastPathSegment?.substringAfterLast(':') ?: "No music folder selected",
            scanning = ui.value.scanning,
            currentFolder = currentFolder,
            adapterName = app.adapterName ?: "No USB adapter detected",
            adapterReady = app.hci.isOpen,
            btstackStatus = if (app.btstackActive) app.btstackStatus else "Not enabled",
            connectionStatus = status,
            btstackReady = ready,
            absoluteVolumeActive = absoluteVolumeActive,
            shuffleScope = playbackQueue.shuffleScope,
            queuedTracks = playbackQueue.manualUpcomingSnapshot(),
            queueSize = playbackQueue.manualUpcomingCount(),
            discoveredDevices = app.btstackFound.toList(),
            bluetoothFlowStatus = app.bluetoothFlowStatus,
            scanningBluetooth = app.bluetoothScanActive,
            sscReady = app.btstackActive && app.btstack.sscReady,
            sscModeName = a2dp.mode.name
        )
    }

    private fun selectSscMode(name: String) {
        val mode = when (name) {
            A2dpSource.MODE_44.name -> A2dpSource.MODE_44
            A2dpSource.MODE_48.name -> A2dpSource.MODE_48
            A2dpSource.MODE_HIFI48.name -> A2dpSource.MODE_HIFI48
            A2dpSource.MODE_UHQ96.name -> A2dpSource.MODE_UHQ96
            else -> return
        }
        if (player.isPlaying || player.hasPendingPcm) {
            Toast.makeText(this, "Stop playback before changing the SSC output mode", Toast.LENGTH_LONG).show()
            refreshUi()
            return
        }
        val savedBitrate = prefs.getInt("sscBitrate_${mode.configByte}", mode.defaultBitrate)
        val bitrate = mode.bitrates.firstOrNull { it == savedBitrate } ?: mode.defaultBitrate
        a2dp.mode = mode
        a2dp.bitrate = bitrate
        prefs.edit()
            .putString("sscModeName", mode.name)
            .putInt("sscModeConfig", mode.configByte)
            .apply()
        if (app.btstackActive) app.btstack.configureAudio(mode, bitrate) { SystemAudioCaptureService.activeSource ?: a2dp.pcmSource }
        app.logBus.log("SSC mode selected: ${mode.name} @ ${bitrate} bps")
        refreshUi()
    }

    private fun scanBluetooth() {
        if (app.bluetoothScanActive) {
            try { app.btstack.stopInquiry() } catch (t: Throwable) {
                app.logBus.log("Stopping Bluetooth scan failed: ${t.message}")
            }
            app.bluetoothScanActive = false
            app.bluetoothFlowStatus = "Scan stopped"
            refreshUi()
            return
        }
        if (!app.hci.isOpen || !app.btstackActive || !app.btstack.hostReady) {
            app.bluetoothFlowStatus = "Connect the USB adapter and wait for BTstack to become ready"
            refreshUi()
            return
        }
        app.btstackFound.clear()
        app.bluetoothScanActive = true
        app.bluetoothFlowStatus = "Scanning · put your headphones in pairing mode"
        val started = try { app.btstack.startInquiry(4) } catch (t: Throwable) {
            app.logBus.log("Bluetooth scan failed: ${t.stackTraceToString().take(1000)}")
            false
        }
        if (!started) {
            app.bluetoothScanActive = false
            app.bluetoothFlowStatus = "Scan could not start · check BTstack status"
        }
        refreshUi()
    }

    private fun connectBluetooth(address: String) {
        if (!app.btstackActive || !app.btstack.hostReady) {
            app.bluetoothFlowStatus = "BTstack is not ready yet"
            refreshUi()
            return
        }
        try {
            if (app.bluetoothScanActive) {
                app.btstack.stopInquiry()
                app.bluetoothScanActive = false
            }
            app.logBus.log("Player UI connect requested: $address")
            app.btstack.configureAudio(a2dp.mode, a2dp.bitrate) { SystemAudioCaptureService.activeSource ?: a2dp.pcmSource }
            val queued = app.btstack.connect(address)
            if (queued) {
                prefs.edit().putString("lastAddr", address).apply()
                app.bluetoothFlowStatus = "Connecting to $address · waiting for A2DP and SSC negotiation"
            } else {
                app.bluetoothFlowStatus = "Connection request rejected · try scanning again"
            }
        } catch (t: Throwable) {
            app.bluetoothFlowStatus = "Connection failed: ${t.message ?: t.javaClass.simpleName}"
            app.logBus.log("Player UI connect exception: ${t.stackTraceToString().take(1400)}")
        }
        refreshUi()
    }

    private fun scanLibrary(uri: Uri) {
        scanGeneration++
        val generation = scanGeneration
        Library.cancelled = false
        ui.value = ui.value.copy(scanning = true, scanMessage = "Preparing folder scan…")
        Thread({
            val found = try {
                Library.scan(this, uri,
                    onProgress = { count -> runOnUiThread {
                        if (generation == scanGeneration)
                            ui.value = ui.value.copy(scanMessage = "Found $count tracks")
                    } },
                    onInfo = { message -> app.logBus.log("Library: $message") },
                    onFolder = { folder, count -> runOnUiThread {
                        if (generation == scanGeneration)
                            ui.value = ui.value.copy(scanMessage = "Scanning $folder · $count tracks")
                    } },
                    onArtworkProgress = { completed, total -> runOnUiThread {
                        if (generation == scanGeneration)
                            ui.value = ui.value.copy(
                                scanMessage = "Fetching album art · $completed/$total tracks")
                    } })
            } catch (t: Throwable) {
                app.logBus.log("Library scan failed: ${t.javaClass.simpleName}: ${t.message}")
                null
            }
            runOnUiThread {
                if (generation != scanGeneration) return@runOnUiThread
                if (found != null) {
                    libraryTracks.clear()
                    libraryTracks.addAll(found)
                    playbackQueue.clear()
                    currentTrack = null
                    paused = false
                    pausedPositionMs = 0L
                    currentFolder = ""
                    restorePlaybackSession(found)
                }
                ui.value = ui.value.copy(scanning = false,
                    scanMessage = if (found == null) "Scan failed — check folder access"
                        else if (Library.cancelled) "Scan cancelled · ${found.size} tracks"
                        else "${found.size} tracks indexed · album art checked")
                refreshUi()
                loadVisibleTrackArtwork()
            }
        }, "nssc-library-scan").start()
    }

    private fun importM3u(uri: Uri) {
        val availableTracks = libraryTracks.toList()
        Thread({
            try {
                val text = contentResolver.openInputStream(uri)?.bufferedReader(Charsets.UTF_8)?.use {
                    it.readText()
                } ?: throw java.io.IOException("Could not open playlist")
                if (text.length > 2_000_000) throw java.io.IOException("Playlist is too large (2 MB limit)")
                val items = availableTracks.map { M3uPlaylist.Item.from(it) }
                val tracksByUri = availableTracks.associateBy { it.uri.toString() }
                val resolved = M3uPlaylist.resolve(M3uPlaylist.parse(text), items)
                    .mapNotNull { tracksByUri[it.uri] }
                runOnUiThread {
                    if (resolved.isEmpty()) {
                        Toast.makeText(this, "No playlist entries matched the selected music folder",
                            Toast.LENGTH_LONG).show()
                    } else {
                        val first = playbackQueue.start(resolved, 0, ShuffleScope.OFF)
                        if (first != null) playTrack(first)
                        Toast.makeText(this, "Imported playlist · ${resolved.size} tracks",
                            Toast.LENGTH_SHORT).show()
                    }
                    refreshUi()
                }
            } catch (t: Throwable) {
                app.logBus.log("M3U import failed: ${t.javaClass.simpleName}: ${t.message}")
                runOnUiThread {
                    Toast.makeText(this, "Playlist import failed: ${t.message}",
                        Toast.LENGTH_LONG).show()
                }
            }
        }, "nssc-m3u-import").start()
    }

    private fun exportM3u(uri: Uri) {
        try {
            val snapshot = playbackQueue.snapshot()
            val start = playbackQueue.currentIndex().coerceAtLeast(0)
            val tracks = snapshot.drop(start)
            if (tracks.isEmpty()) {
                Toast.makeText(this, "There are no queued tracks to export", Toast.LENGTH_SHORT).show()
                return
            }
            val text = M3uPlaylist.encode(tracks.map { M3uPlaylist.Item.from(it) })
            contentResolver.openOutputStream(uri)?.bufferedWriter(Charsets.UTF_8)?.use {
                it.write(text)
            } ?: throw java.io.IOException("Could not create playlist file")
            Toast.makeText(this, "Exported ${tracks.size} tracks", Toast.LENGTH_SHORT).show()
        } catch (t: Throwable) {
            app.logBus.log("M3U export failed: ${t.javaClass.simpleName}: ${t.message}")
            Toast.makeText(this, "Playlist export failed: ${t.message}", Toast.LENGTH_LONG).show()
        }
    }

    private fun enqueueTrack(track: Track) {
        playbackQueue.enqueue(track)
        persistPlaybackSession()
        refreshUi()
        Toast.makeText(this, "Added to queue · " + track.title, Toast.LENGTH_SHORT).show()
    }

    private fun removeQueuedTrack(index: Int) {
        if (playbackQueue.removeManualUpcoming(index) != null) {
            persistPlaybackSession()
            refreshUi()
        }
    }

    private fun moveQueuedTrack(fromIndex: Int, toIndex: Int) {
        if (playbackQueue.moveManualUpcoming(fromIndex, toIndex)) {
            persistPlaybackSession()
            refreshUi()
        }
    }

    private fun playSelectedTrack(track: Track) {
        val folderTracks = if (track.folderPath.isBlank()) {
            libraryTracks.filter { it.folderPath.isBlank() }
        } else {
            libraryTracks.filter { it.folderPath == track.folderPath ||
                it.folderPath.startsWith("${track.folderPath}/") }
        }
        val index = folderTracks.indexOfFirst { it.uri == track.uri }
        if (index < 0) return
        playbackQueue.start(folderTracks, index, ShuffleScope.OFF)
        playTrack(track)
    }

    private fun playFolder(path: String, shuffle: Boolean) {
        val first = playbackQueue.startFolder(libraryTracks, path, shuffle, Random.Default)
        if (first == null) {
            Toast.makeText(this, "This folder has no playable tracks", Toast.LENGTH_SHORT).show()
            return
        }
        playTrack(first)
    }

    private fun shuffleAll() {
        if (libraryTracks.isEmpty()) return
        val first = playbackQueue.start(libraryTracks, 0,
            ShuffleScope.LIBRARY, Random.Default) ?: return
        playTrack(first)
    }

    private fun playTrack(track: Track, positionMs: Long = 0L) {
        try {
            val format = player.inspect(track.uri)
            val mode = a2dp.mode
            player.close()
            val errorListener = decoderErrorListenerFor(track)
            activeDecoderErrorListener = errorListener
            player.onError = errorListener
            player.replayGainDb = if (replayGainEnabled) track.replayGainDb ?: 0f else 0f
            player.open(track.uri, mode.sampleRate, positionMs, format)
            player.looping = false
            a2dp.pcmSource = player
            if (app.btstackActive) app.btstack.configureAudio(mode, a2dp.bitrate) { SystemAudioCaptureService.activeSource ?: a2dp.pcmSource }
            currentTrack = track
            paused = false
            pausedPositionMs = positionMs
            persistPlaybackSession(positionMs)
            val size = try {
                contentResolver.query(track.uri, arrayOf(OpenableColumns.SIZE), null, null, null)?.use {
                    if (it.moveToFirst()) it.getLong(it.getColumnIndexOrThrow(OpenableColumns.SIZE)) else -1L
                } ?: -1L
            } catch (_: Exception) { -1L }
            val averageKbps = if (size > 0 && track.durationMs > 0)
                (size * 8L / track.durationMs).toInt() else 0
            sourceSpecs = buildString {
                append(track.name.substringAfterLast('.', "AUDIO").uppercase())
                append(" · ${format.bitsPerSample}-bit · ${"%.1f".format(format.sampleRate / 1000.0)} kHz")
                if (averageKbps > 0) append(" · $averageKbps kbps")
                if (replayGainEnabled) track.replayGainDb?.let {
                    append(" · ReplayGain " + "%.1f dB".format(it))
                }
            }
            PlaybackService.publishTrack(this, track.title, track.artist, track.album,
                track.durationMs, track.uri.toString(), positionMs)
            loadArtwork(track)
            refreshUi()
            app.logBus.log("Playing ${track.name}: source ${format.sampleRate}Hz/${format.bitsPerSample}-bit -> SSC ${mode.name}")
        } catch (t: Throwable) {
            player.close()
            app.logBus.log("Playback failed for ${track.name}: ${t.javaClass.simpleName}: ${t.message}")
            Toast.makeText(this, "Skipping ${track.name}: ${t.message ?: "unsupported audio"}",
                Toast.LENGTH_LONG).show()
            val next = playbackQueue.next()
            if (next != null) handler.post { playTrack(next) }
            else {
                paused = false
                PlaybackService.publishState(this, false, 0L)
                refreshUi()
            }
        }
    }

    private fun loadArtwork(track: Track) {
        // A previous metadata read can mark artwork as attempted without
        // producing a usable player-sized bitmap. Retry whenever the actual
        // large artwork is still absent, including paused track selections.
        if (track.largeArt != null) return
        val key = "player:" + track.uri
        if (!pendingArtwork.add(key)) return
        artworkExecutor.execute {
            val art = Library.loadArtwork(applicationContext, track.uri, Library.PLAYER_ART_PX)
            track.largeArt = art
            track.largeArtLoaded = true
            pendingArtwork.remove(key)
            runOnUiThread {
                if (currentTrack?.uri == track.uri) refreshUi()
            }
        }
    }

    private fun loadVisibleTrackArtwork() {
        val childPaths = FolderBrowser.childFolders(libraryTracks.map { it.folderPath }, currentFolder)
            .map { it.path }
        // One representative cover per visible folder, decoded concurrently.
        // If the first track has no embedded artwork, try subsequent tracks.
        val candidates = libraryTracks.filter { track ->
            !track.thumbnailArtLoaded && (track.folderPath == currentFolder ||
                childPaths.any { track.folderPath == it || track.folderPath.startsWith(it + "/") })
        }.groupBy { track ->
            childPaths.firstOrNull { track.folderPath == it || track.folderPath.startsWith(it + "/") }
                ?: currentFolder
        }.values.toList()

        for (folderTracks in candidates) {
            val key = "thumb:" + (folderTracks.firstOrNull()?.folderPath ?: currentFolder)
            if (!pendingArtwork.add(key)) continue
            artworkExecutor.execute {
                var chosen: Track? = null
                for (candidate in folderTracks) {
                    if (candidate.thumbnailArtLoaded) continue
                    val art = Library.loadArtwork(applicationContext, candidate.uri, Library.ART_PX)
                    candidate.thumbnailArtLoaded = true
                    if (art != null) {
                        candidate.thumbnailArt = art
                        chosen = candidate
                        break
                    }
                }
                pendingArtwork.remove(key)
                if (chosen != null) runOnUiThread { refreshUi() }
            }
        }
    }

    private fun togglePlayback() {
        if (player.isPlaying) {
            pausedPositionMs = player.positionMs
            player.close()
            paused = true
            persistPlaybackSession(pausedPositionMs)
            PlaybackService.publishState(this, false, pausedPositionMs)
            refreshUi()
        } else {
            val track = currentTrack
            if (track != null && paused) {
                playTrack(track, pausedPositionMs)
            } else if (track != null) {
                playTrack(track)
            } else if (playbackQueue.startQueuedIfIdle() != null) {
                playbackQueue.current()?.let(::playTrack)
            } else if (libraryTracks.isNotEmpty()) {
                playSelectedTrack(libraryTracks.first())
            } else {
                Toast.makeText(this, "Choose a music folder first", Toast.LENGTH_SHORT).show()
            }
        }
    }

    /**
     * Change the selected track without starting its decoder. Used when the
     * player is paused so earbud next/previous commands never resume playback.
     */
    private fun selectTrackPaused(track: Track) {
        val format = player.inspect(track.uri)
        currentTrack = track
        paused = true
        pausedPositionMs = 0L
        player.replayGainDb = if (replayGainEnabled) track.replayGainDb ?: 0f else 0f
        sourceSpecs = buildString {
            append(track.name.substringAfterLast('.', "AUDIO").uppercase())
            append(" · ${format.bitsPerSample}-bit · ${"%.1f".format(format.sampleRate / 1000.0)} kHz")
            if (replayGainEnabled) track.replayGainDb?.let {
                append(" · ReplayGain " + "%.1f dB".format(it))
            }
        }
        persistPlaybackSession(0L)
        PlaybackService.publishTrack(this, track.title, track.artist, track.album,
            track.durationMs, track.uri.toString(), 0L)
        PlaybackService.publishState(this, false, 0L)
        loadArtwork(track)
        refreshUi()
    }

    private fun nextTrack() {
        val wasPlaying = player.isPlaying
        val next = playbackQueue.next()
        if (next != null) {
            if (wasPlaying) playTrack(next) else selectTrackPaused(next)
        } else if (currentTrack != null && wasPlaying) {
            player.close()
            paused = false
            persistPlaybackSession(currentTrack?.durationMs ?: 0L)
            PlaybackService.publishState(this, false, currentTrack?.durationMs ?: 0L)
            refreshUi()
        }
    }

    private fun previousTrack() {
        val wasPlaying = player.isPlaying
        val currentPosition = if (wasPlaying) player.positionMs else pausedPositionMs
        if (currentPosition > 3_000L && currentTrack != null) {
            if (wasPlaying) seekTo(0L) else selectTrackPaused(currentTrack!!)
            return
        }
        val previous = playbackQueue.previous()
        if (previous != null) {
            if (wasPlaying) playTrack(previous) else selectTrackPaused(previous)
        } else {
            currentTrack?.let { track ->
                if (wasPlaying) playTrack(track, 0L) else selectTrackPaused(track)
            }
        }
    }

    private fun seekTo(position: Long) {
        val track = currentTrack ?: return
        val target = position.coerceIn(0L, track.durationMs.coerceAtLeast(0L))
        if (player.isPlaying) playTrack(track, target)
        else {
            pausedPositionMs = target
            persistPlaybackSession(target)
            PlaybackService.publishState(this, false, target)
            refreshUi()
        }
    }

    private fun restorePlaybackSession(scannedTracks: List<Track>) {
        val serialized = prefs.getString("playbackQueueUris", null) ?: return
        val savedUris = try { JSONArray(serialized) } catch (_: Exception) { return }
        val tracksByUri = scannedTracks.associateBy { it.uri.toString() }
        val restored = buildList {
            for (index in 0 until savedUris.length()) {
                val uri = savedUris.optString(index).takeIf { it.isNotBlank() } ?: continue
                tracksByUri[uri]?.let(::add)
            }
        }
        val savedCursor = prefs.getInt("playbackQueueCursor", -1)
        val savedCurrentUri = prefs.getString("playbackCurrentUri", null)
        val restoredCursor = when {
            savedCursor < 0 -> -1
            savedCurrentUri.isNullOrBlank() -> -1
            else -> restored.indexOfFirst { it.uri.toString() == savedCurrentUri }
        }
        val scope = try {
            ShuffleScope.valueOf(prefs.getString("playbackQueueShuffle", "OFF") ?: "OFF")
        } catch (_: Exception) { ShuffleScope.OFF }
        val manualCount = prefs.getInt("playbackQueueManualCount", 0).coerceAtLeast(0)
        val savedBoundary = prefs.getInt("playbackQueueManualBoundary", -1)
        val restoredBoundary = if (savedBoundary >= 0) {
            (0 until minOf(savedBoundary, savedUris.length())).count { index ->
                tracksByUri.containsKey(savedUris.optString(index))
            }
        } else -1

        playbackQueue.restore(restored, restoredCursor, scope, manualCount, restoredBoundary)
        currentTrack = playbackQueue.current()
        pausedPositionMs = if (currentTrack != null) {
            prefs.getLong("playbackPositionMs", 0L)
                .coerceIn(0L, currentTrack!!.durationMs.coerceAtLeast(0L))
        } else 0L
        paused = currentTrack != null
        currentFolder = currentTrack?.folderPath ?: ""
        if (restored.isNotEmpty()) {
            app.logBus.log("Restored playback queue: ${restored.size} tracks, " +
                "${playbackQueue.upcomingSnapshot().size} upcoming")
        }
    }

    private fun persistPlaybackSession(positionOverrideMs: Long? = null) {
        val queue = playbackQueue.snapshot()
        val serialized = JSONArray()
        queue.forEach { serialized.put(it.uri.toString()) }
        val position = positionOverrideMs
            ?: if (player.isPlaying) player.positionMs else pausedPositionMs
        prefs.edit()
            .putString("playbackQueueUris", serialized.toString())
            .putInt("playbackQueueCursor", playbackQueue.currentIndex())
            .putString("playbackQueueShuffle", playbackQueue.shuffleScope.name)
            .putInt("playbackQueueManualCount", playbackQueue.manualUpcomingCount())
            .putInt("playbackQueueManualBoundary", playbackQueue.manualBoundaryIndex())
            .putString("playbackCurrentUri", currentTrack?.uri?.toString())
            .putLong("playbackPositionMs", if (currentTrack != null) position.coerceAtLeast(0L) else 0L)
            .apply()
    }

    private fun applySystemVolume(value: Int) {
        volumePercent = value.coerceIn(0, 100)
        player.volumePercent = volumePercent
        prefs.edit().putInt("volumePercent", volumePercent).apply()
        refreshUi()
    }

    private fun setReplayGainEnabled(enabled: Boolean) {
        replayGainEnabled = enabled
        prefs.edit().putBoolean("replayGainEnabled", enabled).apply()
        player.replayGainDb = if (enabled) currentTrack?.replayGainDb ?: 0f else 0f
        sourceSpecs = sourceSpecs.substringBefore(" · ReplayGain")
        if (enabled) currentTrack?.replayGainDb?.let {
            sourceSpecs += " · ReplayGain " + "%.1f dB".format(it)
        }
        app.logBus.log("ReplayGain " + if (enabled) "enabled" else "disabled")
        refreshUi()
    }

    private fun setVolume(value: Int) {
        // Earbud AVRCP volume keys adjust PCM gain; no AVRCP absolute-volume negotiation.
        volumePercent = value.coerceIn(0, 100)
        player.volumePercent = volumePercent
        prefs.edit().putInt("volumePercent", volumePercent).apply()
        PlaybackService.updateVolumeFromUi(volumePercent)
        refreshUi()
    }
}
