package com.ssc.transmitter

import kotlin.math.roundToInt

/**
 * Small, platform-independent SSC wire-policy helpers. Values are based on
 * crossc's tested Buds4 Pro policy and the SSC encoder's supported modes.
 */
object SscProtocol {
    const val FLAG_UHQ_V2 = 0x02
    const val FLAG_HIFI_24 = 0x04
    const val FLAG_OPTIONAL_NO_LIMIT = 0x08
    const val FLAG_RATE_48K = 0x10
    const val FLAG_RATE_44K1 = 0x20
    const val FLAG_UHQ_DISABLED = 0x01

    const val CONFIG_UHQ_PREFERRED = 0x0A
    const val CONFIG_UHQ_COMPAT = 0x0E

    // RTP timestamps for SSC use the media sample clock. Each SSC frame
    // represents 864 samples per channel.
    const val FRAME_SAMPLES = 864
    const val RTP_TIMESTAMP_INITIAL = 1
    const val RTP_TIMESTAMP_STEP = FRAME_SAMPLES

    /** Derive one complete SSC frame length from its 4-byte header.
     * SSC has no explicit length field: the bitrate code identifies the
     * frame size for the negotiated sample-rate family. */
    fun frameSizeFromHeader(
        data: ByteArray,
        offset: Int,
        sampleRate: Int,
        frameBytes: (Int) -> Int,
    ): Int? {
        if (sampleRate != 44100 && sampleRate != 48000 && sampleRate != 96000) return null
        if (offset < 0 || offset > data.size - 4) return null
        if ((data[offset].toInt() and 0xFF) != 0xFF) return null
        val family = data[offset + 1].toInt() and 0xFF
        val codeByte = data[offset + 3].toInt() and 0xFF
        // E-family frames also use 0xEE in byte 1 when the sequence
        // high nibble is 0xE (sequence 224..239). Do not classify 0xEE
        // as non-E-family until byte 3 has been examined: non-E-family
        // codes are F0..F6, while E-family codes occupy the low 5 bits.
        val code = when {
            family == 0xEE && codeByte in 0xF0..0xF6 -> codeByte
            family == 0xEE && (codeByte and 0x1F) in 0x00..0x06 ->
                0xE0 or (codeByte and 0x1F)
            family in 0xE0..0xEF -> 0xE0 or (codeByte and 0x1F)
            else -> return null
        }
        val bitrate = when (code) {
            0xF0 -> 88000
            0xF1 -> 96000
            0xF2 -> 128000
            0xF3 -> 192000
            0xF4 -> 229000
            0xF5 -> 328000
            0xF6 -> 256000
            0xE0 -> 291000
            0xE1 -> 308000
            0xE2 -> 442000
            0xE3 -> 584000
            0xE4 -> 886000
            0xE5 -> 250000
            0xE6 -> 152000
            else -> return null
        }
        val size = frameBytes(bitrate)
        return size.takeIf { it >= 4 }
    }

    /** Convert right-justified signed 24-bit samples to the HiFi PCM16 level. */
    fun signed24ToSigned16(sample: Int): Short =
        ((sample + 128) shr 8).coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort()

    /** Convert normalized float PCM to signed 16-bit with finite-value protection. */
    fun normalizedFloatToSigned16(sample: Float): Short {
        if (!sample.isFinite()) return 0
        return (sample * 32768f).roundToInt()
            .coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort()
    }

    /** Ensure the negotiated mode flag selects the encoder's matching PCM mode. */
    fun modeMatches(requiredModeFlag: Int, sampleRate: Int, bitsPerSample: Int): Boolean =
        when (requiredModeFlag) {
            FLAG_RATE_44K1 -> sampleRate == 44100 && bitsPerSample == 16
            FLAG_RATE_48K -> sampleRate == 48000 && bitsPerSample == 16
            FLAG_HIFI_24 -> sampleRate == 48000 && bitsPerSample == 24
            FLAG_UHQ_V2 -> sampleRate == 96000 && bitsPerSample == 24
            else -> false
        }

    /**
     * Build the configuration byte from a required mode bit and optional
     * features actually advertised by the sink. Returns null when unsupported.
     */
    fun negotiatedConfig(requiredModeFlag: Int, sinkCaps: Int): Int? {
        if (requiredModeFlag == FLAG_UHQ_V2 && (sinkCaps and FLAG_UHQ_DISABLED) != 0) return null
        if ((sinkCaps and requiredModeFlag) != requiredModeFlag) return null
        return requiredModeFlag or (sinkCaps and FLAG_OPTIONAL_NO_LIMIT)
    }

    /** crossc's preferred 0x0A UHQ config may be retried as 0x0E only if all bits exist. */
    fun uhqCompatibilityConfig(requested: Int, sinkCaps: Int): Int? =
        if (requested == CONFIG_UHQ_PREFERRED &&
            (sinkCaps and CONFIG_UHQ_COMPAT) == CONFIG_UHQ_COMPAT) CONFIG_UHQ_COMPAT else null

    /**
     * Highest MTU-safe bitrate that does not exceed the user's selected top
     * rate. SSC can change bitrate in each frame header without renegotiating
     * AVDTP. UHQ's lower rungs may aggregate two frames when they fit.
     */
    fun highestFittingBitrate(
        rates: IntArray,
        selectedTopRate: Int,
        sampleRate: Int,
        mediaMtu: Int,
        frameBytes: (Int) -> Int,
    ): Int? = rates.asSequence()
        .distinct()
        .filter { it <= selectedTopRate }
        .sorted()
        .filter { rate ->
            val bytes = frameBytes(rate)
            if (bytes <= 0) false
            else bytes * framesPerPacket(sampleRate, selectedTopRate, rate, bytes, mediaMtu) <= mediaMtu
        }
        .maxOrNull()

    /**
     * The configured/top bitrate uses one frame per packet. When adaptive
     * bitrate drops to the lower UHQ rungs, aggregate two frames if the peer
     * MTU can carry them; otherwise keep one frame.
     */
    fun framesPerPacket(
        sampleRate: Int,
        topBitrate: Int,
        currentBitrate: Int,
        frameBytes: Int,
        maxPayloadBytes: Int,
    ): Int {
        if (sampleRate != 96000 || currentBitrate >= topBitrate || currentBitrate > 291000) return 1
        return if (frameBytes * 2 <= maxPayloadBytes) 2 else 1
    }
}
