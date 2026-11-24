package com.smsoft.carnavigationhelper.nav

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class FollowCameraTest {
    private fun machine() = FollowStateMachine(returnDelayMs = 8_000L)

    @Test fun notNavigatingNeverDrivesOrShowsRecenter() {
        val m = machine()
        m.userGesture(0)
        assertFalse(m.drivesCamera)
        assertFalse(m.showRecenter)
        assertEquals(FollowState.Following, m.state)
    }

    @Test fun navigationStartFollows() {
        val m = machine()
        m.navigationStarted()
        assertTrue(m.drivesCamera)
        assertFalse(m.showRecenter)
        assertEquals(FollowState.Following, m.state)
    }

    @Test fun userGesturePausesFollowingAndShowsRecenter() {
        val m = machine()
        m.navigationStarted()
        m.userGesture(1_000)
        assertEquals(FollowState.UserPanned(1_000), m.state)
        assertFalse(m.drivesCamera)
        assertTrue(m.showRecenter)
    }

    @Test fun returnsAfterEightSeconds() {
        val m = machine()
        m.navigationStarted()
        m.userGesture(1_000)
        m.tick(8_999)
        assertTrue(m.state is FollowState.UserPanned)
        m.tick(9_000)
        assertEquals(FollowState.Returning, m.state)
        assertTrue(m.drivesCamera)
        assertFalse(m.showRecenter)
        m.cameraDriven()
        assertEquals(FollowState.Following, m.state)
    }

    @Test fun anotherGestureRestartsTheWait() {
        val m = machine()
        m.navigationStarted()
        m.userGesture(0)
        m.userGesture(6_000)
        m.tick(9_000)
        assertTrue(m.state is FollowState.UserPanned)
        m.tick(14_000)
        assertEquals(FollowState.Returning, m.state)
    }

    @Test fun gestureWhileReturningPausesAgain() {
        val m = machine()
        m.navigationStarted()
        m.userGesture(0)
        m.tick(8_000)
        m.userGesture(8_100)
        assertEquals(FollowState.UserPanned(8_100), m.state)
    }

    @Test fun recenterButtonReturnsAtOnce() {
        val m = machine()
        m.navigationStarted()
        m.userGesture(0)
        m.recenterPressed()
        assertEquals(FollowState.Returning, m.state)
        assertTrue(m.drivesCamera)
    }

    @Test fun zoomButtonKeepsFollowing() {
        val m = machine()
        m.navigationStarted()
        m.zoomButton()
        assertEquals(FollowState.Following, m.state)
        m.userGesture(5)
        m.zoomButton()
        assertEquals(FollowState.UserPanned(5), m.state)
    }

    @Test fun stopResetsAndStartFollowsAgain() {
        val m = machine()
        m.navigationStarted()
        m.userGesture(0)
        m.navigationStopped()
        assertFalse(m.navigating)
        assertEquals(FollowState.Following, m.state)
        m.navigationStarted()
        assertTrue(m.drivesCamera)
    }

    @Test fun tickWithoutPauseDoesNothing() {
        val m = machine()
        m.navigationStarted()
        m.tick(100_000)
        assertEquals(FollowState.Following, m.state)
    }

    @Test fun moveAtMostOncePerSecond() {
        assertTrue(FollowCamera.moveDue(null, 5))
        assertFalse(FollowCamera.moveDue(1_000, 1_999))
        assertTrue(FollowCamera.moveDue(1_000, 2_000))
    }

    @Test fun gpsBearingValidity() {
        assertEquals(90.0, FollowCamera.validBearing(90f, 10f)!!, 1e-6)
        assertEquals(90.0, FollowCamera.validBearing(90f, null)!!, 1e-6)
        assertEquals(0.0, FollowCamera.validBearing(360f, 10f)!!, 1e-6)
        assertNull(FollowCamera.validBearing(null, 10f))
        assertNull(FollowCamera.validBearing(Float.NaN, 10f))
        assertNull(FollowCamera.validBearing(-1f, 10f))
        assertNull(FollowCamera.validBearing(400f, 10f))
        assertNull(FollowCamera.validBearing(90f, 0.2f)) // standing: noise
    }

    // A route that runs east for about 1 km, then north for about 1 km
    private val shape = listOf(RoutePoint(48.0, 11.0), RoutePoint(48.0, 11.0135), RoutePoint(48.009, 11.0135))
    private val rps = RouteProgressShape(shape)

    @Test fun bearingBetweenCompassPoints() {
        val o = RoutePoint(48.0, 11.0)
        assertEquals(0.0, FollowCamera.bearingBetween(o, RoutePoint(48.1, 11.0)), 0.01)
        assertEquals(90.0, FollowCamera.bearingBetween(o, RoutePoint(48.0, 11.1)), 0.1)
        assertEquals(180.0, FollowCamera.bearingBetween(o, RoutePoint(47.9, 11.0)), 0.01)
        assertEquals(270.0, FollowCamera.bearingBetween(o, RoutePoint(48.0, 10.9)), 0.1)
    }

    @Test fun routeBearingFollowsTheSegmentAhead() {
        assertEquals(90.0, rps.bearingAt(100.0, 30.0)!!, 1.0)
        assertEquals(0.0, rps.bearingAt(rps.totalMeters - 200.0, 30.0)!!, 1.0)
    }

    @Test fun routeBearingAtTheEndUsesTheLastSegment() {
        assertEquals(0.0, rps.bearingAt(rps.totalMeters, 30.0)!!, 1.0)
        assertEquals(0.0, rps.bearingAt(rps.totalMeters + 500.0, 30.0)!!, 1.0)
    }

    @Test fun routeBearingNullForEmptyShape() {
        assertNull(RouteProgressShape(emptyList()).bearingAt(0.0, 30.0))
        assertNull(RouteProgressShape(listOf(RoutePoint(1.0, 1.0))).bearingAt(0.0, 30.0))
    }

    @Test fun gpsBearingBeatsRouteBearing() {
        assertEquals(200.0, FollowCamera.bearing(200f, 10f, rps, 100.0)!!, 1e-6)
    }

    @Test fun routeBearingWhenGpsHasNone() {
        val b = FollowCamera.bearing(null, 10f, rps, 100.0)
        assertNotNull(b)
        assertEquals(90.0, b!!, 1.0)
        assertEquals(90.0, FollowCamera.bearing(123f, 0.1f, rps, 100.0)!!, 1.0)
    }

    @Test fun noBearingWithoutShape() {
        assertNull(FollowCamera.bearing(null, null, null, 0.0))
    }

    @Test fun pointAtClamps() {
        assertEquals(shape.first(), rps.pointAt(-5.0))
        assertEquals(shape.last(), rps.pointAt(1e9))
        val mid = rps.pointAt(rps.totalMeters / 2)!!
        assertTrue(mid.lat in 48.0..48.009)
    }

    @Test fun followZoomUsesSpeedAndManualOffset() {
        assertEquals(NavUiLogic.zoomForSpeed(null), NavUiLogic.followZoom(null, 0.0), 1e-9)
        assertEquals(17.5, NavUiLogic.followZoom(0, 0.0), 1e-9)
        assertEquals(18.5, NavUiLogic.followZoom(0, 1.0), 1e-9)
        assertEquals(NavUiLogic.MAP_ZOOM_MAX, NavUiLogic.followZoom(0, 10.0), 1e-9)
        assertEquals(NavUiLogic.MAP_ZOOM_MIN, NavUiLogic.followZoom(130, -50.0), 1e-9)
        assertEquals(15.0, NavUiLogic.followZoom(130, 0.0), 1e-9)
    }

    @Test fun zoomButtonStepBecomesOffset() {
        val speedZoom = NavUiLogic.zoomForSpeed(0)
        val offset = NavUiLogic.manualOffsetAfterStep(17.5, 1, speedZoom)
        assertEquals(1.0, offset, 1e-9)
        assertEquals(18.5, NavUiLogic.followZoom(0, offset), 1e-9)
        assertEquals(-1.0, NavUiLogic.manualOffsetAfterStep(17.5, -1, speedZoom), 1e-9)
    }
}
