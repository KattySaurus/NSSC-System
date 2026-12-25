package com.ssc.transmitter

/**
 * JNI wrapper for the vendored Samsung SSC encoder (BSD-3-Clause, upstream
 * WillyBilly06/samsung-ssc-encoder). One instance is not thread-safe: the
 * streaming thread owns it after create.
 *
 * One SSC frame = 864 interleaved stereo int16 samples (L R L R ...) in,
 * one variable-size frame out (4-byte header FF Ex/Fx + range-coded payload).
 */
object SscEncoderNative {
    init { System.loadLibrary("ssc_encoder_jni") }

    external fun nativeCreate(sampleRate: Int): Long
    external fun nativeDestroy(handle: Long)
    external fun nativeReset(handle: Long)
    external fun nativeFrameBytes(sampleRate: Int, bitrate: Int): Int
    external fun nativeBitrate(bitrateOrCode: Int): Int
    external fun nativeEncode(handle: Long, pcm: ShortArray, pcmOffset: Int,
                              bitrate: Int, flags: Int, out: ByteArray, outOffset: Int): Int
    external fun nativeEncodeFloat(handle: Long, pcm: FloatArray, pcmOffset: Int,
                                   bitrate: Int, flags: Int, out: ByteArray, outOffset: Int): Int
    external fun nativeEncodeS32(handle: Long, pcm: IntArray, pcmOffset: Int, bitsPerSample: Int,
                                 bitrate: Int, flags: Int, out: ByteArray, outOffset: Int): Int
}

class SscEncoder(val sampleRate: Int) : AutoCloseable {
    companion object {
        const val FRAME_SAMPLES = 864
        const val FRAME_INPUT_INT16S = FRAME_SAMPLES * 2
        const val MAX_FRAME_BYTES = 2172

        /* Rate codes / bitrates (bps) supported by the encoder. */
        val FAMILY = intArrayOf(88000, 96000, 128000, 192000, 229000, 328000, 256000)
        val EFAMILY = intArrayOf(291000, 308000, 442000, 584000, 886000, 250000, 152000)
    }

    private var handle: Long = SscEncoderNative.nativeCreate(sampleRate)

    init {
        if (handle == 0L) throw IllegalStateException("ssc_encoder_create($sampleRate) failed")
    }

    fun frameBytes(bitrate: Int): Int =
        if (handle != 0L) SscEncoderNative.nativeFrameBytes(sampleRate, bitrate) else 0

    fun reset() { if (handle != 0L) SscEncoderNative.nativeReset(handle) }

    /** Encode one frame from pcm[pcmOffset .. +1728]; returns frame size or negative error. */
    fun encode(pcm: ShortArray, pcmOffset: Int, bitrate: Int, out: ByteArray, outOffset: Int = 0,
               flags: Int = 0): Int {
        if (handle == 0L) return -1
        return SscEncoderNative.nativeEncode(handle, pcm, pcmOffset, bitrate, flags, out, outOffset)
    }

    /** Encode one frame of normalized interleaved float PCM [-1, 1), preserving
     * the 24-bit source path required for Seamless HiFi / UHQ. */
    fun encodeFloat(pcm: FloatArray, pcmOffset: Int, bitrate: Int, out: ByteArray,
                    outOffset: Int = 0, flags: Int = 0): Int {
        if (handle == 0L) return -1
        return SscEncoderNative.nativeEncodeFloat(handle, pcm, pcmOffset, bitrate, flags, out, outOffset)
    }

    /** Encode right-justified signed integer PCM (24-bit FLAC uses int32 storage). */
    fun encodeS32(pcm: IntArray, pcmOffset: Int, bitsPerSample: Int, bitrate: Int,
                  out: ByteArray, outOffset: Int = 0, flags: Int = 0): Int {
        if (handle == 0L) return -1
        return SscEncoderNative.nativeEncodeS32(handle, pcm, pcmOffset, bitsPerSample,
            bitrate, flags, out, outOffset)
    }

    override fun close() {
        if (handle != 0L) {
            SscEncoderNative.nativeDestroy(handle)
            handle = 0L
        }
    }
}