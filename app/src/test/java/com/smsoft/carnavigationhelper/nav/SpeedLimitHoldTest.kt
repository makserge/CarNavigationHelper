package com.smsoft.carnavigationhelper.nav

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SpeedLimitHoldTest {
    @Test
    fun postedLimitSurvivesAShortUntaggedStretch() {
        val h = SpeedLimitHold()
        assertEquals(50, h.update(50, 100.0, 0))
        assertEquals(50, h.update(null, 140.0, 3_000)) // 40 m gap
        assertEquals(60, h.update(60, 150.0, 4_000)) // a posted value always wins
    }

    @Test
    fun holdEndsAfter300MetersOr20Seconds() {
        val h = SpeedLimitHold()
        h.update(50, 100.0, 0)
        assertNull(h.update(null, 401.0, 1_000))
        val g = SpeedLimitHold()
        g.update(50, 100.0, 0)
        assertEquals(50, g.update(null, 150.0, 20_000))
        assertNull(g.update(null, 160.0, 20_001))
        // once expired it does not come back
        assertNull(g.update(null, 170.0, 20_002))
    }

    @Test
    fun neverInventsALimit() {
        val h = SpeedLimitHold()
        assertNull(h.update(null, 0.0, 0))
        assertNull(h.update(null, 50.0, 1_000))
    }

    @Test
    fun reloadGapAfterRerouteIsBridgedEvenWhenProgressRestarts() {
        val h = SpeedLimitHold()
        h.update(70, 4_000.0, 0)
        h.routeChanged() // progress now counts on the new line, from near 0
        assertEquals(70, h.update(null, 10.0, 1_000))
        assertEquals(70, h.update(null, 200.0, 8_000))
        assertNull(h.update(null, 400.0, 12_000))
    }

    @Test
    fun resetForgetsTheLimit() {
        val h = SpeedLimitHold()
        h.update(50, 0.0, 0)
        h.reset()
        assertNull(h.update(null, 10.0, 100))
    }

    @Test
    fun offRouteBlanksTheSignOnlyAfterFiveSeconds() {
        val h = SpeedLimitHold()
        h.update(80, 500.0, 0)
        assertEquals(80, h.update(null, 520.0, 3_000, offRoute = true))
        assertEquals(80, h.update(80, 540.0, 4_000)) // back on the route
        val g = SpeedLimitHold()
        g.update(80, 500.0, 0)
        assertEquals(80, g.update(null, 520.0, 3_000, offRoute = true))
        assertNull(g.update(null, 560.0, 8_000, offRoute = true))
    }

    @Test
    fun lastSegmentLimitHoldsBeyondTheMatchedPathEnd() {
        val s = listOf(SpeedLimitSegment(0.0, 1000.0, 50))
        assertNull(SpeedLimits.limitAt(s, 1100.0))
        assertEquals(50, SpeedLimits.limitAt(s, 1100.0, SpeedLimitHold.TAIL_METERS))
        assertNull(SpeedLimits.limitAt(s, 1400.0, SpeedLimitHold.TAIL_METERS))
    }

    @Test
    fun parseKeepsTheUnlimitedMarkAndNoImplicitLimit() {
        val json = """{"units":"kilometers","edges":[
            {"length":1.0,"road_class":"motorway","speed_limit":"unlimited"},
            {"length":0.5,"road_class":"secondary"},
            {"length":0.5,"road_class":"motorway","speed_limit":120}]}"""
        val s = SpeedLimits.parse(json)
        assertEquals(3, s.size)
        assertTrue(s[0].unlimited)
        assertNull(s[0].limitKmh)
        assertFalse(s[1].unlimited)
        assertNull(s[1].limitKmh) // a bare road class gives no 50 or 100
        assertEquals(120, s[2].limitKmh)
    }

    @Test
    fun meantUnlimitedClearsTheHeldLimit() {
        val h = SpeedLimitHold()
        assertEquals(120, h.update(120, 0.0, 0L))
        assertNull(h.update(null, 50.0, 1_000L, noLimitMeant = true))
        assertNull(h.update(null, 60.0, 2_000L)) // not resurrected
        val segs = listOf(SpeedLimitSegment(0.0, 100.0, null, unlimited = true))
        assertEquals(true, SpeedLimits.unlimitedAt(segs, 50.0))
        assertEquals(false, SpeedLimits.unlimitedAt(segs, 150.0))
    }
}
