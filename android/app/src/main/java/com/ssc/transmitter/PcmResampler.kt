package com.ssc.transmitter

/**
 * Stateful stereo float PCM resampler backed by upstream libsoxr 0.1.3.
 *
 * Uses SoXR's very-high-quality (VHQ), steep-filter constant-rate engine.
 * Input and output are interleaved stereo float samples in [-1, 1]. The native
 * SoXR state is retained across MediaCodec output buffers, preserving filter
 * history and phase continuity.
 */
class PcmResampler : AutoCloseable {
    private var handle = 0L
    private var sourceRate = 0
    private var targetRate = 0

    @Synchronized
    fun reset() {
        if (handle != 0L) SoXRNative.nativeClear(handle)
    }

    @Synchronized
    fun process(
        input: FloatArray,
        channels: Int,
        sourceRate: Int,
        targetRate: Int
    ): FloatArray {
        require(channels > 0) { "channels must be positive" }
        require(sourceRate > 0 && targetRate > 0) { "sample rates must be positive" }
        val frames = input.size / channels
        if (frames == 0) return FloatArray(0)

        if (handle == 0L || this.sourceRate != sourceRate || this.targetRate != targetRate) {
            releaseHandle()
            handle = SoXRNative.nativeCreate(sourceRate, targetRate)
            if (handle == 0L) {
                throw IllegalStateException("libsoxr could not create ${sourceRate}Hz -> ${targetRate}Hz VHQ resampler")
            }
            this.sourceRate = sourceRate
            this.targetRate = targetRate
        }

        // SoXR consumes interleaved samples. Normalize channel layout here:
        // mono is duplicated; multichannel input is deliberately downmixed by
        // selecting FL/FR, matching NSSC's previous channel policy.
        val stereo = if (channels == 2 && input.size == frames * 2) {
            input
        } else {
            FloatArray(frames * 2).also { output ->
                for (frame in 0 until frames) {
                    val base = frame * channels
                    val left = input[base]
                    val right = if (channels == 1) left else input[base + 1]
                    output[frame * 2] = left
                    output[frame * 2 + 1] = right
                }
            }
        }
        return SoXRNative.nativeProcess(handle, stereo)
            ?: throw IllegalStateException("libsoxr processing failed")
    }

    /** Drain SoXR's delayed filter output at end-of-stream. */
    @Synchronized
    fun flush(): FloatArray {
        if (handle == 0L) return FloatArray(0)
        return SoXRNative.nativeFlush(handle)
            ?: throw IllegalStateException("libsoxr flush failed")
    }

    @Synchronized
    override fun close() {
        releaseHandle()
    }

    private fun releaseHandle() {
        if (handle != 0L) SoXRNative.nativeDestroy(handle)
        handle = 0L
        sourceRate = 0
        targetRate = 0
    }
}

/** JNI access to the SoXR engine linked into ssc_encoder_jni. */
private object SoXRNative {
    init { System.loadLibrary("ssc_encoder_jni") }

    external fun nativeCreate(inputRate: Int, outputRate: Int): Long
    external fun nativeDestroy(handle: Long)
    external fun nativeClear(handle: Long)
    external fun nativeProcess(handle: Long, pcm: FloatArray): FloatArray?
    external fun nativeFlush(handle: Long): FloatArray?
}
