package com.smsoft.carnavigationhelper.nav

import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class NavUiLogicTest {
    @Test
    fun remainingTimeText() {
        assertEquals("0 min", NavUiLogic.remainingTimeText(0.0))
        assertEquals("1 min", NavUiLogic.remainingTimeText(5.0))
        assertEquals("1 min", NavUiLogic.remainingTimeText(60.0))
        assertEquals("2 min", NavUiLogic.remainingTimeText(61.0))
        assertEquals("42 min", NavUiLogic.remainingTimeText(41 * 60.0 + 20))
        assertEquals("59 min", NavUiLogic.remainingTimeText(59 * 60.0))
        assertEquals("1 h 00 min", NavUiLogic.remainingTimeText(3600.0))
        assertEquals("1 h 05 min", NavUiLogic.remainingTimeText(3600.0 + 5 * 60))
        assertEquals("12 h 30 min", NavUiLogic.remainingTimeText(12.5 * 3600))
    }

    @Test
    fun arrivalClockAddsTheTimeLeft() {
        val f = SimpleDateFormat("HH:mm", Locale.US).apply { timeZone = TimeZone.getTimeZone("UTC") }
        assertEquals("10:42", NavUiLogic.arrivalClock(10L * 3600_000, 42 * 60.0, f))
    }

    @Test
    fun speedRounding() {
        assertNull(NavUiLogic.speedKmh(null))
        assertNull(NavUiLogic.speedKmh(-1f))
        assertNull(NavUiLogic.speedKmh(Float.NaN))
        assertEquals(0, NavUiLogic.speedKmh(0f))
        assertEquals(0, NavUiLogic.speedKmh(0.2f))
        assertEquals(1, NavUiLogic.speedKmh(0.3f))
        assertEquals(50, NavUiLogic.speedKmh(13.9f))
        assertEquals(130, NavUiLogic.speedKmh(36.1f))
    }

    @Test
    fun speedStateNeedsAKnownLimit() {
        assertEquals(NavUiLogic.SpeedState.NORMAL, NavUiLogic.speedState(200, null))
        assertEquals(NavUiLogic.SpeedState.NORMAL, NavUiLogic.speedState(null, 50))
        assertEquals(NavUiLogic.SpeedState.NORMAL, NavUiLogic.speedState(50, 50))
        assertEquals(NavUiLogic.SpeedState.WARN, NavUiLogic.speedState(55, 50))
        assertEquals(NavUiLogic.SpeedState.OVER, NavUiLogic.speedState(56, 50))
    }

    @Test
    fun zoomFollowsTheSpeed() {
        assertEquals(17.5, NavUiLogic.zoomForSpeed(0), 1e-9)
        assertEquals(17.5, NavUiLogic.zoomForSpeed(null), 1e-9)
        assertEquals(15.0, NavUiLogic.zoomForSpeed(130), 1e-9)
        assertEquals(15.0, NavUiLogic.zoomForSpeed(250), 1e-9)
        assertEquals(16.25, NavUiLogic.zoomForSpeed(65), 1e-9)
        var prev = Double.MAX_VALUE
        for (v in 0..140 step 10) {
            val z = NavUiLogic.zoomForSpeed(v)
            assertTrue(z <= prev)
            prev = z
        }
    }

    @Test
    fun zoomAnimationOnlyForRealChanges() {
        assertTrue(NavUiLogic.zoomChangeWorthIt(null, 16.0))
        assertFalse(NavUiLogic.zoomChangeWorthIt(16.0, 16.1))
        assertTrue(NavUiLogic.zoomChangeWorthIt(16.0, 16.3))
    }

    @Test
    fun routeRedrawIsThrottled() {
        assertTrue(NavUiLogic.routeRedrawDue(null, 0.0, 0L, 0L))
        assertFalse(NavUiLogic.routeRedrawDue(0.0, 30.0, 1000L, 1500L))
        assertFalse(NavUiLogic.routeRedrawDue(0.0, 2.0, 1000L, 3000L))
        assertTrue(NavUiLogic.routeRedrawDue(0.0, 30.0, 1000L, 3000L))
    }

    @Test
    fun roadEventInsideTheWorksShowsWhatIsLeft() {
        // works from 1000 m to 4000 m
        assertEquals(NavUiLogic.RoadEventStatus.Ahead(600.0), NavUiLogic.roadEventStatus(1000.0, 4000.0, 400.0))
        assertEquals(NavUiLogic.RoadEventStatus.Inside(2500.0), NavUiLogic.roadEventStatus(1000.0, 4000.0, 1500.0))
        assertEquals(NavUiLogic.RoadEventStatus.Inside(0.0), NavUiLogic.roadEventStatus(1000.0, 4000.0, 4000.0))
        // a point event is never "inside"
        assertEquals(NavUiLogic.RoadEventStatus.Ahead(0.0), NavUiLogic.roadEventStatus(1000.0, 1000.0, 1000.0))
        assertEquals(NavUiLogic.RoadEventStatus.Ahead(0.0), NavUiLogic.roadEventStatus(1000.0, 1000.0, 1100.0))
    }

    @Test
    fun volumeZeroCountsAsMuted() {
        assertFalse(NavUiLogic.voiceMuted(false, 100))
        assertFalse(NavUiLogic.voiceMuted(false, 10))
        assertTrue(NavUiLogic.voiceMuted(false, 0))
        assertTrue(NavUiLogic.voiceMuted(true, 80))
    }

    @Test
    fun theMapStartsAtTheClosestZoomOnTheOwnPosition() {
        assertEquals(NavUiLogic.MAP_ZOOM_MAX, NavUiLogic.IDLE_ZOOM, 0.0)
        assertEquals(19.0, NavUiLogic.IDLE_ZOOM, 0.0)
    }
}
