package com.ssc.transmitter

import org.junit.Assert.assertEquals
import org.junit.Test

class VolumeScaleTest {
    @Test fun mapsAndroidNotchesToPcmPercent() {
        assertEquals(0, VolumeScale.stepToPercent(0, 15))
        assertEquals(7, VolumeScale.stepToPercent(1, 15))
        assertEquals(53, VolumeScale.stepToPercent(8, 15))
        assertEquals(100, VolumeScale.stepToPercent(15, 15))
    }

    @Test fun mapsPcmPercentBackToNearestAndroidNotch() {
        assertEquals(0, VolumeScale.percentToStep(0, 15))
        assertEquals(8, VolumeScale.percentToStep(50, 15))
        assertEquals(15, VolumeScale.percentToStep(100, 15))
    }

    @Test fun clampsOutOfRangeValues() {
        assertEquals(0, VolumeScale.percentToStep(-10, 15))
        assertEquals(15, VolumeScale.percentToStep(110, 15))
        assertEquals(0, VolumeScale.stepToPercent(-1, 15))
        assertEquals(100, VolumeScale.stepToPercent(16, 15))
    }
}
