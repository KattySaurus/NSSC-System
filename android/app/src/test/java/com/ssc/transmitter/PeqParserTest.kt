package com.ssc.transmitter

import org.junit.Assert.*
import org.junit.Test

class PeqParserTest {
    @Test fun parsesApo() {
        val p = PeqParser.parse("test.txt", "Preamp: -4.0 dB\nFilter 1: ON PK Fc 35 Hz Gain 0.5 dB Q 1.00\nFilter 2: ON LSC Fc 100 Hz Gain -2.0 dB Q 0.71").single()
        assertEquals(-4.0, p.preampDb, 0.0001)
        assertEquals(2, p.filters.size)
        assertEquals(PeqFilter.Kind.PEAK, p.filters[0].kind)
        assertEquals(PeqFilter.Kind.LOW_SHELF, p.filters[1].kind)
    }
    @Test fun parsesPoweramp() {
        val json = """[{"name":"Test","preamp":-4.0,"parametric":true,"bands":[{"type":3,"channels":0,"frequency":1000,"q":1.0,"gain":2.0,"color":0},{"type":4,"channels":0,"frequency":100,"q":0.8,"gain":-2.0,"color":0},{"type":5,"channels":0,"frequency":10000,"q":0.8,"gain":1.0,"color":0}]}]"""
        val p = PeqParser.parse("test.json", json).single()
        assertEquals(3, p.filters.size)
        assertEquals(PeqFilter.Kind.LOW_SHELF, p.filters[1].kind)
        assertEquals(PeqFilter.Kind.HIGH_SHELF, p.filters[2].kind)
    }
    @Test fun rejectsUnsupportedPowerampTypes() {
        val json = """[{"name":"Bad","preamp":0,"parametric":true,"bands":[{"type":0,"channels":0,"frequency":100,"q":0.8,"gain":1.0,"color":0}]}]"""
        try { PeqParser.parse("bad.json", json); fail("expected unsupported type") }
        catch (e: IllegalArgumentException) { assertTrue(e.message!!.contains("cannot reproduce")) }
    }

    @Test fun skipsNeutralPowerampTonePlaceholders() {
        val json = """[{"name":"Tone placeholders","preamp":0,"parametric":true,"bands":[
            {"type":0,"channels":0,"frequency":90,"q":0,"gain":0,"color":0},
            {"type":1,"channels":0,"frequency":10000,"q":0,"gain":0,"color":0},
            {"type":3,"channels":0,"frequency":1000,"q":1,"gain":2,"color":0}
        ]}]"""
        val p = PeqParser.parse("tone.json", json).single()
        assertEquals(1, p.filters.size)
        assertEquals(PeqFilter.Kind.PEAK, p.filters.single().kind)
    }

    @Test fun rejectsPowerampBandPassEvenAtZeroGain() {
        val json = """[{"name":"Band pass","preamp":0,"parametric":true,"bands":[
            {"type":2,"channels":0,"frequency":1000,"q":1,"gain":0,"color":0}
        ]}]"""
        try { PeqParser.parse("bandpass.json", json); fail("expected unsupported band-pass") }
        catch (e: IllegalArgumentException) { assertTrue(e.message!!.contains("band-pass")) }
    }

}
