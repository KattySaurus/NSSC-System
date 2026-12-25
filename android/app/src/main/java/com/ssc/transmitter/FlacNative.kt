package com.ssc.transmitter

import java.io.InputStream

internal interface FlacPcmSink {
    fun onFlacPcm(sampleRate: Int, channels: Int, bitsPerSample: Int, samples: IntArray, frames: Int)
}

internal object FlacNative {
    init { System.loadLibrary("ssc_encoder_jni") }
    @JvmStatic external fun decode(input: InputStream, sink: FlacPcmSink, skipFrames: Long): Int
}
