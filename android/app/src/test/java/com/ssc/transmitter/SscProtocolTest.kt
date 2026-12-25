package com.ssc.transmitter

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class SscProtocolTest {
    @Test fun configUsesOnlyAdvertisedOptionalFlag() {
        assertEquals(0x28, SscProtocol.negotiatedConfig(SscProtocol.FLAG_RATE_44K1, 0x3E))
        assertEquals(0x18, SscProtocol.negotiatedConfig(SscProtocol.FLAG_RATE_48K, 0x3E))
        assertEquals(0x0C, SscProtocol.negotiatedConfig(SscProtocol.FLAG_HIFI_24, 0x3E))
        assertEquals(0x0A, SscProtocol.negotiatedConfig(SscProtocol.FLAG_UHQ_V2, 0x3E))
        assertEquals(0x20, SscProtocol.negotiatedConfig(SscProtocol.FLAG_RATE_44K1, 0x36))
        assertEquals(0x02, SscProtocol.negotiatedConfig(SscProtocol.FLAG_UHQ_V2, 0x36))
    }

    @Test fun codecFlagsMatchTheirEncoderSampleRateAndBitDepth() {
        assertEquals(true, SscProtocol.modeMatches(0x20, 44100, 16))
        assertEquals(true, SscProtocol.modeMatches(0x10, 48000, 16))
        assertEquals(true, SscProtocol.modeMatches(0x04, 48000, 24))
        assertEquals(true, SscProtocol.modeMatches(0x02, 96000, 24))
        assertEquals(false, SscProtocol.modeMatches(0x02, 48000, 24))
        assertEquals(false, SscProtocol.modeMatches(0x04, 96000, 24))
    }

    @Test fun allFourModesHaveMatchingSampleRateAndBitDepthRequirements() {
        val modes = listOf(A2dpSource.MODE_44, A2dpSource.MODE_48,
            A2dpSource.MODE_HIFI48, A2dpSource.MODE_UHQ96)
        assertEquals(4, modes.map { it.configByte }.distinct().size)
        modes.forEach { mode ->
            assertEquals(true, SscProtocol.modeMatches(mode.configByte, mode.sampleRate, mode.bitsPerSample))
            assertEquals(false, SscProtocol.modeMatches(mode.configByte, mode.sampleRate,
                if (mode.bitsPerSample == 16) 24 else 16))
            assertEquals(true, mode.bitrates.isNotEmpty())
            assertEquals(true, mode.bitrates.all { it in SscEncoder.FAMILY || it in SscEncoder.EFAMILY })
            assertEquals(true, mode.defaultBitrate in mode.bitrates)
        }
    }

    @Test fun hifiPcmConversionIsClampedAndNonFiniteFloatBecomesSilence() {
        assertEquals(Short.MIN_VALUE, SscProtocol.signed24ToSigned16(-8388608))
        assertEquals(Short.MAX_VALUE, SscProtocol.signed24ToSigned16(8388607))
        assertEquals(0.toShort(), SscProtocol.signed24ToSigned16(0))
        assertEquals(Short.MIN_VALUE, SscProtocol.normalizedFloatToSigned16(-1.0f))
        assertEquals(0.toShort(), SscProtocol.normalizedFloatToSigned16(0.0f))
        assertEquals(Short.MAX_VALUE, SscProtocol.normalizedFloatToSigned16(1.0f))
        assertEquals(0.toShort(), SscProtocol.normalizedFloatToSigned16(Float.NaN))
        assertEquals(0.toShort(), SscProtocol.normalizedFloatToSigned16(Float.POSITIVE_INFINITY))
    }

    @Test fun sinkUhqDisableBitWinsOverUhqCapability() {
        assertNull(SscProtocol.negotiatedConfig(SscProtocol.FLAG_UHQ_V2, 0x3F))
    }

    @Test fun uhqCompatibilityRetryRequiresAllAdvertisedBits() {
        assertEquals(0x0E, SscProtocol.uhqCompatibilityConfig(0x0A, 0x3E))
        assertNull(SscProtocol.uhqCompatibilityConfig(0x0A, 0x0A))
        assertNull(SscProtocol.uhqCompatibilityConfig(0x0E, 0x3E))
    }

    @Test fun topRateUsesOneFrameAndLowerUhqAbrRungsMayUseTwo() {
        assertEquals(1, SscProtocol.framesPerPacket(96000, 584000, 584000, 660, 1005))
        assertEquals(2, SscProtocol.framesPerPacket(96000, 584000, 291000, 330, 1005))
        assertEquals(2, SscProtocol.framesPerPacket(96000, 584000, 152000, 174, 1005))
        assertEquals(1, SscProtocol.framesPerPacket(96000, 291000, 291000, 330, 1005))
        assertEquals(1, SscProtocol.framesPerPacket(96000, 584000, 291000, 330, 600))
        assertEquals(1, SscProtocol.framesPerPacket(48000, 229000, 128000, 200, 1005))
    }

    @Test fun bitrateSelectionNeverExceedsTheSelectedTopRate() {
        val rates = intArrayOf(88000, 128000, 229000)
        val sizes = mapOf(88000 to 224, 128000 to 330, 229000 to 576)
        assertEquals(
            128000,
            SscProtocol.highestFittingBitrate(rates, 128000, 48000, 1005) { sizes[it] ?: 0 }
        )
        assertEquals(
            229000,
            SscProtocol.highestFittingBitrate(rates, 229000, 44100, 1005) { sizes[it] ?: 0 }
        )
    }

    @Test fun uhqMtuFallbackUsesTwoFramesOnlyWhenTheyFit() {
        val rates = intArrayOf(152000, 291000, 584000)
        val sizes = mapOf(152000 to 174, 291000 to 330, 584000 to 660)
        val frameBytes: (Int) -> Int = { sizes[it] ?: 0 }
        assertEquals(584000, SscProtocol.highestFittingBitrate(rates, 584000, 96000, 1005, frameBytes))
        assertEquals(291000, SscProtocol.highestFittingBitrate(rates, 584000, 96000, 350, frameBytes))
        assertEquals(152000, SscProtocol.highestFittingBitrate(rates, 584000, 96000, 320, frameBytes))
        assertEquals(152000, SscProtocol.highestFittingBitrate(rates, 152000, 96000, 1005, frameBytes))
    }

    @Test fun sscRtpTimestampAdvancesBySamplesNotPackets() {
        assertEquals(1, SscProtocol.RTP_TIMESTAMP_INITIAL)
        assertEquals(864, SscProtocol.RTP_TIMESTAMP_STEP)
        assertEquals(864, SscProtocol.RTP_TIMESTAMP_STEP * 1)
        assertEquals(1728, SscProtocol.RTP_TIMESTAMP_STEP * 2)
    }

    @Test fun sscFrameLengthIsDerivedFromTheHeaderBitrateCode() {
        val sizes = mapOf(192000 to 484, 584000 to 660, 152000 to 174)
        val resolver: (Int) -> Int = { sizes[it] ?: 0 }
        assertEquals(484, SscProtocol.frameSizeFromHeader(
            byteArrayOf(0xFF.toByte(), 0xEE.toByte(), 0x01, 0xF3.toByte()), 0, 48000, resolver))
        assertEquals(660, SscProtocol.frameSizeFromHeader(
            byteArrayOf(0xFF.toByte(), 0xE0.toByte(), 0x01, 0x03), 0, 96000, resolver))
        // Sequence 224..239 makes the E-family sequence byte equal 0xEE.
        // It must still be decoded as E-family when byte 3 carries E3.
        assertEquals(660, SscProtocol.frameSizeFromHeader(
            byteArrayOf(0xFF.toByte(), 0xEE.toByte(), 0x0D, 0x03), 0, 96000, resolver))
        assertEquals(660, SscProtocol.frameSizeFromHeader(
            byteArrayOf(0xFF.toByte(), 0xEE.toByte(), 0xFD.toByte(), 0xE3.toByte()), 0, 96000, resolver))
        assertEquals(174, SscProtocol.frameSizeFromHeader(
            byteArrayOf(0xFF.toByte(), 0xE0.toByte(), 0x01, 0x06), 0, 96000, resolver))
        assertNull(SscProtocol.frameSizeFromHeader(
            byteArrayOf(0x00, 0xEE.toByte(), 0x01, 0xF3.toByte()), 0, 48000, resolver))
    }
}
