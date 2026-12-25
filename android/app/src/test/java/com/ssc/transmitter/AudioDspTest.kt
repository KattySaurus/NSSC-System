package com.ssc.transmitter

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class AudioDspTest {
    @Test fun offPresetIsExactBypass() {
        val input = floatArrayOf(0.25f, -0.5f, 0.75f, -0.125f)
        val output = input.copyOf()
        AudioDspProcessor(AudioDspPresets.find("off"), 48000).process(output, 48000)
        assertArrayEquals(input, output, 0f)
    }

    @Test fun widePresetIncreasesSideEnergy() {
        val input = floatArrayOf(0.5f, -0.5f)
        AudioDspProcessor(AudioDspPresets.find("wide"), 48000).process(input, 48000)
        assertTrue(kotlin.math.abs(input[0]) > 0.5f)
        assertTrue(kotlin.math.abs(input[1]) > 0.5f)
    }

    @Test fun crossfeedAddsFilteredOppositeChannelSignal() {
        val input = FloatArray(64)
        input[0] = 0.8f
        AudioDspProcessor(AudioDspPresets.find("crossfeed"), 48000).process(input, 48000)
        assertTrue(input[1] > 0f)
    }

    @Test fun hrtfProducesDelayedContralateralSignal() {
        val samples = FloatArray(256)
        samples[0] = 0.8f
        HrtfProcessor(35f, 48000).process(samples, 48000)
        assertTrue(kotlin.math.abs(samples[0]) > 0.01f)
        assertTrue((1 until samples.size step 2).any { kotlin.math.abs(samples[it]) > 0.0001f })
        assertTrue(samples.all { it.isFinite() })
    }

    @Test fun hrtfHandlesRateChangesAndKeepsOutputFinite() {
        val processor = HrtfProcessor(45f, 48000)
        val first = FloatArray(512) { if (it % 2 == 0) 0.2f else -0.2f }
        processor.process(first, 48000)
        val second = FloatArray(512) { if (it % 2 == 0) 0.2f else -0.2f }
        processor.process(second, 96000)
        assertTrue(second.all { it.isFinite() && it in -1f..1f })
    }
}
