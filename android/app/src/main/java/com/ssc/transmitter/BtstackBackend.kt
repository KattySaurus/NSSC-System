package com.ssc.transmitter

import android.content.Context
import android.os.Process
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * Experimental BTstack host backend. Never run this alongside A2dpSource:
 * both backends would attempt to own the same USB HCI controller.
 */
class BtstackBackend(private val context: Context, private val hci: UsbHciManager, private val onLog: (String) -> Unit, private val onDevice: (DiscoveredDevice) -> Unit = {}, private val onState: (String) -> Unit = {}) {
    data class DiscoveredDevice(val address: String, val name: String, val rssi: Int)
    @Volatile var running = false
        private set
    private var previousEvent: ((Hci.Event) -> Unit)? = null
    private var previousAcl: ((Int, ByteArray) -> Unit)? = null
    @Volatile private var selectedMode: A2dpSource.Mode = A2dpSource.MODE_UHQ96
    @Volatile private var selectedBitrate: Int = A2dpSource.MODE_UHQ96.defaultBitrate
    @Volatile private var pcmProvider: (() -> A2dpSource.PcmSource?)? = null
    @Volatile private var mediaMtu = 0
    private val audioRunning = AtomicBoolean(false)
    private val audioGeneration = AtomicLong(0)
    private val audioLifecycleLock = Any()
    @Volatile private var audioThread: Thread? = null
    @Volatile var onRemoteCommand: ((Int, Boolean) -> Unit)? = null
    @Volatile var hostReady: Boolean = false
        private set
    val sscReady: Boolean get() = streamReady

    @Volatile private var streamReady = false
    @Volatile private var lastConnectedAddress: String? = null
    @Volatile private var pendingReconnectAddress: String? = null
    @Volatile var framesSent = 0L
        private set
    @Volatile var underruns = 0L
        private set

    @Volatile private var libraryLoaded = false
    @Volatile private var libraryFailure: String? = null

    /** Load JNI explicitly before touching the legacy backend, and turn ABI/load
     *  problems into a recoverable error instead of an uncaught LinkageError. */
    @Synchronized fun prepare(): Boolean {
        if (libraryLoaded) return true
        return try {
            System.loadLibrary("btstack_host")
            libraryLoaded = true
            libraryFailure = null
            true
        } catch (t: Throwable) {
            libraryFailure = "${t.javaClass.simpleName}: ${t.message}"
            onLog("BTstack native library unavailable: $libraryFailure")
            false
        }
    }

    @Synchronized fun start(): Boolean {
        if (running) return true
        if (!hci.isOpen) { onLog("BTstack start refused: USB HCI adapter is not open"); return false }
        if (!prepare()) return false
        previousEvent = hci.onEvent
        previousAcl = hci.onAcl
        try {
            hci.onBtstackPacketSent = { nativeTransportPacketSent() }
            hci.onEvent = { event ->
                val packet = ByteArray(2 + event.params.size)
                packet[0] = event.code.toByte()
                packet[1] = event.params.size.toByte()
                System.arraycopy(event.params, 0, packet, 2, event.params.size)
                nativeOnPacket(Hci.PACKET_TYPE_EVENT.toInt(), packet)
            }
            hci.onAcl = { handle, payload ->
                val packet = ByteArray(4 + payload.size)
                val flagsAndHandle = (handle and 0x0FFF) or 0x2000
                packet[0] = flagsAndHandle.toByte()
                packet[1] = (flagsAndHandle ushr 8).toByte()
                packet[2] = payload.size.toByte()
                packet[3] = (payload.size ushr 8).toByte()
                System.arraycopy(payload, 0, packet, 4, payload.size)
                nativeOnPacket(Hci.PACKET_TYPE_ACL.toInt(), packet)
            }
            if (nativeStart(context.filesDir.absolutePath) == 0) {
                hci.onEvent = previousEvent
                hci.onAcl = previousAcl
                hci.onBtstackPacketSent = null
                previousEvent = null
                previousAcl = null
                onLog("BTstack native host refused to start")
                return false
            }
            running = true
            onLog("BTstack backend attached to external USB HCI transport")
            return true
        } catch (t: Throwable) {
            hci.onEvent = previousEvent
            hci.onAcl = previousAcl
            hci.onBtstackPacketSent = null
            previousEvent = null
            previousAcl = null
            onLog("BTstack startup exception: ${t.javaClass.simpleName}: ${t.message}")
            return false
        }
    }

    @Synchronized fun stop() {
        if (!running) return
        pendingReconnectAddress = null
        lastConnectedAddress = null
        hostReady = false
        streamReady = false
        mediaMtu = 0
        stopAudio()
        nativeStop()
        hci.onEvent = previousEvent; hci.onAcl = previousAcl
        hci.onBtstackPacketSent = null
        previousEvent = null; previousAcl = null
        running = false
    }

    @Suppress("unused")
    fun onNativeSend(packetType: Int, packet: ByteArray): Boolean {
        return when (packetType) {
            Hci.PACKET_TYPE_COMMAND.toInt() -> {
                if (packet.size < 3) return false
                val opcode = (packet[0].toInt() and 0xFF) or ((packet[1].toInt() and 0xFF) shl 8)
                val length = packet[2].toInt() and 0xFF
                if (length != packet.size - 3) {
                    onLog("BTstack malformed command: got ${packet.size - 3}, expected $length"); return false
                }
                hci.sendCommand(opcode ushr 10, opcode and 0x03FF, packet.copyOfRange(3, packet.size))
            }
            Hci.PACKET_TYPE_ACL.toInt() -> {
                if (packet.size < 4) return false
                val handle = ((packet[0].toInt() and 0xFF) or ((packet[1].toInt() and 0x0F) shl 8)) and 0x0FFF
                val length = (packet[2].toInt() and 0xFF) or ((packet[3].toInt() and 0xFF) shl 8)
                if (length != packet.size - 4) {
                    onLog("BTstack malformed ACL: got ${packet.size - 4}, expected $length"); return false
                }
                hci.sendAcl(handle, packet.copyOfRange(4, packet.size))
            }
            else -> { onLog("BTstack requested unsupported HCI packet type=$packetType"); false }
        }
    }

    @Suppress("unused") fun onNativeLog(message: String) = onLog(message)
    @Suppress("unused") fun onNativeRemoteCommand(operationId: Int, pressed: Boolean) {
        onLog("AVRCP passthrough received: op=0x%02X %s".format(operationId, if (pressed) "pressed" else "released"))
        val handler = onRemoteCommand
        if (handler != null) handler.invoke(operationId, pressed)
        else onLog("AVRCP command ignored: no player command handler is attached")
    }
    @Suppress("unused") fun onNativeDevice(address: String, name: String, rssi: Int) = onDevice(DiscoveredDevice(address, name, rssi))
    @Suppress("unused") fun onNativeState(state: String) {
        if (state.startsWith("BTstack ready:", ignoreCase = true)) hostReady = true
        if (state.contains("BTstack profile initialisation failed", ignoreCase = true) ||
            state.contains("BTstack HCI power-on failed", ignoreCase = true)) hostReady = false
        if (state.contains("stream stopped") || state.contains("disconnected")) {
            streamReady = false
            mediaMtu = 0
            stopAudio()
        }
        onState(state)
        // A mode change cannot be applied to an already-open AVDTP stream.
        // Wait for the ACL disconnect completion before reconnecting so BTstack
        // can negotiate a fresh SetConfiguration with the new SSC config byte.
        if (state.contains("disconnected")) {
            val address = pendingReconnectAddress
            if (address != null) {
                pendingReconnectAddress = null
                onLog("SSC mode changed; reconnecting to renegotiate the new AVDTP codec configuration")
                if (nativeConnect(address) == 0) {
                    onLog("Automatic codec-mode reconnect could not be queued; reconnect manually")
                }
            }
        }
    }
    @Suppress("unused") fun onNativeStreamStarted(mtu: Int) {
        mediaMtu = mtu
        streamReady = true
        hci.rawTraceEnabled = false
        onLog("BTstack A2DP media transport ready; MTU=$mtu")
        startAudio()
    }

    fun configureAudio(mode: A2dpSource.Mode, bitrate: Int, sourceProvider: () -> A2dpSource.PcmSource?) {
        val modeChanged = selectedMode.configByte != mode.configByte
        val settingsChanged = modeChanged || selectedBitrate != bitrate
        selectedMode = mode
        selectedBitrate = bitrate
        pcmProvider = sourceProvider
        nativeSetCodecMode(mode.configByte)
        onLog("BTstack SSC selection: ${mode.name}, ${mode.sampleRate} Hz, ${mode.bitsPerSample}-bit, ${bitrate / 1000} kbps")
        if (settingsChanged && streamReady) {
            if (modeChanged) {
                val address = lastConnectedAddress
                if (address != null) {
                    pendingReconnectAddress = address
                    stopAudio()
                    onLog("SSC codec mode changed; disconnecting to renegotiate AVDTP before sending the new format")
                    nativeDisconnect()
                } else {
                    onLog("SSC mode changed on an active stream but no peer address is available; reconnect required")
                    stopAudio()
                }
            } else {
                onLog("SSC bitrate changed; restarting encoder with the new bitrate")
                stopAudio()
                startAudio()
            }
        } else if (settingsChanged && audioRunning.get()) {
            stopAudio()
            startAudio()
        }
    }

    private fun startAudio() {
        synchronized(audioLifecycleLock) {
            if (mediaMtu <= 0 || audioRunning.get()) return
            framesSent = 0L
            underruns = 0L
            val generation = audioGeneration.incrementAndGet()
            audioRunning.set(true)
            audioThread = Thread({
                try { Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO) }
                catch (e: Exception) { onLog("SSC audio thread priority unavailable: ${e.message}") }
                audioLoop(generation)
            }, "btstack-ssc-encoder").apply {
                isDaemon = true
                start()
            }
        }
    }

    private fun stopAudio() {
        val thread = synchronized(audioLifecycleLock) {
            audioGeneration.incrementAndGet()
            audioRunning.set(false)
            audioThread.also { audioThread = null }
        }
        thread?.interrupt()
    }

    private fun audioLoop(generation: Long) {
        val mode = selectedMode
        if (!SscProtocol.modeMatches(mode.configByte, mode.sampleRate, mode.bitsPerSample)) {
            onLog("SSC mode/config mismatch: refusing ${mode.name} (cfg=0x%02X, %d Hz, %d-bit)"
                .format(mode.configByte, mode.sampleRate, mode.bitsPerSample))
            return
        }
        val rates = mode.bitrates.distinct().sorted()
        val topRate = selectedBitrate.takeIf { it in rates } ?: mode.defaultBitrate
        if (topRate != selectedBitrate) {
            onLog("Invalid SSC bitrate $selectedBitrate for ${mode.name}; using $topRate")
        }
        var timestamp = SscProtocol.RTP_TIMESTAMP_INITIAL
        val wide = mode.bitsPerSample == 24
        val pcm16 = ShortArray(SscEncoder.FRAME_INPUT_INT16S)
        val pcm16Second = ShortArray(SscEncoder.FRAME_INPUT_INT16S)
        val pcmFloat = FloatArray(SscEncoder.FRAME_INPUT_INT16S)
        val pcmFloatSecond = FloatArray(SscEncoder.FRAME_INPUT_INT16S)
        val pcmInt32 = IntArray(SscEncoder.FRAME_INPUT_INT16S)
        val pcmInt32Second = IntArray(SscEncoder.FRAME_INPUT_INT16S)
        var pcmLevelLogFrames = 0L
        val frameNs = 864_000_000_000L / mode.sampleRate
        var deadline = 0L
        var clockStarted = false
        var pcmDiagnosticsAt = 0L
        var lastSourceSamples = 0L
        var pcmFramesFedSinceLog = 0L
        var pcmFeedLogAt = System.nanoTime()
        var mediaQueueDrops = 0L
        var validFrames = 0L
        try {
            SscEncoder(mode.sampleRate).use { encoder ->
                val maxFrame = rates.maxOf { encoder.frameBytes(it) }
                val out = ByteArray(maxFrame * 2)
                val currentRate = SscProtocol.highestFittingBitrate(
                    mode.bitrates, topRate, mode.sampleRate, mediaMtu, encoder::frameBytes
                ) ?: run {
                    onLog("No SSC bitrate at or below selected $topRate bps fits negotiated media MTU $mediaMtu")
                    return@use
                }
                if (currentRate != selectedBitrate) {
                    onLog("SSC bitrate reduced from $selectedBitrate to $currentRate to fit media MTU $mediaMtu")
                }
                val expectedFrameBytes = encoder.frameBytes(currentRate)
                if (expectedFrameBytes <= 0 || expectedFrameBytes * 2 > out.size) {
                    onLog("SSC encoder rejected bitrate $currentRate")
                    return@use
                }
                val framesPerPacket = SscProtocol.framesPerPacket(
                    mode.sampleRate, topRate, currentRate, expectedFrameBytes, mediaMtu
                )
                onLog("SSC encoder ready (waiting for PCM): ${mode.name}, ${mode.sampleRate} Hz, ${mode.bitsPerSample}-bit, selected=$topRate bps effective=$currentRate bps, MTU=$mediaMtu, framesPerPacket=$framesPerPacket")

                while (audioRunning.get() && generation == audioGeneration.get()) {
                    // Bound queued media latency; never build a backlog that can later burst.
                    var queueWaitStarted = 0L
                    while (audioRunning.get() && generation == audioGeneration.get() && nativeMediaQueueDepth() >= 2) {
                        if (queueWaitStarted == 0L) {
                            queueWaitStarted = System.nanoTime()
                            onLog("BTstack media backpressure: waiting for can-send")
                        }
                        if (System.nanoTime() - queueWaitStarted > 5_000_000_000L) {
                            onLog("BTstack media transport stalled for >5 s; stopping encoder to avoid stale queued audio")
                            return@use
                        }
                        try { Thread.sleep(1) } catch (_: InterruptedException) { break }
                    }
                    if (!audioRunning.get() || generation != audioGeneration.get()) break
                    if (queueWaitStarted != 0L) {
                        val waitedMs = (System.nanoTime() - queueWaitStarted) / 1_000_000L
                        if (waitedMs >= 50L) onLog("BTstack media transport recovered after ${waitedMs} ms")
                    }
                    val source = pcmProvider?.invoke()
                    // An idle, connected A2DP stream is not an underrun.
                    if (source == null) {
                        try { Thread.sleep(20) } catch (_: InterruptedException) { break }
                        continue
                    }
                    // The file source has a native signed-24 path. Use it for FLAC
                    // instead of routing its integer ring through the float reader.
                    val signed24Pcm = wide && source.supportsSigned24Pcm
                    val firstReady = if (signed24Pcm) source.readFrameInt32(pcmInt32)
                                     else if (wide) source.readFrameFloat(pcmFloat)
                                     else source.readFrame(pcm16)
                    if (!firstReady) {
                        underruns++
                        if (underruns == 1L || underruns % 10L == 0L) {
                            onLog("SSC PCM starvation: frame=$underruns signed24=$signed24Pcm; pausing media clock until source rebuffered")
                        }
                        // Do not encode synthetic silence or advance the RTP timestamp
                        // when the file source has no PCM. FilePlayer now re-primes its
                        // ring before returning data again, preserving track position.
                        clockStarted = false
                        // EOF and decoder-error paths can return immediately; avoid
                        // spinning while the playlist controller advances or reports failure.
                        try { Thread.sleep(10) } catch (_: InterruptedException) { break }
                        continue
                    }
                    if (!audioRunning.get() || generation != audioGeneration.get()) break

                    // UHQ low-rate packets may aggregate two complete 864-sample frames.
                    if (framesPerPacket == 2) {
                        val secondReady = if (signed24Pcm) source.readFrameInt32(pcmInt32Second)
                                          else if (wide) source.readFrameFloat(pcmFloatSecond)
                                          else source.readFrame(pcm16Second)
                        if (!audioRunning.get() || generation != audioGeneration.get()) break
                        if (!secondReady) {
                            if (signed24Pcm) pcmInt32Second.fill(0)
                            else if (wide) pcmFloatSecond.fill(0f) else pcm16Second.fill(0)
                            underruns++
                        }
                    }

                    if (signed24Pcm && pcmLevelLogFrames++ % 128L == 0L) {
                        var min = Int.MAX_VALUE
                        var max = Int.MIN_VALUE
                        var peak = 0L
                        var sumSquares = 0.0
                        for (v in pcmInt32) {
                            min = minOf(min, v); max = maxOf(max, v)
                            val a = kotlin.math.abs(v.toLong())
                            peak = maxOf(peak, a)
                            sumSquares += v.toDouble() * v.toDouble()
                        }
                        val rms = kotlin.math.sqrt(sumSquares / pcmInt32.size)
                        onLog("BTstack SSC PCM: signed-24 min=$min max=$max peak=$peak rms=" +
                            String.format(java.util.Locale.US, "%.0f", rms) +
                            " route=" + (if (mode.sampleRate == 96000) "S32/UHQ" else "S24-to-S16/HiFi"))
                    }

                    if (!clockStarted) {
                        deadline = System.nanoTime()
                        clockStarted = true
                        onLog("SSC PCM stream started: sourceReady=true wide=$wide")
                    }

                    val now = System.nanoTime()
                    if (now - pcmDiagnosticsAt >= 5_000_000_000L) {
                        var peak = 0.0
                        var sumSquares = 0.0
                        val sampleCount = if (wide) pcmFloat.size else pcm16.size
                        for (i in 0 until sampleCount) {
                            val v = if (wide) pcmFloat[i].toDouble() else pcm16[i].toDouble() / 32768.0
                            peak = maxOf(peak, kotlin.math.abs(v))
                            sumSquares += v * v
                        }
                        val rms = kotlin.math.sqrt(sumSquares / sampleCount)
                        val fileSource = source as? FilePlayer
                        val sourceSamples = fileSource?.pcmSamplesRead ?: 0L
                        val elapsedSec = ((now - pcmFeedLogAt).coerceAtLeast(1L)) / 1_000_000_000.0
                        val sourceBytesPerSec = ((sourceSamples - lastSourceSamples).coerceAtLeast(0L) *
                            (if (wide) 4L else 2L) / elapsedSec).toLong()
                        val encodedBytesPerSec = (pcmFramesFedSinceLog * 864L * 2L *
                            (if (wide) 4L else 2L) / elapsedSec).toLong()
                        val mediaDepth = nativeMediaQueueDepth()
                        onLog("SSC PCM live: peak=" + String.format(java.util.Locale.US, "%.5f", peak) +
                            " rms=" + String.format(java.util.Locale.US, "%.5f", rms) +
                            " validFrames=$validFrames underruns=$underruns mediaDrops=$mediaQueueDrops" +
                            (if (fileSource != null) " ring=${fileSource.bufferFillPct}% sourcePCM=${sourceBytesPerSec}B/s" else "") +
                            " encoderPCM=${encodedBytesPerSec}B/s mediaQ=$mediaDepth/16 ACLQ=${hci.pendingAclPackets} credits=${hci.aclCreditsAvailable}/${hci.aclBufferCapacity}")
                        lastSourceSamples = sourceSamples
                        pcmFramesFedSinceLog = 0L
                        pcmFeedLogAt = now
                        pcmDiagnosticsAt = now
                    }

                    var n = if (signed24Pcm && mode.sampleRate == 96000) {
                        // UHQ: preserve right-justified signed 24-bit PCM.
                        encoder.encodeS32(pcmInt32, 0, 24, currentRate, out)
                    } else if (signed24Pcm) {
                        // HiFi uses the reference 16-bit encoder level.
                        for (i in pcm16.indices) pcm16[i] = SscProtocol.signed24ToSigned16(pcmInt32[i])
                        encoder.encode(pcm16, 0, currentRate, out)
                    } else if (wide && mode.sampleRate == 48000) {
                        // Resampled/float HiFi must use the same PCM16 input contract.
                        for (i in pcm16.indices) pcm16[i] = SscProtocol.normalizedFloatToSigned16(pcmFloat[i])
                        encoder.encode(pcm16, 0, currentRate, out)
                    } else if (wide) encoder.encodeFloat(pcmFloat, 0, currentRate, out)
                    else encoder.encode(pcm16, 0, currentRate, out)
                    if (n < 0) { onLog("SSC encode failed: $n"); break }
                    val firstSize = SscProtocol.frameSizeFromHeader(out, 0, mode.sampleRate, encoder::frameBytes)
                    if (firstSize == null || firstSize != n) {
                        onLog("SSC first frame/header mismatch: encoded=$n header=${firstSize ?: "invalid"}")
                        break
                    }
                    if (framesPerPacket == 2) {
                        val n2 = if (signed24Pcm && mode.sampleRate == 96000) {
                            encoder.encodeS32(pcmInt32Second, 0, 24, currentRate, out, n)
                        } else if (signed24Pcm) {
                            for (i in pcm16Second.indices) pcm16Second[i] =
                                SscProtocol.signed24ToSigned16(pcmInt32Second[i])
                            encoder.encode(pcm16Second, 0, currentRate, out, n)
                        } else if (wide && mode.sampleRate == 48000) {
                            for (i in pcm16Second.indices) pcm16Second[i] =
                                SscProtocol.normalizedFloatToSigned16(pcmFloatSecond[i])
                            encoder.encode(pcm16Second, 0, currentRate, out, n)
                        } else if (wide) encoder.encodeFloat(pcmFloatSecond, 0, currentRate, out, n)
                        else encoder.encode(pcm16Second, 0, currentRate, out, n)
                        if (n2 < 0) { onLog("SSC second-frame encode failed: $n2"); break }
                        val secondSize = SscProtocol.frameSizeFromHeader(out, n, mode.sampleRate, encoder::frameBytes)
                        if (secondSize == null || secondSize != n2 || n + secondSize > out.size) {
                            onLog("SSC second frame/header mismatch: encoded=$n2 header=${secondSize ?: "invalid"}")
                            break
                        }
                        n += secondSize
                    }
                    if (n > mediaMtu) {
                        onLog("SSC whole-frame payload $n exceeds negotiated media MTU $mediaMtu")
                        break
                    }
                    pcmFramesFedSinceLog += framesPerPacket.toLong()
                    if (nativeQueueMedia(out.copyOf(n), timestamp, 0) == 0) {
                        mediaQueueDrops++
                        if (mediaQueueDrops == 1L || mediaQueueDrops % 10L == 0L) {
                            onLog("BTstack media queue full; drops=$mediaQueueDrops depth=${nativeMediaQueueDepth()}/16")
                        }
                    } else {
                        framesSent += framesPerPacket
                        validFrames += framesPerPacket
                    }
                    timestamp += SscProtocol.RTP_TIMESTAMP_STEP * framesPerPacket
                    deadline += frameNs * framesPerPacket
                    val sleepNs = deadline - System.nanoTime()
                    if (sleepNs > 0) {
                        try { Thread.sleep(sleepNs / 1_000_000, (sleepNs % 1_000_000).toInt()) }
                        catch (_: InterruptedException) { break }
                    } else {
                        // A late encoder/USB round must not trigger a burst of catch-up packets.
                        deadline = System.nanoTime()
                    }
                }
            }
        } catch (e: LinkageError) {
            onLog("SSC native encoder unavailable: ${e.javaClass.simpleName}: ${e.message}")
        } catch (e: Exception) {
            if (audioRunning.get()) onLog("SSC audio thread failed: ${e.message}")
        } finally {
            synchronized(audioLifecycleLock) {
                if (generation == audioGeneration.get()) {
                    audioRunning.set(false)
                    audioThread = null
                }
            }
            onLog("SSC audio thread stopped; generation=$generation frames=$framesSent validFrames=$validFrames underruns=$underruns")
        }
    }

    fun startInquiry(durationUnits: Int = 4): Boolean =
        running && nativeStartInquiry(durationUnits.coerceIn(2, 20)) != 0
    fun stopInquiry() { if (running) nativeStopInquiry() }
    fun connect(address: String): Boolean {
        if (!running) return false
        lastConnectedAddress = address
        pendingReconnectAddress = null
        hci.rawTraceEnabled = true
        return nativeConnect(address) != 0
    }
    fun disconnect() {
        pendingReconnectAddress = null
        lastConnectedAddress = null
        streamReady = false
        mediaMtu = 0
        stopAudio()
        hci.rawTraceEnabled = false
        if (running) nativeDisconnect()
    }
    private external fun nativeStart(storageDirectory: String): Int
    private external fun nativeOnPacket(packetType: Int, data: ByteArray)
    private external fun nativeTransportPacketSent()
    private external fun nativeStop()
    private external fun nativeStartInquiry(duration: Int): Int
    private external fun nativeStopInquiry()
    private external fun nativeConnect(address: String): Int
    private external fun nativeDisconnect()
    private external fun nativeSetCodecMode(mode: Int)
    private external fun nativeQueueMedia(payload: ByteArray, timestamp: Int, marker: Int): Int
    private external fun nativeMediaQueueDepth(): Int
}
