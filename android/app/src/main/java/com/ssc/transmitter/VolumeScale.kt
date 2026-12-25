package com.ssc.transmitter

import kotlin.math.roundToInt

/** Maps NSSC's fine-grained PCM gain to Android's discrete system volume steps. */
internal object VolumeScale {
    fun percentToStep(percent: Int, maxSteps: Int): Int {
        val maximum = maxSteps.coerceAtLeast(1)
        return (percent.coerceIn(0, 100) * maximum / 100f)
            .roundToInt().coerceIn(0, maximum)
    }

    fun stepToPercent(step: Int, maxSteps: Int): Int {
        val maximum = maxSteps.coerceAtLeast(1)
        return (step.coerceIn(0, maximum) * 100f / maximum)
            .roundToInt().coerceIn(0, 100)
    }
}
