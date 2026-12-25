package com.ssc.transmitter

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.pm.ServiceInfo
import android.content.Intent
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioPlaybackCaptureConfiguration
import android.media.AudioRecord
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.IBinder
import android.os.Process
import androidx.core.app.NotificationCompat
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Captures eligible Android playback as PCM and exposes it as the same PcmSource
 * consumed by NSSC's existing SSC encoder. No intermediate AAC/Opus encoding.
 */
class SystemAudioPcmSource : A2dpSource.PcmSource {
    private val chunks = ArrayBlockingQueue<ShortArray>(32)
    private var current = ShortArray(0)
    private var currentOffset = 0
    private val floatScratch = ShortArray(1728)

    fun offer(samples: ShortArray, count: Int) {
        if (count <= 0) return
        val copy = samples.copyOf(count)
        if (!chunks.offer(copy)) {
            chunks.poll()
            chunks.offer(copy)
        }
    }

    override fun readFrame(dst: ShortArray): Boolean {
        var offset = 0
        while (offset < dst.size) {
            if (currentOffset >= current.size) {
                current = chunks.poll(150, java.util.concurrent.TimeUnit.MILLISECONDS) ?: return false
                currentOffset = 0
            }
            val count = minOf(dst.size - offset, current.size - currentOffset)
            System.arraycopy(current, currentOffset, dst, offset, count)
            offset += count
            currentOffset += count
        }
        return true
    }

    override fun readFrameFloat(dst: FloatArray): Boolean {
        if (dst.size != floatScratch.size || !readFrame(floatScratch)) return false
        for (i in dst.indices) dst[i] = floatScratch[i].toFloat() / 32768f
        return true
    }

    fun clear() {
        chunks.clear()
        current = ShortArray(0)
        currentOffset = 0
    }
}

class SystemAudioCaptureService : Service() {
    companion object {
        const val ACTION_START = "com.ssc.transmitter.SYSTEM_CAPTURE_START"
        const val ACTION_STOP = "com.ssc.transmitter.SYSTEM_CAPTURE_STOP"
        const val EXTRA_RESULT_CODE = "projection_result_code"
        const val EXTRA_RESULT_DATA = "projection_result_data"
        private const val CHANNEL_ID = "nssc_system_audio"
        private const val NOTIFICATION_ID = 4102

        @Volatile var activeSource: SystemAudioPcmSource? = null
            private set

        fun start(context: Context, resultCode: Int, resultData: Intent) {
            val intent = Intent(context, SystemAudioCaptureService::class.java).apply {
                action = ACTION_START
                putExtra(EXTRA_RESULT_CODE, resultCode)
                putExtra(EXTRA_RESULT_DATA, resultData)
            }
            androidx.core.content.ContextCompat.startForegroundService(context, intent)
        }

        fun stop(context: Context) {
            context.startService(Intent(context, SystemAudioCaptureService::class.java).setAction(ACTION_STOP))
        }

        fun isCapturing(): Boolean = activeSource != null
    }

    private var projection: MediaProjection? = null
    private var recorder: AudioRecord? = null
    private var captureThread: Thread? = null
    private val running = AtomicBoolean(false)
    private var source: SystemAudioPcmSource? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopSelf()
            return START_NOT_STICKY
        }
        createNotificationChannel()
        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(NOTIFICATION_ID, buildNotification(), ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
        } else {
            startForeground(NOTIFICATION_ID, buildNotification())
        }
        if (projection == null) startCapture(intent)
        return START_NOT_STICKY
    }

    private fun startCapture(intent: Intent?) {
        if (Build.VERSION.SDK_INT < 29) {
            stopSelf()
            return
        }
        val resultCode = intent?.getIntExtra(EXTRA_RESULT_CODE, 0) ?: 0
        @Suppress("DEPRECATION")
        val resultData = intent?.getParcelableExtra<Intent>(EXTRA_RESULT_DATA)
        if (resultData == null || resultCode == 0) {
            stopSelf()
            return
        }
        try {
            val manager = getSystemService(MediaProjectionManager::class.java)
            val mediaProjection = manager.getMediaProjection(resultCode, resultData)
            projection = mediaProjection
            mediaProjection.registerCallback(object : MediaProjection.Callback() {
                override fun onStop() { stopSelf() }
            }, android.os.Handler(mainLooper))

            val app = application as SscApp
            val prefs = getSharedPreferences("ssc_transmitter", MODE_PRIVATE)
            val mode = when (prefs.getInt("sscModeConfig", A2dpSource.MODE_HIFI48.configByte)) {
                A2dpSource.MODE_44.configByte -> A2dpSource.MODE_44
                A2dpSource.MODE_48.configByte -> A2dpSource.MODE_48
                A2dpSource.MODE_UHQ96.configByte -> A2dpSource.MODE_UHQ96
                else -> A2dpSource.MODE_HIFI48
            }
            val savedBitrate = prefs.getInt("sscBitrate_${mode.configByte}", mode.defaultBitrate)
            val bitrate = mode.bitrates.firstOrNull { it == savedBitrate } ?: mode.defaultBitrate
            val config = AudioPlaybackCaptureConfiguration.Builder(mediaProjection)
                .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
                .addMatchingUsage(AudioAttributes.USAGE_GAME)
                .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)
                .build()
            // Android's playback mix is captured at a stable 48 kHz. SoXR then
            // converts it to the selected SSC mode rate before it reaches the encoder.
            val format = AudioFormat.Builder()
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .setSampleRate(48000)
                .setChannelMask(AudioFormat.CHANNEL_IN_STEREO)
                .build()
            val minBuffer = AudioRecord.getMinBufferSize(
                48000, AudioFormat.CHANNEL_IN_STEREO, AudioFormat.ENCODING_PCM_16BIT)
            val audioRecord = AudioRecord.Builder()
                .setAudioFormat(format)
                .setBufferSizeInBytes(maxOf(minBuffer * 2, 32768))
                .setAudioPlaybackCaptureConfig(config)
                .build()
            if (audioRecord.state != AudioRecord.STATE_INITIALIZED) {
                audioRecord.release()
                throw IllegalStateException("Android could not initialise playback capture")
            }
            recorder = audioRecord
            val pcmSource = SystemAudioPcmSource()
            source = pcmSource
            activeSource = pcmSource
            if (app.btstackActive) app.btstack.configureAudio(mode, bitrate) { activeSource }
            audioRecord.startRecording()
            running.set(true)
            captureThread = Thread({
                try {
                    Process.setThreadPriority(Process.THREAD_PRIORITY_AUDIO)
                    val buffer = ShortArray(4096)
                    val resampler = if (mode.sampleRate == 48000) null else PcmResampler()
                    try {
                        while (running.get()) {
                            val read = audioRecord.read(buffer, 0, buffer.size, AudioRecord.READ_BLOCKING)
                            if (read > 0) {
                                if (resampler == null) {
                                    pcmSource.offer(buffer, read)
                                } else {
                                    val input = FloatArray(read)
                                    for (i in 0 until read) input[i] = buffer[i].toFloat() / 32768f
                                    val converted = resampler.process(input, 2, 48000, mode.sampleRate)
                                    if (converted.isNotEmpty()) {
                                        val output = ShortArray(converted.size)
                                        for (i in converted.indices) {
                                            output[i] = (converted[i] * 32768f).toInt().coerceIn(-32768, 32767).toShort()
                                        }
                                        pcmSource.offer(output, output.size)
                                    }
                                }
                            } else if (read < 0) {
                                app.logBus.log("System audio capture read failed: $read")
                                break
                            }
                        }
                    } finally {
                        resampler?.close()
                    }
                } catch (t: Throwable) {
                    app.logBus.log("System audio capture stopped: ${t.javaClass.simpleName}: ${t.message}")
                } finally {
                    running.set(false)
                }
            }, "nssc-system-audio-capture").apply {
                isDaemon = true
                start()
            }
            app.logBus.log("System playback capture started: 48 kHz stereo PCM → ${mode.sampleRate} Hz SSC (SoXR resampling when needed)")
            app.logBus.status("Capturing Android playback")
        } catch (t: Throwable) {
            (application as SscApp).logBus.log("System playback capture failed: ${t.javaClass.simpleName}: ${t.message}")
            stopSelf()
        }
    }

    private fun buildNotification(): Notification =
        NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_media_play)
            .setContentTitle("NSSC System")
            .setContentText("Capturing Android playback for SSC transmission")
            .setOngoing(true)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .build()

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= 26) {
            val channel = NotificationChannel(CHANNEL_ID, "System audio capture",
                NotificationManager.IMPORTANCE_LOW)
            getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
        }
    }

    override fun onDestroy() {
        running.set(false)
        try { recorder?.stop() } catch (_: Exception) {}
        try { captureThread?.join(500) } catch (_: InterruptedException) {}
        try { recorder?.release() } catch (_: Exception) {}
        recorder = null
        source?.clear()
        source = null
        activeSource = null
        try { projection?.stop() } catch (_: Exception) {}
        projection = null
        (application as SscApp).logBus.log("System playback capture stopped")
        super.onDestroy()
    }
}
