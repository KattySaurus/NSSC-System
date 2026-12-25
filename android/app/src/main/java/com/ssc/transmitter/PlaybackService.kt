package com.ssc.transmitter

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.graphics.BitmapFactory
import android.media.MediaMetadata
import android.media.MediaMetadataRetriever
import android.media.AudioManager
import android.media.VolumeProvider
import android.media.session.MediaSession
import android.media.session.PlaybackState
import android.net.Uri
import android.os.Build
import android.os.IBinder
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock

/**
 * Keeps NSSC's existing USB-HCI/SSC engine alive while the screen is off and
 * publishes a standard Android media session. The service deliberately does
 * not replace or wrap the PCM/SSC transport.
 */
class PlaybackService : Service() {

    companion object {
        const val ACTION_UPDATE_TRACK = "com.ssc.transmitter.UPDATE_TRACK"
        const val ACTION_UPDATE_STATE = "com.ssc.transmitter.UPDATE_STATE"
        const val ACTION_VOLUME_SYNC = "com.ssc.transmitter.VOLUME_SYNC"
        const val ACTION_SET_SLEEP_TIMER = "com.ssc.transmitter.SET_SLEEP_TIMER"
        const val ACTION_COMMAND = "com.ssc.transmitter.MEDIA_COMMAND"
        const val EXTRA_TITLE = "title"
        const val EXTRA_ARTIST = "artist"
        const val EXTRA_ALBUM = "album"
        const val EXTRA_DURATION = "duration"
        const val EXTRA_URI = "uri"
        const val EXTRA_POSITION = "position"
        const val EXTRA_PLAYING = "playing"
        const val EXTRA_VOLUME = "volume"
        const val EXTRA_DELAY_MS = "delay_ms"
        const val EXTRA_COMMAND = "command"
        private const val CHANNEL_ID = "nssc_playback"
        private const val NOTIFICATION_ID = 4102

        @Volatile private var runningService: PlaybackService? = null

        fun publishTrack(context: Context, title: String, artist: String, album: String,
                         durationMs: Long, uri: String, positionMs: Long = 0L) {
            val intent = Intent(context, PlaybackService::class.java).apply {
                action = ACTION_UPDATE_TRACK
                putExtra(EXTRA_TITLE, title)
                putExtra(EXTRA_ARTIST, artist)
                putExtra(EXTRA_ALBUM, album)
                putExtra(EXTRA_DURATION, durationMs)
                putExtra(EXTRA_URI, uri)
                putExtra(EXTRA_POSITION, positionMs)
                putExtra(EXTRA_PLAYING, true)
            }
            androidx.core.content.ContextCompat.startForegroundService(context, intent)
        }

        fun publishState(context: Context, playing: Boolean, positionMs: Long) {
            context.startService(Intent(context, PlaybackService::class.java).apply {
                action = ACTION_UPDATE_STATE
                putExtra(EXTRA_PLAYING, playing)
                putExtra(EXTRA_POSITION, positionMs)
            })
        }

        fun updateVolumeFromUi(percent: Int) {
            runningService?.syncVolume(percent)
        }

        fun setSleepTimer(context: Context, minutes: Int) {
            context.startService(Intent(context, PlaybackService::class.java).apply {
                action = ACTION_SET_SLEEP_TIMER
                putExtra(EXTRA_DELAY_MS, minutes.coerceAtLeast(0) * 60_000L)
            })
        }
    }

    private lateinit var session: MediaSession
    private lateinit var notificationManager: NotificationManager
    private var volumeProvider: VolumeProvider? = null
    @Volatile private var systemVolumeStep = 15
    private var maxSystemVolumeStep = 15
    private var wakeLock: PowerManager.WakeLock? = null
    private var title = "NSSC"
    private var artist = "USB SSC Player"
    private var album = ""
    private var durationMs = 0L
    private var positionMs = 0L
    private var playing = false
    private var trackUri: String? = null
    private var metadataGeneration = 0
    private val timerHandler = Handler(Looper.getMainLooper())
    private val sleepTimerTask = Runnable {
        (application as SscApp).logBus.log("Sleep timer expired; pausing playback")
        dispatchCommand("sleepTimer")
        // If the UI task is absent, stop the app-scoped decoder here as a
        // fallback and persist its exact position for the next launch.
        timerHandler.postDelayed({
            val app = application as SscApp
            if (app.player.isPlaying) {
                val savedPosition = app.player.positionMs
                app.player.close()
                getSharedPreferences("ssc_transmitter", MODE_PRIVATE).edit()
                    .putLong("playbackPositionMs", savedPosition).apply()
                positionMs = savedPosition
            }
            playing = false
            releasePlaybackWakeLock()
            updatePlaybackState()
        }, 500L)
    }

    override fun onCreate() {
        super.onCreate()
        runningService = this
        notificationManager = getSystemService(NotificationManager::class.java)
        createNotificationChannel()

        val app = application as SscApp
        val initialVolume = getSharedPreferences("ssc_transmitter", MODE_PRIVATE)
            .getInt("volumePercent", 100).coerceIn(0, 100)
        // Match the remote-volume scale to Android's actual music-stream notch count.
        // NSSC's PCM stream bypasses Android's local mixer, so the MediaSession remote
        // volume provider bridges system keys/UI to NSSC's digital gain.
        maxSystemVolumeStep = getSystemService(AudioManager::class.java)
            .getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(1)
        systemVolumeStep = VolumeScale.percentToStep(initialVolume, maxSystemVolumeStep)
        volumeProvider = object : VolumeProvider(
            VOLUME_CONTROL_ABSOLUTE, maxSystemVolumeStep, systemVolumeStep
        ) {
            override fun onSetVolumeTo(volume: Int) {
                applySystemVolumeStep(volume)
            }
            override fun onAdjustVolume(direction: Int) {
                val next = when (direction) {
                    AudioManager.ADJUST_RAISE -> systemVolumeStep + 1
                    AudioManager.ADJUST_LOWER -> systemVolumeStep - 1
                    else -> systemVolumeStep
                }
                applySystemVolumeStep(next)
            }
        }

        session = MediaSession(this, "NSSC")
        session.setFlags(MediaSession.FLAG_HANDLES_MEDIA_BUTTONS or
            MediaSession.FLAG_HANDLES_TRANSPORT_CONTROLS)
        session.setCallback(object : MediaSession.Callback() {
            override fun onPlay() = dispatchCommand("play")
            override fun onPause() = dispatchCommand("pause")
            override fun onStop() = dispatchCommand("pause")
            override fun onSkipToNext() = dispatchCommand("next")
            override fun onSkipToPrevious() = dispatchCommand("previous")
            override fun onSeekTo(pos: Long) {
                val intent = Intent(ACTION_COMMAND)
                intent.action = ACTION_COMMAND
                intent.putExtra(EXTRA_COMMAND, "seek")
                intent.putExtra(EXTRA_POSITION, pos)
                sendBroadcast(intent.setPackage(packageName))
            }
        })
        session.setPlaybackToRemote(volumeProvider!!)
        session.isActive = true

        val power = getSystemService(PowerManager::class.java)
        wakeLock = power.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK,
            "$packageName:NSSCPlayback").apply { setReferenceCounted(false) }
        app.logBus.log("Playback foreground service created; Android MediaSession active")
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_UPDATE_TRACK -> {
                title = intent.getStringExtra(EXTRA_TITLE) ?: "Unknown track"
                artist = intent.getStringExtra(EXTRA_ARTIST) ?: ""
                album = intent.getStringExtra(EXTRA_ALBUM) ?: ""
                durationMs = intent.getLongExtra(EXTRA_DURATION, 0L)
                trackUri = intent.getStringExtra(EXTRA_URI)
                positionMs = intent.getLongExtra(EXTRA_POSITION, 0L)
                playing = true
                ensureForeground()
                acquirePlaybackWakeLock()
                updateMetadata()
                updatePlaybackState()
            }
            ACTION_UPDATE_STATE -> {
                playing = intent.getBooleanExtra(EXTRA_PLAYING, false)
                positionMs = intent.getLongExtra(EXTRA_POSITION, positionMs)
                if (playing) {
                    ensureForeground()
                    acquirePlaybackWakeLock()
                } else {
                    releasePlaybackWakeLock()
                    // Keep the media notification/session available while paused.
                    ensureForeground()
                }
                updatePlaybackState()
            }
            ACTION_VOLUME_SYNC -> syncVolume(intent.getIntExtra(EXTRA_VOLUME, 30))
            ACTION_SET_SLEEP_TIMER -> {
                timerHandler.removeCallbacks(sleepTimerTask)
                val delayMs = intent.getLongExtra(EXTRA_DELAY_MS, 0L)
                if (delayMs > 0L) {
                    timerHandler.postDelayed(sleepTimerTask, delayMs)
                    (application as SscApp).logBus.log("Sleep timer set for " +
                        (delayMs / 60_000L) + " minutes")
                } else {
                    (application as SscApp).logBus.log("Sleep timer cancelled")
                }
            }
            ACTION_COMMAND -> dispatchCommand(intent.getStringExtra(EXTRA_COMMAND) ?: "")
        }
        return START_NOT_STICKY
    }

    private fun updateMetadata() {
        val generation = ++metadataGeneration
        val builder = MediaMetadata.Builder()
            .putString(MediaMetadata.METADATA_KEY_TITLE, title)
            .putString(MediaMetadata.METADATA_KEY_DISPLAY_TITLE, title)
            .putString(MediaMetadata.METADATA_KEY_DISPLAY_SUBTITLE, artist)
            .putString(MediaMetadata.METADATA_KEY_ARTIST, artist)
            .putString(MediaMetadata.METADATA_KEY_ALBUM, album)
            .putLong(MediaMetadata.METADATA_KEY_DURATION, durationMs)
        session.setMetadata(builder.build())
        updateNotification()

        val uriString = trackUri ?: return
        Thread({
            var bitmap: android.graphics.Bitmap? = null
            try {
                val retriever = MediaMetadataRetriever()
                retriever.setDataSource(this, Uri.parse(uriString))
                val bytes = retriever.embeddedPicture
                if (bytes != null) {
                    val opts = BitmapFactory.Options().apply { inSampleSize = 2 }
                    bitmap = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
                }
                retriever.release()
            } catch (_: Exception) {}
            if (bitmap != null && generation == metadataGeneration) {
                val withArt = MediaMetadata.Builder()
                    .putString(MediaMetadata.METADATA_KEY_TITLE, title)
                    .putString(MediaMetadata.METADATA_KEY_DISPLAY_TITLE, title)
                    .putString(MediaMetadata.METADATA_KEY_DISPLAY_SUBTITLE, artist)
                    .putString(MediaMetadata.METADATA_KEY_ARTIST, artist)
                    .putString(MediaMetadata.METADATA_KEY_ALBUM, album)
                    .putLong(MediaMetadata.METADATA_KEY_DURATION, durationMs)
                     .putBitmap(MediaMetadata.METADATA_KEY_ART, bitmap)
                    .putBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART, bitmap)
                    .build()
                session.setMetadata(withArt)
                updateNotification()
            }
        }, "nssc-media-art").start()
    }

    private fun updatePlaybackState() {
        val actions = PlaybackState.ACTION_PLAY or PlaybackState.ACTION_PAUSE or
            PlaybackState.ACTION_PLAY_PAUSE or PlaybackState.ACTION_SKIP_TO_NEXT or
            PlaybackState.ACTION_SKIP_TO_PREVIOUS or PlaybackState.ACTION_SEEK_TO
        val state = if (playing) PlaybackState.STATE_PLAYING else PlaybackState.STATE_PAUSED
        session.setPlaybackState(PlaybackState.Builder()
            .setActions(actions)
            .setState(state, positionMs, if (playing) 1f else 0f, SystemClock.elapsedRealtime())
            .build())
        updateNotification()
    }

    private fun ensureForeground() {
        val notification = buildNotification()
        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(NOTIFICATION_ID, notification,
                android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK)
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun updateNotification() {
        if (::notificationManager.isInitialized) {
            notificationManager.notify(NOTIFICATION_ID, buildNotification())
        }
    }

    private fun buildNotification(): Notification {
        val openIntent = PendingIntent.getActivity(this, 10,
            Intent(this, PlayerActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val builder = Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.mipmap.ic_launcher)
            .setContentTitle(title)
            .setContentText(if (artist.isBlank()) "NSSC · SSC playback" else artist)
            .setSubText(if (album.isBlank()) "NSSC · USB SSC" else album)
            .setContentIntent(openIntent)
            .setVisibility(Notification.VISIBILITY_PUBLIC)
            .setCategory(Notification.CATEGORY_TRANSPORT)
            .setOnlyAlertOnce(true)
            .setOngoing(true)
            .setShowWhen(false)
            .addAction(action(android.R.drawable.ic_media_previous, "Previous", "previous", 11))
            .addAction(action(if (playing) android.R.drawable.ic_media_pause else android.R.drawable.ic_media_play,
                if (playing) "Pause" else "Play", if (playing) "pause" else "play", 12))
            .addAction(action(android.R.drawable.ic_media_next, "Next", "next", 13))
        builder.setStyle(Notification.MediaStyle()
            .setMediaSession(session.sessionToken)
            .setShowActionsInCompactView(0, 1, 2))
        return builder.build()
    }

    private fun action(icon: Int, label: String, command: String, requestCode: Int): Notification.Action {
        val intent = Intent(this, PlaybackService::class.java).apply {
            this.action = ACTION_COMMAND
            putExtra(EXTRA_COMMAND, command)
        }
        val pending = PendingIntent.getService(this, requestCode, intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        return Notification.Action.Builder(icon, label, pending).build()
    }

    private fun dispatchCommand(command: String) {
        if (command.isBlank()) return
        sendBroadcast(Intent(ACTION_COMMAND).setPackage(packageName)
            .putExtra(EXTRA_COMMAND, command))
    }

    private fun applySystemVolumeStep(step: Int) {
        // Android sends the target notch for slider changes and one directional
        // adjustment for each hardware-key repeat. Apply that notch once; do not
        // route it back through the UI sync path (which used to quantise twice).
        val safeStep = step.coerceIn(0, maxSystemVolumeStep)
        systemVolumeStep = safeStep
        volumeProvider?.setCurrentVolume(safeStep)
        val percent = VolumeScale.stepToPercent(safeStep, maxSystemVolumeStep)
        val app = application as SscApp
        app.player.volumePercent = percent
        getSharedPreferences("ssc_transmitter", MODE_PRIVATE).edit()
            .putInt("volumePercent", percent).apply()
        sendBroadcast(Intent(ACTION_COMMAND).setPackage(packageName)
            .putExtra(EXTRA_COMMAND, "volume")
            .putExtra(EXTRA_VOLUME, percent))
    }

    private fun syncVolume(percent: Int) {
        val safe = percent.coerceIn(0, 100)
        val nextStep = VolumeScale.percentToStep(safe, maxSystemVolumeStep)
        if (nextStep != systemVolumeStep) {
            systemVolumeStep = nextStep
            volumeProvider?.setCurrentVolume(nextStep)
        }
    }

    private fun acquirePlaybackWakeLock() {
        try {
            val lock = wakeLock ?: return
            if (!lock.isHeld) {
                lock.acquire()
                (application as SscApp).logBus.log("Playback partial wake lock acquired; screenInteractive=" +
                    getSystemService(PowerManager::class.java).isInteractive)
            }
        } catch (e: Exception) {
            (application as SscApp).logBus.log("Playback wake lock failed: ${e.message}")
        }
    }

    private fun releasePlaybackWakeLock() {
        try {
            wakeLock?.let {
                if (it.isHeld) {
                    it.release()
                    (application as SscApp).logBus.log("Playback partial wake lock released")
                }
            }
        } catch (_: Exception) {}
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= 26) {
            notificationManager.createNotificationChannel(NotificationChannel(
                CHANNEL_ID, "NSSC playback", NotificationManager.IMPORTANCE_LOW).apply {
                description = "Now playing and playback controls"
                setShowBadge(false)
            })
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onTaskRemoved(rootIntent: Intent?) {
        // Do not stop: playback is intentionally independent of the UI task.
        (application as SscApp).logBus.log(
            "Player task removed; keeping playback service alive (playing=$playing, wakeLockHeld=${wakeLock?.isHeld == true})")
        super.onTaskRemoved(rootIntent)
    }

    override fun onDestroy() {
        timerHandler.removeCallbacks(sleepTimerTask)
        releasePlaybackWakeLock()
        if (::session.isInitialized) {
            session.isActive = false
            session.release()
        }
        if (runningService === this) runningService = null
        (application as SscApp).logBus.log("Playback service destroyed")
        super.onDestroy()
    }
}
