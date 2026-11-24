package com.smsoft.carnavigationhelper.nav

import com.smsoft.carnavigationhelper.nav.ev.EvSpeech
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test

class EngineKeyTest {
    @Test
    fun replacedTileFileGetsANewEngine() {
        val a = EngineKey.of("/x/routing/r.tar", 100L, 5_000L)
        assertEquals(a, EngineKey.of("/x/routing/r.tar", 100L, 5_000L))
        assertNotEquals(a, EngineKey.of("/x/routing/r.tar", 200L, 5_000L))
        assertNotEquals(a, EngineKey.of("/x/routing/r.tar", 100L, 6_000L))
        assertNotEquals(a, EngineKey.of("/x/routing/other.tar", 100L, 5_000L))
    }

    @Test
    fun speechPercentSurvivesNanAndInfinity() {
        assertEquals(0, EvSpeech.percent(Double.NaN))
        assertEquals(0, EvSpeech.percent(Double.POSITIVE_INFINITY))
        assertEquals(45, EvSpeech.percent(0.45))
    }
}
