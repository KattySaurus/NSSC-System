package com.ssc.transmitter

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ReplayGainTest {
    @Test fun prefersTrackGainAndLimitsPeakClipping() {
        val result = ReplayGainReader.fromComments(listOf(
            "REPLAYGAIN_TRACK_GAIN=-4.00 dB",
            "REPLAYGAIN_ALBUM_GAIN=-7.00 dB",
            "REPLAYGAIN_TRACK_PEAK=1.25"
        ))!!
        assertEquals(-4.0f, result.gainDb, 0.01f)
        assertEquals(1.25f, result.peak!!, 0.001f)
        val peakLimited = ReplayGainReader.fromComments(listOf(
            "REPLAYGAIN_TRACK_GAIN=+2.0 dB",
            "REPLAYGAIN_TRACK_PEAK=1.25"
        ))!!
        assertEquals(-1.94f, peakLimited.gainDb, 0.02f)
    }

    @Test fun fallsBackToAlbumGainWhenTrackGainIsMissing() {
        val result = ReplayGainReader.fromComments(listOf("REPLAYGAIN_ALBUM_GAIN=+2.5 dB"))!!
        assertEquals(2.5f, result.gainDb, 0.01f)
    }

    @Test fun ignoresMalformedOrUnrelatedTags() {
        assertNull(ReplayGainReader.fromComments(listOf("TITLE=Song", "REPLAYGAIN_TRACK_GAIN=very loud")))
        assertNull(ReplayGainReader.parseTxxx("ARTIST", "Someone"))
        assertEquals("REPLAYGAIN_TRACK_GAIN" to "-3.0 dB",
            ReplayGainReader.parseTxxx("replaygain_track_gain", "-3.0 dB"))
    }
}
