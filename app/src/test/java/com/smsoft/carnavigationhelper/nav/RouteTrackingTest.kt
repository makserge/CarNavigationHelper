package com.smsoft.carnavigationhelper.nav

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RouteTrackingTest {
    // North along lon 11.0 from 49.0: 21 points, about 111 m apart
    private val shape = (0..20).map { RoutePoint(49.0 + it * 0.001, 11.0) }
    private val geometry = RouteGeometry(shape)
    private val route = Route(
        shape,
        listOf(
            Maneuver(1, "Drive", "Drive", null, emptyList(), 2220.0, 160.0, 0, 20),
            Maneuver(4, "Arrive", "Arrive", null, emptyList(), 0.0, 0.0, 20, 20),
        ),
        2220.0, 160.0,
    )

    private fun fix(lat: Double, lon: Double = 11.0, acc: Float? = 5f, speed: Float? = 10f, t: Long = 0) =
        LocationFix(RoutePoint(lat, lon), speed, t, acc, null)

    // 1 degree of longitude at 49 degrees is about 73 km
    private fun lonOffsetM(m: Double) = m / (111_320.0 * Math.cos(Math.toRadians(49.0)))

    @Test
    fun geometryPointAndBearing() {
        assertEquals(2220.0, geometry.totalMeters, 5.0)
        val p = geometry.pointAt(555.0)!!
        assertEquals(49.005, p.lat, 0.0001)
        assertEquals(11.0, p.lon, 1e-9)
        assertEquals(0.0, geometry.bearingAt(555.0)!!, 0.5)
        // clamped to the ends
        assertEquals(49.0, geometry.pointAt(-10.0)!!.lat, 1e-9)
        assertEquals(49.02, geometry.pointAt(99_999.0)!!.lat, 1e-9)
    }

    @Test
    fun arrowIsPutOnTheRouteAndPointsAlongIt() {
        val s = NavigationSession(route)
        val raw = fix(49.004, 11.0 + lonOffsetM(30.0))
        val nav = s.update(raw.point, 10f, 1000)
        val shown = RouteArrow.display(geometry, nav, raw)
        assertEquals(11.0, shown.point.lon, 1e-9)
        assertEquals(0.0, shown.bearingDeg!!.toDouble(), 0.5)
        assertEquals(49.004, shown.point.lat, 0.0002)
    }

    @Test
    fun farFixPoorFixAndOffRouteAreShownRaw() {
        val s = NavigationSession(route)
        val far = fix(49.004, 11.0 + lonOffsetM(60.0))
        val navFar = s.update(far.point, 10f, 1000)
        assertEquals(far, RouteArrow.display(geometry, navFar, far))
        val poor = fix(49.005, 11.0 + lonOffsetM(5.0), acc = 80f)
        val navPoor = s.update(poor.point, 10f, 2000)
        assertEquals(poor, RouteArrow.display(geometry, navPoor, poor))
        val off = fix(49.006, 11.0 + lonOffsetM(300.0))
        val navOff = s.update(off.point, 10f, 3000)
        assertTrue(navOff.offRoute)
        assertEquals(off, RouteArrow.display(geometry, navOff, off))
    }

    @Test
    fun arrowNeverMovesBackwardsAlongTheRoute() {
        val s = NavigationSession(route)
        var last = -1.0
        // GPS noise along the road: the fixes jitter by 15 m forward and backward
        val lats = listOf(49.004, 49.0039, 49.0041, 49.00385, 49.0042, 49.0041, 49.0043)
        for ((i, lat) in lats.withIndex()) {
            val raw = fix(lat, 11.0 + lonOffsetM(8.0))
            val nav = s.update(raw.point, 10f, 1000L * (i + 1))
            val shown = RouteArrow.display(geometry, nav, raw)
            assertTrue("step $i: ${shown.point.lat} < $last", shown.point.lat >= last - 1e-12)
            last = shown.point.lat
        }
    }

    @Test
    fun rerouteDistanceIsOneHundredMeters() {
        assertEquals(100.0, REROUTE_DISTANCE_M, 0.0)
        val s = NavigationSession(route)
        assertFalse(s.update(RoutePoint(49.005, 11.0 + lonOffsetM(99.0)), 10f, 1000).offRoute)
        val s2 = NavigationSession(route)
        assertTrue(s2.update(RoutePoint(49.005, 11.0 + lonOffsetM(101.0)), 10f, 1000).offRoute)
    }

    @Test
    fun assumeMovesForwardWithoutOffRoute() {
        val s = NavigationSession(route)
        s.update(RoutePoint(49.004, 11.0), 10f, 1000)
        val a = s.assume(700.0)
        assertEquals(700.0, a.progressMeters, 0.001)
        assertFalse(a.offRoute)
        assertFalse(a.needsReroute)
        // never backwards, never into the arrival zone
        assertEquals(700.0, s.assume(100.0).progressMeters, 0.001)
        assertFalse(s.assume(99_999.0).arrived)
    }

    @Test
    fun tunnelIsOnlyAfterTheSilenceAndFollowsTheLastSpeed() {
        val g = TunnelGuard()
        val nav = NavigationSession(route).update(RoutePoint(49.004, 11.0), 10f, 1000)
        g.onReliableFix(fix(49.004, t = 1000), 1000, nav)
        assertNull(g.deadReckon(4000, 2220.0))
        val e = g.deadReckon(11_000, 2220.0)!!
        assertEquals(nav.progressMeters + 100.0, e.progressMeters, 0.01)
        assertTrue(g.inTunnel)
        assertEquals(nav.progressMeters, g.resumeProgress(12_000)!!, 0.01)
    }

    @Test
    fun deadReckoningIsCapped() {
        val g = TunnelGuard(TunnelGuard.Config(maxDeadReckonM = 500.0, maxOutageMs = 120_000L))
        val nav = NavigationSession(route).update(RoutePoint(49.001, 11.0), 10f, 1000)
        g.onReliableFix(fix(49.001, t = 1000), 1000, nav)
        // by distance
        assertEquals(nav.progressMeters + 500.0, g.deadReckon(60_000, 2220.0)!!.progressMeters, 0.01)
        assertFalse(g.outageOverCap(60_000))
        // by time: nothing is added after the cap, and the cap is reported
        assertEquals(nav.progressMeters + 500.0, g.deadReckon(500_000, 2220.0)!!.progressMeters, 0.01)
        assertTrue(g.outageOverCap(500_000))
        // the end of the route is left for a real fix
        val g2 = TunnelGuard()
        g2.onReliableFix(fix(49.019, t = 1000), 1000, NavigationSession(route).update(RoutePoint(49.019, 11.0), 10f, 1000))
        assertTrue(g2.deadReckon(60_000, 2220.0)!!.progressMeters <= 2220.0 - 60.0 + 0.001)
    }

    @Test
    fun noTunnelWithoutAReliableFixOnTheRoute() {
        val g = TunnelGuard()
        assertNull(g.deadReckon(100_000, 2220.0))
        val off = NavigationSession(route).update(RoutePoint(49.005, 11.01), 10f, 1000)
        g.onReliableFix(fix(49.005, 11.01, t = 1000), 1000, off)
        assertNull(g.deadReckon(100_000, 2220.0))
        assertTrue(TunnelGuard().isReliable(fix(49.0)))
        assertFalse(TunnelGuard().isReliable(fix(49.0, acc = 120f)))
        assertNotNull(Earcon.ding())
    }

    @Test
    fun earconIsShortAndQuiet() {
        val d = Earcon.ding()
        assertTrue(d.durationMs in 200..800)
        assertTrue(d.samples.all { Math.abs(it) <= 0.5f })
    }
}
