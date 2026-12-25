package com.ssc.transmitter

import android.content.Context
import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import android.os.Build
import java.io.IOException
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Local file player: decodes an audio file with MediaCodec, resamples
 * (SoXR VHQ band-limited conversion) to the encoder's rate and hands interleaved stereo
 * 864-sample frames to the A2DP stream thread. It requests MediaCodec PCM_FLOAT
 * output so SSC UHQ can retain more than 16-bit source precision; decoders that
 * cannot provide float fall back to PCM_S16.
 *
 * V1 limitations (documented):
 *  - mono is duplicated, >2 channels take the first two
 */
class FilePlayer(private val context: Context) : A2dpSource.PcmSource, FlacPcmSink {

    companion object {
        const val FRAME_INT16S = SscEncoder.FRAME_INPUT_INT16S // 1728
        // Keep enough decoded audio to absorb transient storage/decoder scheduling
        // stalls without changing the SSC encoder clock or negotiated stream format.
        const val RING_SECONDS = 8
        // Prime with enough PCM to absorb background scheduling and storage stalls.
        // Reads now block until data or a terminal state; a 200 ms deadline caused false underruns.
        private const val STARTUP_BUFFER_MS = 750L
        // After a genuine UHQ ring underrun, rebuild a useful safety margin before
        // restarting the media clock instead of resuming on a single 9 ms frame.
        private const val RECOVERY_BUFFER_MS = 250L
        private const val WAIT_LOG_INTERVAL_MS = 5_000L
        private const val MAX_PCM_STALL_MS = 15_000L
    }

    @Volatile var targetRate = 48000
    /** Digital playback gain applied to decoded PCM before SSC encoding (0..100%). */
    @Volatile var volumePercent = 100
    /** Per-track ReplayGain correction in dB; zero disables gain adjustment. */
    @Volatile var replayGainDb = 0f
    /** Standalone PEQ stage, applied after PCM leaves the decode ring. */
    @Volatile var peqProcessor: PeqProcessor? = null
    /** Optional low-cost stereo DSP stage; null is bit-transparent bypass. */
    @Volatile var dspProcessor: AudioDspProcessor? = null
    /** Optional binaural HRTF virtual-speaker stage; null is exact bypass. */
    @Volatile var hrtfProcessor: HrtfProcessor? = null
    @Volatile var looping = true
    /** Routed into persistent playback diagnostics by SscApp. */
    @Volatile var onDiagnostic: ((String) -> Unit)? = null
    private fun diagnostic(message: String) { onDiagnostic?.invoke(message) }
    @Volatile var fileName: String = ""
        private set

    /** Ring-buffer fill percentage for the status screen. */
    val bufferFillPct: Int
        get() = synchronized(ringLock) {
            val capacity = if (directInt32) intRing.size else ring.size
            if (capacity == 0) 0 else ringCount * 100 / capacity
        }
    /** Invoked once from the decode thread on natural end-of-file (no loop). */
    @Volatile var onFinished: (() -> Unit)? = null
    /** Called for terminal decoder failures; unlike EOF, this must not advance silently. */
    @Volatile var onError: ((String) -> Unit)? = null
    val isPlaying: Boolean get() = running
    /** True while decoded samples remain queued, including after decoder EOF. */
    val hasPendingPcm: Boolean
        get() = synchronized(ringLock) { ringCount > 0 }

    private var extractor: MediaExtractor? = null
    private var codec: MediaCodec? = null
    @Volatile private var flacInputStream: InputStream? = null
    private var decodeThread: Thread? = null
    @Volatile private var running = false
    @Volatile private var eof = false
    @Volatile private var naturalEof = false
    private var finishNotified = false
    @Volatile private var decoderStallNotified = false

    // Normalized float stereo ring preserves decoder precision for 24-bit SSC modes.
    // Back-pressure the decoder when full; never discard old samples.
    private var ring = FloatArray(0)
    private var intRing = IntArray(0)
    @Volatile private var directInt32 = false
    @Volatile private var flac24Bit = false
    private val intConversionScratch = FloatArray(FRAME_INT16S)
    private var ringWrite = 0
    private var ringRead = 0
    private var ringCount = 0
    private var ringPrimed = false
    private var ringEverPrimed = false
    private val ringLock = Object()
    @Volatile var pcmSamplesWritten: Long = 0
        private set
    @Volatile var pcmSamplesRead: Long = 0
        private set
    @Volatile private var lastPcmWriteNs: Long = 0L

    @Volatile private var positionBaseMs: Long = 0L
    val positionMs: Long
        get() = positionBaseMs + pcmSamplesRead * 1000L / (targetRate.toLong() * 2L).coerceAtLeast(1L)

    // Resampler state. PcmResampler carries the interpolation sample and
    // fractional source position across MediaCodec output-buffer boundaries.
    private var srcRate = 0
    private var srcChannels = 2
    private val resampler = PcmResampler()

    data class SourceFormat(val sampleRate: Int, val bitsPerSample: Int, val channels: Int)

    /** Read the encoded track's declared format before choosing the SSC endpoint mode. */
    fun inspect(uri: Uri): SourceFormat {
        val ex = MediaExtractor()
        try {
            ex.setDataSource(context, uri, null)
            for (i in 0 until ex.trackCount) {
                val fmt = ex.getTrackFormat(i)
                val mime = fmt.getString(MediaFormat.KEY_MIME)
                if (mime != null && mime.startsWith("audio/")) {
                    val rate = if (fmt.containsKey(MediaFormat.KEY_SAMPLE_RATE))
                        fmt.getInteger(MediaFormat.KEY_SAMPLE_RATE) else 44100
                    val channels = if (fmt.containsKey(MediaFormat.KEY_CHANNEL_COUNT))
                        fmt.getInteger(MediaFormat.KEY_CHANNEL_COUNT) else 2
                    val bitKeys = listOf("bits-per-sample", "bit-depth", "pcm-bits-per-sample")
                    val formatBits = bitKeys.firstNotNullOfOrNull { key ->
                        try { if (fmt.containsKey(key)) fmt.getInteger(key) else null }
                        catch (_: Exception) { null }
                    }?.takeIf { it in 8..64 }
                    // MediaExtractor's public audio format contract exposes rate
                    // and channels, but not a universal source bit-depth field.
                    // Parse lossless PCM container headers where that information
                    // is authoritative instead of incorrectly treating every FLAC
                    // or WAV file as 16-bit.
                    // FLAC STREAMINFO is authoritative even when MediaExtractor reports an
                    // unusual MIME alias or omits its bit-depth metadata.
                    val flacHeaderBits = readFlacBitDepth(uri)
                    val bits = flacHeaderBits ?: formatBits ?: readContainerBitDepth(uri, mime) ?: 16
                    return SourceFormat(rate, bits, channels)
                }
            }
            throw IOException("no audio track in $uri")
        } finally {
            ex.release()
        }
    }

    private fun readContainerBitDepth(uri: Uri, mime: String): Int? {
        return try {
            context.contentResolver.openInputStream(uri)?.use { input ->
                when {
                    (mime.equals("audio/flac", ignoreCase = true) || mime.equals("audio/x-flac", ignoreCase = true)) -> readFlacBitDepth(input)
                    mime.equals("audio/raw", ignoreCase = true) ||
                        mime.equals("audio/wav", ignoreCase = true) ||
                        mime.equals("audio/x-wav", ignoreCase = true) -> readWavBitDepth(input)
                    else -> null
                }
            }
        } catch (_: Exception) { null }
    }

    private fun readFlacBitDepth(uri: Uri): Int? = try {
        context.contentResolver.openInputStream(uri)?.use { readFlacBitDepth(it) }
    } catch (_: Exception) { null }

    private fun readFully(input: InputStream, buffer: ByteArray): Boolean {
        var offset = 0
        while (offset < buffer.size) {
            val count = input.read(buffer, offset, buffer.size - offset)
            if (count < 0) return false
            if (count == 0) continue
            offset += count
        }
        return true
    }

    private fun readFlacBitDepth(input: InputStream): Int? {
        var signature = ByteArray(4)
        if (!readFully(input, signature)) return null
        // Some files prepend an ID3v2 tag before the native FLAC marker.
        if (String(signature, Charsets.US_ASCII) == "ID3") {
            val sizeBytes = ByteArray(6)
            if (!readFully(input, sizeBytes)) return null
            val tagSize = ((sizeBytes[2].toInt() and 0x7F) shl 21) or
                ((sizeBytes[3].toInt() and 0x7F) shl 14) or
                ((sizeBytes[4].toInt() and 0x7F) shl 7) or
                (sizeBytes[5].toInt() and 0x7F)
            var remaining = tagSize.toLong()
            while (remaining > 0) {
                val skipped = input.skip(remaining)
                if (skipped <= 0) { if (input.read() < 0) return null else remaining-- }
                else remaining -= skipped
            }
            signature = ByteArray(4)
            if (!readFully(input, signature)) return null
        }
        if (String(signature, Charsets.US_ASCII) != "fLaC") return null
        repeat(64) {
            val header = ByteArray(4)
            if (!readFully(input, header)) return null
            val type = header[0].toInt() and 0x7F
            val length = ((header[1].toInt() and 0xFF) shl 16) or
                ((header[2].toInt() and 0xFF) shl 8) or
                (header[3].toInt() and 0xFF)
            if (type == 0 && length >= 18) {
                val info = ByteArray(18)
                if (!readFully(input, info)) return null
                var packed = 0L
                for (i in 10 until 18) packed = (packed shl 8) or (info[i].toLong() and 0xFF)
                val bits = (((packed ushr 36) and 0x1F) + 1).toInt()
                return bits.takeIf { it in 8..32 }
            }
            var remaining = length.toLong()
            while (remaining > 0) {
                val skipped = input.skip(remaining)
                if (skipped <= 0) { if (input.read() < 0) return null else remaining-- }
                else remaining -= skipped
            }
            if ((header[0].toInt() and 0x80) != 0) return null
        }
        return null
    }

    private fun readWavBitDepth(input: InputStream): Int? {
        val riff = ByteArray(12)
        if (input.read(riff) != riff.size ||
            String(riff, 0, 4, Charsets.US_ASCII) != "RIFF" ||
            String(riff, 8, 4, Charsets.US_ASCII) != "WAVE") return null
        repeat(128) {
            val chunk = ByteArray(8)
            if (input.read(chunk) != chunk.size) return null
            val id = String(chunk, 0, 4, Charsets.US_ASCII)
            val size = (chunk[4].toInt() and 0xFF) or
                ((chunk[5].toInt() and 0xFF) shl 8) or
                ((chunk[6].toInt() and 0xFF) shl 16) or
                ((chunk[7].toInt() and 0xFF) shl 24)
            if (size < 0) return null
            if (id == "fmt " && size >= 16) {
                val fmt = ByteArray(16)
                if (input.read(fmt) != fmt.size) return null
                val bits = (fmt[14].toInt() and 0xFF) or ((fmt[15].toInt() and 0xFF) shl 8)
                return bits.takeIf { it in 8..32 }
            }
            var remaining = size.toLong() + (size and 1)
            while (remaining > 0) {
                val skipped = input.skip(remaining)
                if (skipped <= 0) { if (input.read() < 0) return null else remaining-- }
                else remaining -= skipped
            }
        }
        return null
    }

    @Synchronized fun open(uri: Uri, targetRateHz: Int, startPositionMs: Long = 0L, inspectedFormat: SourceFormat? = null) {
        close()
        targetRate = targetRateHz
        peqProcessor?.setSampleRate(targetRateHz)
        peqProcessor?.reset()
        dspProcessor?.reset()
        fileName = queryName(uri)
        eof = false
        naturalEof = false
        finishNotified = false
        decoderStallNotified = false

        val ex = MediaExtractor()
        ex.setDataSource(context, uri, null)
        var track = -1
        var mime: String? = null
        var sampleRate = 0
        var channels = 2
        for (i in 0 until ex.trackCount) {
            val fmt = ex.getTrackFormat(i)
            val m = fmt.getString(MediaFormat.KEY_MIME)
            if (m != null && m.startsWith("audio/")) {
                track = i
                mime = m
                sampleRate = if (fmt.containsKey(MediaFormat.KEY_SAMPLE_RATE)) fmt.getInteger(MediaFormat.KEY_SAMPLE_RATE) else 44100
                channels = if (fmt.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) fmt.getInteger(MediaFormat.KEY_CHANNEL_COUNT) else 2
                break
            }
        }
        if (track < 0 || mime == null) {
            ex.release()
            throw IOException("no audio track in $uri")
        }
        ex.selectTrack(track)
        positionBaseMs = startPositionMs.coerceAtLeast(0L)

        // Do not trust MIME alone: Android providers can expose FLAC under
        // vendor-specific audio MIME types. STREAMINFO magic detection also
        // prevents a 24-bit FLAC from falling through to MediaCodec (which may
        // truncate it to PCM16 or emit broken float output on some devices).
        val containerFlacBits = readFlacBitDepth(uri)
        val isFlac = mime.equals("audio/flac", ignoreCase = true) ||
            mime.equals("audio/x-flac", ignoreCase = true) || containerFlacBits != null
        if (isFlac) {
            // FLAC is decoded by the bundled libFLAC path, not the device's
            // MediaCodec implementation. This keeps integer source precision
            // and decoder behaviour consistent across Android vendors.
            srcRate = sampleRate
            srcChannels = channels
            resampler.reset()
            val flacBits = containerFlacBits ?: inspectedFormat?.bitsPerSample ?: readContainerBitDepth(uri, mime) ?: 16
            flac24Bit = flacBits == 24 && channels in 1..2
            directInt32 = flac24Bit && sampleRate == targetRateHz
            val ringSamples = targetRate * 2 * RING_SECONDS
            // Allocate only the active representation. A dual 8-second float +
            // int ring wastes ~6 MB on 96 kHz playback without improving resilience.
            ring = if (directInt32) FloatArray(0) else FloatArray(ringSamples)
            intRing = if (directInt32) IntArray(ringSamples) else IntArray(0)
            ringWrite = 0; ringRead = 0; ringCount = 0
            ringPrimed = false
            ringEverPrimed = false
            pcmSamplesWritten = 0
            pcmSamplesRead = 0
            lastPcmWriteNs = System.nanoTime()
            extractor = null
            ex.release()
            running = true
            val initialSkip = (positionBaseMs * sampleRate / 1000L).coerceAtLeast(0L)
            diagnostic("Using bundled libFLAC decoder: $fileName, mime=$mime, STREAMINFO=${flacBits}-bit, source=$sampleRate Hz/$channels channels, seek=${positionBaseMs}ms, path=${if (directInt32) "direct signed-24" else if (flac24Bit) "SoXR -> signed-24 staging" else "libFLAC integer -> float/resampler"}, SSC input=${if (targetRateHz == 96000) "24-bit UHQ" else "24-to-16-bit HiFi"}")
            decodeThread = Thread({
                try { android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_URGENT_AUDIO) }
                catch (_: Exception) {}
                decodeFlacLoop(uri, initialSkip)
            }, "flac-decode").apply {
                isDaemon = true
                start()
            }
            return
        }

        if (positionBaseMs > 0L) {
            ex.seekTo(positionBaseMs * 1000L, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
            android.util.Log.i("FilePlayer", "seek requested=${positionBaseMs}ms landed=${ex.sampleTime / 1000L}ms")
        }
        // Choose decoder output from this track's inspected source precision.
        // <=16-bit sources use native PCM16; higher-resolution sources request
        // float to preserve precision, falling back safely when unsupported.
        val sourceBits = inspectedFormat?.bitsPerSample ?: 16
        var decoder: MediaCodec? = null
        var requestedPcmEncoding = AudioFormat.ENCODING_PCM_16BIT
        if (sourceBits > 16 && Build.VERSION.SDK_INT >= 24) {
            try {
                val floatFormat = ex.getTrackFormat(track)
                floatFormat.setInteger(MediaFormat.KEY_PCM_ENCODING, AudioFormat.ENCODING_PCM_FLOAT)
                decoder = MediaCodec.createDecoderByType(mime)
                decoder.configure(floatFormat, null, null, 0)
                requestedPcmEncoding = AudioFormat.ENCODING_PCM_FLOAT
            } catch (e: Exception) {
                try { decoder?.release() } catch (_: Exception) {}
                decoder = null
                diagnostic("Float PCM unavailable for $fileName; falling back to PCM16: ${e.message}")
            }
        }
        if (decoder == null) {
            decoder = MediaCodec.createDecoderByType(mime)
            decoder.configure(ex.getTrackFormat(track), null, null, 0)
        }
        val cd = decoder ?: throw IOException("MediaCodec decoder could not be created")
        cd.start()
        diagnostic("Decoder configured: $fileName, source=$sourceBits-bit, requested PCM=${if (requestedPcmEncoding == AudioFormat.ENCODING_PCM_FLOAT) "float" else "16-bit"}")

        srcRate = sampleRate
        srcChannels = channels
        resampler.reset()
        val ringSamples = targetRate * 2 * RING_SECONDS
        ring = FloatArray(ringSamples)
        intRing = IntArray(0)
        ringWrite = 0; ringRead = 0; ringCount = 0
        ringPrimed = false
        ringEverPrimed = false
        pcmSamplesWritten = 0
        pcmSamplesRead = 0
        lastPcmWriteNs = System.nanoTime()

        extractor = ex
        codec = cd
        running = true
        decodeThread = Thread({
            try { android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_AUDIO) }
            catch (_: Exception) {}
            decodeLoop(ex, cd)
        }, "file-decode").apply { isDaemon = true; start() }
    }

    @Synchronized fun close() {
        // Stop and join the previous decoder before replacing its codec,
        // extractor or shared PCM ring. Without this, a rapid track change can
        // let the old decode thread write into the next track's ring buffer.
        running = false
        try { flacInputStream?.close() } catch (_: Exception) {}
        flacInputStream = null
        // A manual stop/track switch must never trigger the old track's
        // deferred natural-EOF callback after the new track has started.
        naturalEof = false
        finishNotified = true
        synchronized(ringLock) { ringLock.notifyAll() }
        val oldThread = decodeThread
        oldThread?.interrupt()
        if (oldThread != null && oldThread !== Thread.currentThread()) {
            try { oldThread.join(750) } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
            }
        }
        // MediaCodec dequeue calls are bounded, so the thread should normally
        // exit within the join window. Stop the codec as a last resort.
        if (oldThread?.isAlive == true) {
            try { codec?.stop() } catch (_: Exception) {}
            try { oldThread.join(250) } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
            }
        }
        decodeThread = null
        try { codec?.stop() } catch (_: Exception) {}
        try { codec?.release() } catch (_: Exception) {}
        codec = null
        try { extractor?.release() } catch (_: Exception) {}
        extractor = null
        fileName = ""
        resampler.close()
        directInt32 = false
        flac24Bit = false
        synchronized(ringLock) { ringCount = 0 }
    }

    private fun decodeFlacLoop(uri: Uri, initialSkipFrames: Long) {
        var skipFrames = initialSkipFrames
        try {
            do {
                if (!running) break
                val input = context.contentResolver.openInputStream(uri)
                    ?: throw IOException("Unable to open FLAC stream: $uri")
                flacInputStream = input
                val decoderResult = try {
                    FlacNative.decode(input, this, skipFrames)
                } finally {
                    if (flacInputStream === input) flacInputStream = null
                    try { input.close() } catch (_: Exception) {}
                }
                if (decoderResult < 0) throw IOException("libFLAC decoder failed (code=$decoderResult)")
                if (decoderResult > 0) diagnostic("libFLAC reported $decoderResult recoverable frame/stream errors in $fileName")
                if (!running) break
                appendResampled(resampler.flush())
                if (looping) {
                    resampler.reset()
                    skipFrames = 0L
                } else {
                    naturalEof = true
                    eof = true
                    running = false
                    synchronized(ringLock) { ringLock.notifyAll() }
                    break
                }
            } while (running)
        } catch (e: Exception) {
            if (running) {
                val message = "FLAC decode failed: ${e.message ?: e.javaClass.simpleName}"
                diagnostic(message)
                android.util.Log.e("FilePlayer", "FLAC decode error", e)
                try { onError?.invoke(message) } catch (_: Exception) {}
            }
        } finally {
            eof = true
            running = false
            try { flacInputStream?.close() } catch (_: Exception) {}
            flacInputStream = null
            synchronized(ringLock) { ringLock.notifyAll() }
        }
    }

    /** Called synchronously by libFLAC once for each decoded frame. */
    override fun onFlacPcm(sampleRate: Int, channels: Int, bitsPerSample: Int, samples: IntArray, frames: Int) {
        if (!running || frames <= 0 || channels <= 0 || sampleRate <= 0 ||
            bitsPerSample !in 4..32 || samples.size != frames * channels) return
        if (srcRate != sampleRate || srcChannels != channels) {
            srcRate = sampleRate
            srcChannels = channels
            resampler.reset()
        }
        if (directInt32 && bitsPerSample == 24 && sampleRate == targetRate && channels in 1..2) {
            // libFLAC returns signed, right-justified 24-bit values in int32.
            // Keep those exact integer samples all the way into ssc_encode_s32().
            val stereo = IntArray(frames * 2)
            for (frame in 0 until frames) {
                val base = frame * channels
                val left = samples[base]
                val right = if (channels == 1) left else samples[base + 1]
                stereo[frame * 2] = left
                stereo[frame * 2 + 1] = right
            }
            appendDirectInt32(stereo)
        } else {
            val scale = Math.scalb(1.0, bitsPerSample - 1)
            val pcm = FloatArray(samples.size) { i -> (samples[i].toDouble() / scale).toFloat() }
            appendResampled(resampler.process(pcm, channels, sampleRate, targetRate))
        }
    }

    private fun decodeLoop(ex: MediaExtractor, cd: MediaCodec) {
        val bufInfo = MediaCodec.BufferInfo()
        var inputDone = false
        var pcmEncoding = AudioFormat.ENCODING_PCM_16BIT
        var firstPcmBufferLogged = false
        try {
            while (running) {
                if (!inputDone) {
                    val inIdx = cd.dequeueInputBuffer(50_000)
                    if (inIdx >= 0) {
                        val buf: ByteBuffer = cd.getInputBuffer(inIdx)!!
                        buf.clear()
                        val sampleSize = ex.readSampleData(buf, 0)
                        if (sampleSize < 0) {
                            cd.queueInputBuffer(inIdx, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            inputDone = true
                        } else {
                            cd.queueInputBuffer(inIdx, 0, sampleSize, ex.sampleTime, 0)
                            ex.advance()
                        }
                    }
                }
                val outIdx = cd.dequeueOutputBuffer(bufInfo, 50_000)
                if (outIdx >= 0) {
                    if (bufInfo.size > 0) {
                        val buf = cd.getOutputBuffer(outIdx)!!
                        buf.position(bufInfo.offset)
                        buf.limit(bufInfo.offset + bufInfo.size)
                        buf.order(ByteOrder.LITTLE_ENDIAN)
                        if (!firstPcmBufferLogged) {
                            diagnostic("First decoder PCM buffer: encoding=$pcmEncoding bytes=${bufInfo.size} offset=${bufInfo.offset} rate=$srcRate channels=$srcChannels")
                            firstPcmBufferLogged = true
                        }
                        consumePcm(buf, bufInfo.size, pcmEncoding)
                    }
                    cd.releaseOutputBuffer(outIdx, false)
                    if (bufInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) {
                        if (looping) {
                            appendResampled(resampler.flush())
                            resampler.reset()
                            ex.seekTo(0, MediaExtractor.SEEK_TO_CLOSEST_SYNC)
                            inputDone = false
                        } else {
                            appendResampled(resampler.flush())
                            // Do not advance the playlist yet. The consumer must
                            // drain every buffered sample before onFinished fires.
                            naturalEof = true
                            eof = true
                            running = false
                            synchronized(ringLock) { ringLock.notifyAll() }
                        }
                    }
                } else if (outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    val outputFormat = cd.outputFormat
                    pcmEncoding = if (outputFormat.containsKey(MediaFormat.KEY_PCM_ENCODING)) {
                        outputFormat.getInteger(MediaFormat.KEY_PCM_ENCODING)
                    } else {
                        AudioFormat.ENCODING_PCM_16BIT
                    }
                    // The decoder output format is authoritative; extractor
                    // metadata alone is not enough to guarantee PCM clock match.
                    val outputRate = if (outputFormat.containsKey(MediaFormat.KEY_SAMPLE_RATE))
                        outputFormat.getInteger(MediaFormat.KEY_SAMPLE_RATE) else srcRate
                    val outputChannels = if (outputFormat.containsKey(MediaFormat.KEY_CHANNEL_COUNT))
                        outputFormat.getInteger(MediaFormat.KEY_CHANNEL_COUNT) else srcChannels
                    if (outputRate != srcRate || outputChannels != srcChannels) {
                        android.util.Log.w("FilePlayer", "decoder format changed: ${srcRate}Hz/${srcChannels}ch -> ${outputRate}Hz/${outputChannels}ch; resetting SRC")
                        srcRate = outputRate
                        srcChannels = outputChannels
                        resampler.reset()
                    }
                    val encodingName = when (pcmEncoding) {
                        AudioFormat.ENCODING_PCM_FLOAT -> "float"
                        AudioFormat.ENCODING_PCM_16BIT -> "PCM16"
                        AudioFormat.ENCODING_PCM_8BIT -> "PCM8"
                        AudioFormat.ENCODING_PCM_24BIT_PACKED -> "PCM24-packed"
                        AudioFormat.ENCODING_PCM_32BIT -> "PCM32"
                        else -> "encoding-$pcmEncoding"
                    }
                    diagnostic("Decoder output format: $encodingName ($pcmEncoding), rate=$srcRate Hz, channels=$srcChannels")
                }
            }
        } catch (e: Exception) {
            if (running) {
                val message = "Audio decoder failed: ${e.message ?: e.javaClass.simpleName}"
                diagnostic(message)
                android.util.Log.e("FilePlayer", "decode error", e)
                try { onError?.invoke(message) } catch (_: Exception) {}
            }
        } finally {
            eof = true
            running = false
            synchronized(ringLock) { ringLock.notifyAll() }
        }
    }

    /** Convert every PCM representation exposed by Android decoders to normalized float. */
    private fun consumePcm(buf: ByteBuffer, size: Int, encoding: Int) {
        val pcm: FloatArray = when (encoding) {
            AudioFormat.ENCODING_PCM_FLOAT -> {
                val samples = size / 4
                if (samples <= 0) return
                FloatArray(samples).also { buf.asFloatBuffer().get(it) }
            }
            AudioFormat.ENCODING_PCM_24BIT_PACKED -> {
                val samples = size / 3
                if (samples <= 0) return
                FloatArray(samples).also { out ->
                    for (i in 0 until samples) {
                        val p = buf.position() + i * 3
                        var value = (buf.get(p).toInt() and 0xFF) or
                            ((buf.get(p + 1).toInt() and 0xFF) shl 8) or
                            ((buf.get(p + 2).toInt() and 0xFF) shl 16)
                        if ((value and 0x800000) != 0) value = value or -0x1000000
                        out[i] = value / 8388608.0f
                    }
                }
            }
            AudioFormat.ENCODING_PCM_32BIT -> {
                val samples = size / 4
                if (samples <= 0) return
                FloatArray(samples).also { out ->
                    val ints = buf.asIntBuffer()
                    for (i in 0 until samples) out[i] = ints.get() / 2147483648.0f
                }
            }
            AudioFormat.ENCODING_PCM_8BIT -> {
                if (size <= 0) return
                FloatArray(size) { i -> ((buf.get(buf.position() + i).toInt() and 0xFF) - 128) / 128.0f }
            }
            else -> {
                val samples = size / 2
                if (samples <= 0) return
                val shorts = ShortArray(samples).also { buf.asShortBuffer().get(it) }
                FloatArray(samples) { shorts[it].toFloat() / 32768.0f }
            }
        }
        var invalidSamples = 0
        for (i in pcm.indices) {
            if (!pcm[i].isFinite()) {
                pcm[i] = 0f
                invalidSamples++
            }
        }
        if (invalidSamples > 0) {
            diagnostic("Decoder produced $invalidSamples non-finite PCM samples; replaced with silence (encoding=$encoding, bytes=$size)")
        }
        if (pcm.isEmpty() || srcChannels <= 0 || pcm.size % srcChannels != 0) {
            android.util.Log.e("FilePlayer", "discarding malformed PCM buffer: bytes=$size encoding=$encoding channels=$srcChannels")
            return
        }
        appendResampled(resampler.process(pcm, srcChannels, srcRate, targetRate))
    }

    /** Append signed 24-bit samples without float conversion or resampling. */
    private fun appendDirectInt32(stereo: IntArray) {
        if (stereo.isEmpty()) return
        var offset = 0
        synchronized(ringLock) {
            while (offset < stereo.size) {
                while (running && ringCount == intRing.size) {
                    try { ringLock.wait() } catch (_: InterruptedException) {
                        Thread.currentThread().interrupt(); return
                    }
                }
                if (!running || intRing.isEmpty()) return
                val count = minOf(stereo.size - offset, intRing.size - ringCount)
                val first = minOf(count, intRing.size - ringWrite)
                System.arraycopy(stereo, offset, intRing, ringWrite, first)
                val second = count - first
                if (second > 0) System.arraycopy(stereo, offset + first, intRing, 0, second)
                ringWrite = (ringWrite + count) % intRing.size
                ringCount += count
                offset += count
                pcmSamplesWritten += count.toLong()
                lastPcmWriteNs = System.nanoTime()
                ringLock.notifyAll()
            }
        }
    }

    /** Append decoded PCM with bounded producer/consumer back-pressure. */
    private fun appendResampled(stereo: FloatArray) {
        if (stereo.isEmpty()) return
        var offset = 0
        synchronized(ringLock) {
            while (offset < stereo.size) {
                while (running && ringCount == ring.size) {
                    try { ringLock.wait() } catch (_: InterruptedException) {
                        Thread.currentThread().interrupt()
                        return
                    }
                }
                if (!running || ring.isEmpty()) return
                val count = minOf(stereo.size - offset, ring.size - ringCount)
                val first = minOf(count, ring.size - ringWrite)
                System.arraycopy(stereo, offset, ring, ringWrite, first)
                val second = count - first
                if (second > 0) System.arraycopy(stereo, offset + first, ring, 0, second)
                ringWrite = (ringWrite + count) % ring.size
                ringCount += count
                offset += count
                pcmSamplesWritten += count.toLong()
                lastPcmWriteNs = System.nanoTime()
                ringLock.notifyAll()
            }
        }
    }

    /** Shared blocking read of one 864-stereo-sample frame. */
    private fun readFrameSamples(dst: FloatArray): Boolean {
        var delivered = false
        var notifyFinished = false
        var decoderStallMessage: String? = null
        synchronized(ringLock) {
            // Prime before starting. After that, wait for PCM instead of turning
            // normal Android scheduling jitter into repeated RTP-clock resets.
            val primeSamples = minOf(ring.size,
                (targetRate.toLong() * 2L * STARTUP_BUFFER_MS / 1_000L).toInt())
            var fullFrameReady = false
            var waitingSinceNs = 0L
            var lastWaitLogNs = 0L
            while (true) {
                val terminal = !running || eof
                if (terminal && ringCount == 0) {
                    if (naturalEof && !finishNotified) {
                        finishNotified = true
                        notifyFinished = true
                    }
                    break
                }
                if (terminal && ringCount < dst.size) {
                    // Preserve the final sub-frame tail instead of silently dropping it.
                    val available = ringCount
                    for (i in 0 until available) {
                        dst[i] = ring[ringRead]
                        ringRead = (ringRead + 1) % ring.size
                    }
                    for (i in available until dst.size) dst[i] = 0f
                    ringCount = 0
                    pcmSamplesRead += available.toLong()
                    ringLock.notifyAll()
                    delivered = available > 0
                    break
                }
                val required = if (ringPrimed || terminal) dst.size else primeSamples
                if (ringCount >= required) {
                    if (!ringPrimed) {
                        ringPrimed = true
                        diagnostic("PCM ring primed: " + (ringCount * 100 / ring.size) + "% buffered")
                    }
                    fullFrameReady = true
                    break
                }
                if (waitingSinceNs == 0L) waitingSinceNs = System.nanoTime()
                val now = System.nanoTime()
                val waitedMs = (now - waitingSinceNs) / 1_000_000L
                if (waitedMs >= WAIT_LOG_INTERVAL_MS &&
                    now - lastWaitLogNs >= WAIT_LOG_INTERVAL_MS * 1_000_000L) {
                    lastWaitLogNs = now
                    val worker = decodeThread
                    val writeAgeMs = if (lastPcmWriteNs == 0L) -1L
                        else (now - lastPcmWriteNs) / 1_000_000L
                    diagnostic("Waiting for decoder PCM: fill=" + (ringCount * 100 / ring.size) +
                        "% eof=" + eof + " running=" + running +
                        " worker=" + (worker?.name ?: "none") +
                        " workerAlive=" + (worker?.isAlive ?: false) +
                        " workerState=" + (worker?.state ?: "none") +
                        " lastPCMWriteAge=" + writeAgeMs + "ms" +
                        " written=" + pcmSamplesWritten + " read=" + pcmSamplesRead)
                }
                if (waitedMs >= MAX_PCM_STALL_MS && !decoderStallNotified) {
                    decoderStallNotified = true
                    decoderStallMessage = "Decoder produced no PCM for " + MAX_PCM_STALL_MS + " ms"
                    diagnostic(decoderStallMessage!!)
                    running = false
                    eof = true
                    ringLock.notifyAll()
                }
                try {
                    // Timed only for diagnostics; this is not a starvation deadline.
                    ringLock.wait(250L)
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    break
                }
            }
            if (fullFrameReady) {
                for (i in dst.indices) {
                    dst[i] = ring[ringRead]
                    ringRead = (ringRead + 1) % ring.size
                }
                ringCount -= dst.size
                pcmSamplesRead += dst.size.toLong()
                ringLock.notifyAll()
                delivered = true
            }
        }
        if (decoderStallMessage != null) {
            try { onError?.invoke(decoderStallMessage!!) } catch (_: Exception) {}
        }
        if (notifyFinished) {
            try { onFinished?.invoke() } catch (_: Exception) {}
        }
        if (delivered) {
            // ReplayGain is track-level preamp: apply it before the PEQ cascade
            // and master volume, matching the conventional processing order.
            applyReplayGain(dst)
            processSpatialDsp(dst)
            val processor = peqProcessor
            if (processor != null) processor.process(dst, volumePercent, targetRate)
            else applyPcmVolume(dst, volumePercent)
        }
        return delivered
    }

    private fun processSpatialDsp(samples: FloatArray) {
        val attenuationDb = (dspProcessor?.requiredPregainDb ?: 0f) +
            (hrtfProcessor?.requiredPregainDb ?: 0f) + replayGainDb.coerceAtLeast(0f)
        if (attenuationDb > 0f) {
            val gain = Math.pow(10.0, -attenuationDb.toDouble() / 20.0).toFloat()
            for (i in samples.indices) samples[i] *= gain
        }
        dspProcessor?.process(samples, targetRate)
        hrtfProcessor?.process(samples, targetRate)
    }

    private fun applyReplayGain(samples: FloatArray) {
        val db = replayGainDb
        if (!db.isFinite() || kotlin.math.abs(db) < 0.001f) return
        val gain = Math.pow(10.0, db.toDouble() / 20.0).toFloat()
        for (i in samples.indices) samples[i] *= gain
    }

    private fun applyPcmVolume(samples: FloatArray, percent: Int) {
        val gain = percent.coerceIn(0, 100) / 100.0f
        if (gain == 1.0f) return
        for (i in samples.indices) samples[i] *= gain
    }

    /** 24-bit FLAC can be staged as signed 24-bit PCM, with or without sample-rate conversion. */
    override val supportsSigned24Pcm: Boolean get() = flac24Bit

    override fun readFrameInt32(dst: IntArray): Boolean {
        if (!flac24Bit || dst.size != FRAME_INT16S) return false
        if (!directInt32) {
            // SoXR works in normalized float. Convert its output back to the
            // Linux project's signed, right-justified 24-bit encoder input.
            if (!readFrameSamples(intConversionScratch)) return false
            for (i in dst.indices) {
                dst[i] = Math.round(intConversionScratch[i].toDouble() * 8388608.0)
                    .coerceIn(-8388608L, 8388607L).toInt()
            }
            return true
        }
        var delivered = false
        var notifyFinished = false
        var decoderStallMessage: String? = null
        synchronized(ringLock) {
            val initialOrRecoveryMs = if (ringEverPrimed) RECOVERY_BUFFER_MS else STARTUP_BUFFER_MS
            val primeSamples = minOf(intRing.size,
                (targetRate.toLong() * 2L * initialOrRecoveryMs / 1_000L).toInt())
            var fullFrameReady = false
            var waitingSinceNs = 0L
            var lastWaitLogNs = 0L
            while (true) {
                val terminal = !running || eof
                if (terminal && ringCount == 0) {
                    if (naturalEof && !finishNotified) { finishNotified = true; notifyFinished = true }
                    break
                }
                if (terminal && ringCount < dst.size) {
                    val available = ringCount
                    for (i in 0 until available) {
                        dst[i] = intRing[ringRead]
                        ringRead = (ringRead + 1) % intRing.size
                    }
                    for (i in available until dst.size) dst[i] = 0
                    ringCount = 0; pcmSamplesRead += available.toLong(); ringLock.notifyAll()
                    delivered = available > 0; break
                }
                if (ringPrimed && ringCount < dst.size && !terminal) {
                    ringPrimed = false
                    diagnostic("Signed-24 PCM underrun; rebuffering to ${if (ringEverPrimed) RECOVERY_BUFFER_MS else STARTUP_BUFFER_MS} ms")
                }
                val required = if (ringPrimed || terminal) dst.size else primeSamples
                if (ringCount >= required) {
                    if (!ringPrimed) {
                        ringPrimed = true
                        ringEverPrimed = true
                        diagnostic("Signed-24 PCM ring primed: " +
                            (ringCount * 100 / intRing.size) + "% buffered")
                    }
                    fullFrameReady = true
                    break
                }
                if (waitingSinceNs == 0L) waitingSinceNs = System.nanoTime()
                val now = System.nanoTime()
                val waitedMs = (now - waitingSinceNs) / 1_000_000L
                if (waitedMs >= WAIT_LOG_INTERVAL_MS &&
                    now - lastWaitLogNs >= WAIT_LOG_INTERVAL_MS * 1_000_000L) {
                    lastWaitLogNs = now
                    diagnostic("Waiting for signed-24 decoder PCM: fill=" +
                        (ringCount * 100 / intRing.size) + "% eof=" + eof + " running=" + running)
                }
                if (waitedMs >= MAX_PCM_STALL_MS && !decoderStallNotified) {
                    decoderStallNotified = true
                    decoderStallMessage = "Signed-24 decoder produced no PCM for " +
                        MAX_PCM_STALL_MS + " ms"
                    diagnostic(decoderStallMessage!!)
                    running = false
                    eof = true
                    ringLock.notifyAll()
                }
                try { ringLock.wait(250L) }
                catch (_: InterruptedException) { Thread.currentThread().interrupt(); break }
            }
            if (fullFrameReady) {
                for (i in dst.indices) {
                    dst[i] = intRing[ringRead]
                    ringRead = (ringRead + 1) % intRing.size
                }
                ringCount -= dst.size; pcmSamplesRead += dst.size.toLong(); ringLock.notifyAll(); delivered = true
            }
        }
        if (decoderStallMessage != null) {
            try { onError?.invoke(decoderStallMessage!!) } catch (_: Exception) {}
        }
        if (notifyFinished) { try { onFinished?.invoke() } catch (_: Exception) {} }
        if (delivered) {
            val replayGain = replayGainDb
            if (replayGain.isFinite() && kotlin.math.abs(replayGain) >= 0.001f) {
                val gain = Math.pow(10.0, replayGain.toDouble() / 20.0)
                for (i in dst.indices) {
                    dst[i] = (dst[i] * gain).toLong().coerceIn(Int.MIN_VALUE.toLong(), Int.MAX_VALUE.toLong()).toInt()
                }
            }
            val dsp = dspProcessor
            val hrtf = hrtfProcessor
            if (dsp != null || hrtf != null) {
                for (i in dst.indices) intConversionScratch[i] = dst[i] / 8388608.0f
                processSpatialDsp(intConversionScratch)
                for (i in dst.indices) dst[i] = Math.round(intConversionScratch[i] * 8388608.0f).coerceIn(-8388608, 8388607)
            }
            val processor = peqProcessor
            if (processor != null) processor.processInt24(dst, volumePercent, targetRate)
            else {
                val gain = volumePercent.coerceIn(0, 100) / 100.0
                if (gain != 1.0) for (i in dst.indices) {
                    dst[i] = (dst[i] * gain).toLong().coerceIn(-8388608L, 8388607L).toInt()
                }
            }
        }
        return delivered
    }

    /** Narrow PCM16 path for plain SSC. */
    override fun readFrame(dst: ShortArray): Boolean {
        val wide = FloatArray(dst.size)
        if (!readFrameSamples(wide)) return false
        for (i in dst.indices) {
            dst[i] = (wide[i] * 32768.0f).toInt().coerceIn(-32768, 32767).toShort()
        }
        return true
    }

    /** Preserve float decode precision for SSC 24-bit HiFi/UHQ encoding. */
    override fun readFrameFloat(dst: FloatArray): Boolean = readFrameSamples(dst)

    private fun queryName(uri: Uri): String {
        return try {
            context.contentResolver.query(uri, null, null, null, null)?.use { c ->
                val idx = c.getColumnIndex(android.provider.OpenableColumns.DISPLAY_NAME)
                if (idx >= 0 && c.moveToFirst()) c.getString(idx) else uri.lastPathSegment ?: "audio"
            } ?: (uri.lastPathSegment ?: "audio")
        } catch (_: Exception) { uri.lastPathSegment ?: "audio" }
    }
}