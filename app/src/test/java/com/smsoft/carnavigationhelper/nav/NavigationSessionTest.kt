package com.smsoft.carnavigationhelper.nav

import java.util.Random
import kotlin.math.cos
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class NavigationSessionTest {

    private val lat0 = 50.0
    private val lon0 = 8.0
    private val mPerDeg = 6_371_000.0 * Math.PI / 180.0

    /** A point [x] meters east and [y] meters north of the origin. */
    private fun pt(x: Double, y: Double) =
        RoutePoint(lat0 + y / mPerDeg, lon0 + x / (mPerDeg * cos(Math.toRadians(lat0))))

    /** Polyline through [corners] with a point about every [step] meters. Returns the shape and the corner indexes. */
    private fun densify(corners: List<Pair<Double, Double>>, step: Double = 10.0): Pair<List<RoutePoint>, List<Int>> {
        val shape = ArrayList<RoutePoint>()
        val cornerIdx = ArrayList<Int>()
        shape.add(pt(corners[0].first, corners[0].second))
        cornerIdx.add(0)
        for (c in 1 until corners.size) {
            val (x0, y0) = corners[c - 1]
            val (x1, y1) = corners[c]
            val len = Math.hypot(x1 - x0, y1 - y0)
            val n = Math.max(1, Math.round(len / step).toInt())
            for (i in 1..n) shape.add(pt(x0 + (x1 - x0) * i / n, y0 + (y1 - y0) * i / n))
            cornerIdx.add(shape.size - 1)
        }
        return shape to cornerIdx
    }

    /** Route at 10 m/s with a maneuver at every corner: depart, turns, arrive. */
    private fun route(corners: List<Pair<Double, Double>>, step: Double = 10.0): Route {
        val (shape, idx) = densify(corners, step)
        val maneuvers = ArrayList<Maneuver>()
        var total = 0.0
        for (k in idx.indices) {
            val begin = idx[k]
            val end = if (k + 1 < idx.size) idx[k + 1] else begin
            var len = 0.0
            for (i in begin until end) len += shape[i].distanceTo(shape[i + 1])
            total += len
            maneuvers.add(Maneuver(if (k == idx.size - 1) 4 else 10, "m$k", null, null, emptyList(), len, len / 10.0, begin, end))
        }
        return Route(shape, maneuvers, total, total / 10.0)
    }

    private fun straight(length: Double = 2000.0) = route(listOf(0.0 to 0.0, length to 0.0))

    private fun session(r: Route, config: NavigationSession.Config = NavigationSession.Config()) = NavigationSession(r, config)

    private fun NavigationSession.at(x: Double, y: Double, t: Long, speed: Float? = 10f) = update(pt(x, y), speed, t)

    @Test
    fun straightRoute() {
        val r = straight()
        val s = session(r)
        val total = r.distanceMeters
        val st0 = s.at(0.0, 0.0, 0)
        assertEquals(0.0, st0.progressMeters, 0.5)
        assertEquals(1, st0.maneuverIndex)
        assertEquals(total, st0.distanceToManeuverMeters, 1.0)
        assertEquals(r.durationSeconds, st0.timeRemainingSeconds, 0.5)

        val st = s.at(500.0, 3.0, 1000)
        assertEquals(500.0, st.progressMeters, 1.0)
        assertEquals(total - 500.0, st.distanceRemainingMeters, 1.0)
        assertEquals(1, st.maneuverIndex)
        assertEquals(total - 500.0, st.distanceToManeuverMeters, 1.0)
        assertEquals(3.0, st.distanceFromRouteMeters, 0.3)
        assertEquals((total - 500.0) / 10.0, st.timeRemainingSeconds, 1.0)
        assertFalse(st.offRoute)
        assertFalse(st.needsReroute)
        assertFalse(st.arrived)
    }

    @Test
    fun rightAngleTurn() {
        val r = route(listOf(0.0 to 0.0, 1000.0 to 0.0, 1000.0 to -1000.0))
        val s = session(r)
        var t = 0L
        var st = s.at(0.0, 0.0, t)
        assertEquals(1, st.maneuverIndex)
        for (x in 100..900 step 100) {
            t += 1000
            st = s.at(x.toDouble(), 0.0, t)
            assertEquals(1, st.maneuverIndex)
            assertEquals(1000.0 - x, st.distanceToManeuverMeters, 1.5)
        }
        // Just before the corner
        st = s.at(990.0, 0.0, t + 1000)
        assertEquals(1, st.maneuverIndex)
        assertEquals(10.0, st.distanceToManeuverMeters, 1.5)
        // Just after the corner: the next maneuver is the arrival
        st = s.at(1000.0, -20.0, t + 2000)
        assertEquals(2, st.maneuverIndex)
        assertEquals(980.0, st.distanceToManeuverMeters, 1.5)
        assertEquals(1020.0, st.progressMeters, 1.5)
        assertEquals(980.0, st.distanceRemainingMeters, 1.5)
        assertEquals(98.0, st.timeRemainingSeconds, 1.0)
        assertFalse(st.offRoute)
        // Cutting the corner by about 14 m stays on route
        val cut = session(r)
        cut.at(900.0, 0.0, 0)
        val c = cut.at(990.0, -10.0, 1000)
        assertTrue(c.distanceFromRouteMeters < 40.0)
        assertFalse(c.offRoute)
    }

    @Test
    fun jitterDoesNotTriggerReroute() {
        val s = session(straight(3000.0))
        val rnd = Random(42)
        var last = 0.0
        for (i in 0..250) {
            val x = i * 10.0
            val dx = (rnd.nextDouble() * 2 - 1) * 10.0
            val dy = (rnd.nextDouble() * 2 - 1) * 10.0
            val st = s.at(x + dx, dy, i * 1000L)
            assertFalse("offRoute at $i", st.offRoute)
            assertFalse("needsReroute at $i", st.needsReroute)
            assertTrue("progress went back at $i", st.progressMeters >= last)
            assertEquals(x, st.progressMeters, 25.0)
            last = st.progressMeters
        }
    }

    @Test
    fun singleBadFixDoesNotTriggerReroute() {
        val s = session(straight())
        s.at(100.0, 0.0, 0)
        val bad = s.at(110.0, 300.0, 1000)
        assertTrue(bad.offRoute)
        assertFalse(bad.needsReroute)
        val ok = s.at(120.0, 0.0, 2000)
        assertFalse(ok.offRoute)
        assertEquals(120.0, ok.progressMeters, 1.5)
        // Counter was cleared: two more bad fixes are still not enough
        assertFalse(s.at(130.0, 300.0, 3000).needsReroute)
        assertFalse(s.at(140.0, 300.0, 4000).needsReroute)
    }

    @Test
    fun realOffRouteNeedsThreeUpdatesAndEightSeconds() {
        // Updates 1 s apart: the 8 s rule is the later one
        val s = session(straight())
        s.at(500.0, 0.0, 0)
        val results = (0..9).map { i -> s.at(520.0 + i * 10, 100.0, 1000L + i * 1000L) }
        assertTrue(results.all { it.offRoute })
        assertEquals(100.0, results[0].distanceFromRouteMeters, 1.0)
        // off since t=1000; 8 s are over at t=9000, which is index 8
        for (i in 0..7) assertFalse("early reroute at $i", results[i].needsReroute)
        assertTrue(results[8].needsReroute)
        assertTrue(results[9].needsReroute)
    }

    @Test
    fun rerouteNeedsThreeUpdatesWhenSlowUpdates() {
        // Updates 5 s apart: the count of 3 is the later one
        val s = session(straight())
        s.at(500.0, 0.0, 0)
        assertFalse(s.at(520.0, 100.0, 5_000).needsReroute)
        assertFalse(s.at(540.0, 100.0, 10_000).needsReroute)
        assertTrue(s.at(560.0, 100.0, 15_000).needsReroute)
    }

    @Test
    fun returnToRouteClearsOffRoute() {
        val s = session(straight())
        s.at(500.0, 0.0, 0)
        var st = s.at(520.0, 100.0, 1000)
        for (i in 2..10) st = s.at(500.0 + i * 20, 100.0, i * 1000L)
        assertTrue(st.needsReroute)
        st = s.at(720.0, 5.0, 11_000)
        assertFalse(st.offRoute)
        assertFalse(st.needsReroute)
        assertEquals(720.0, st.progressMeters, 1.5)
        // Off again starts the counting from scratch
        assertFalse(s.at(740.0, 100.0, 12_000).needsReroute)
    }

    @Test
    fun offRouteKeepsProgress() {
        val s = session(straight())
        s.at(800.0, 0.0, 0)
        val st = s.at(850.0, 200.0, 1000)
        assertTrue(st.offRoute)
        assertEquals(800.0, st.progressMeters, 1.5)
        assertEquals(1, st.maneuverIndex)
    }

    @Test
    fun arrival() {
        val r = straight()
        val s = session(r)
        s.at(1000.0, 0.0, 0)
        var st = s.at(1900.0, 0.0, 10_000)
        assertFalse(st.arrived)
        st = s.at(1960.0, 0.0, 11_000)
        assertFalse(st.arrived)
        assertEquals(40.0, st.distanceRemainingMeters, 1.5)
        st = s.at(1975.0, 5.0, 12_000)
        assertTrue(st.arrived)
        assertEquals(0.0, st.distanceRemainingMeters, 0.0)
        assertEquals(0.0, st.timeRemainingSeconds, 0.0)
        assertEquals(r.maneuvers.size - 1, st.maneuverIndex)
        assertEquals(0.0, st.distanceToManeuverMeters, 0.0)
        // Stays arrived, even when the position jumps away
        st = s.at(100.0, 500.0, 13_000)
        assertTrue(st.arrived)
        assertFalse(st.offRoute)
        assertFalse(st.needsReroute)
    }

    @Test
    fun arrivalByPointOffTheLine() {
        // 25 m beside the end point: on the route line it matches the end, within 30 m of the last point
        val s = session(straight())
        s.at(1950.0, 0.0, 0)
        assertTrue(s.at(2000.0, 25.0, 1000).arrived)
    }

    @Test
    fun roundTripDoesNotArriveAtStart() {
        val r = route(listOf(0.0 to 0.0, 1000.0 to 0.0, 1000.0 to 1000.0, 0.0 to 1000.0, 0.0 to 0.0))
        val s = session(r)
        assertFalse(s.at(0.0, 0.0, 0).arrived)
        assertFalse(s.at(500.0, 0.0, 1000).arrived)
    }

    @Test
    fun stoppedCarStaysPut() {
        val s = session(straight())
        s.at(600.0, 0.0, 0)
        val first = s.at(600.0, 0.0, 1000, 0f)
        val rnd = Random(7)
        for (i in 2..60) {
            val st = s.at(600.0 + (rnd.nextDouble() * 2 - 1) * 8, (rnd.nextDouble() * 2 - 1) * 8, i * 1000L, 0f)
            assertEquals(first.progressMeters, st.progressMeters, 0.0)
            assertEquals(first.distanceRemainingMeters, st.distanceRemainingMeters, 0.0)
            assertFalse(st.offRoute)
            assertFalse(st.needsReroute)
            assertFalse(st.arrived)
        }
        // And it moves on afterwards
        val moving = s.at(700.0, 0.0, 61_000, 10f)
        assertEquals(700.0, moving.progressMeters, 1.5)
    }

    @Test
    fun nullSpeedIsAccepted() {
        val s = session(straight())
        val st = s.update(pt(300.0, 0.0), null, 0)
        assertEquals(300.0, st.progressMeters, 1.0)
    }

    @Test
    fun positionBeforeStart() {
        val s = session(straight())
        var st = s.at(-100.0, 0.0, 0)
        assertEquals(0.0, st.progressMeters, 0.0)
        assertEquals(100.0, st.distanceFromRouteMeters, 1.0)
        assertTrue(st.offRoute)
        assertEquals(1, st.maneuverIndex)
        assertFalse(st.arrived)
        st = s.at(-20.0, 0.0, 1000)
        assertFalse(st.offRoute)
        assertEquals(0.0, st.progressMeters, 0.0)
        assertEquals(20.0, st.distanceFromRouteMeters, 1.0)
        st = s.at(30.0, 0.0, 2000)
        assertEquals(30.0, st.progressMeters, 1.0)
    }

    @Test
    fun neverGoesBackwards() {
        val s = session(straight())
        s.at(1000.0, 0.0, 0)
        // 10 m back is noise: progress stays
        var st = s.at(990.0, 0.0, 1000)
        assertEquals(1000.0, st.progressMeters, 1.0)
        // Far back on the line is not a match: the driver does not drive in reverse
        st = s.at(300.0, 0.0, 2000)
        assertTrue(st.progressMeters >= 999.0)
        assertTrue(st.offRoute)
    }

    @Test
    fun widensWindowAfterJump() {
        val cfg = NavigationSession.Config(searchForwardMeters = 100.0)
        val s = session(straight(5000.0), cfg)
        s.at(50.0, 0.0, 0)
        val st = s.at(3000.0, 0.0, 1000)
        assertFalse(st.offRoute)
        assertEquals(3000.0, st.progressMeters, 1.5)
    }

    @Test
    fun thresholdsAreConfigurable() {
        val cfg = NavigationSession.Config(offRouteDistanceMeters = 10.0, rerouteMinUpdates = 2, rerouteMinDurationMs = 0)
        val s = session(straight(), cfg)
        s.at(100.0, 0.0, 0)
        assertTrue(s.at(110.0, 15.0, 1000).offRoute)
        assertTrue(s.at(120.0, 15.0, 2000).needsReroute)
    }

    @Test
    fun timeRemainingScalesInsideManeuver() {
        // Two legs with different speeds: 1000 m in 50 s, then 1000 m in 200 s
        val (shape, idx) = densify(listOf(0.0 to 0.0, 1000.0 to 0.0, 2000.0 to 0.0))
        val ms = listOf(
            Maneuver(10, "a", null, null, emptyList(), 1000.0, 50.0, idx[0], idx[1]),
            Maneuver(10, "b", null, null, emptyList(), 1000.0, 200.0, idx[1], idx[2]),
            Maneuver(4, "end", null, null, emptyList(), 0.0, 0.0, idx[2], idx[2]),
        )
        val s = session(Route(shape, ms, 2000.0, 250.0))
        assertEquals(250.0, s.at(0.0, 0.0, 0).timeRemainingSeconds, 0.5)
        assertEquals(225.0, s.at(500.0, 0.0, 1000).timeRemainingSeconds, 0.5)
        assertEquals(100.0, s.at(1500.0, 0.0, 2000).timeRemainingSeconds, 0.5)
    }

    @Test
    fun routeWithoutManeuvers() {
        val (shape, _) = densify(listOf(0.0 to 0.0, 1000.0 to 0.0))
        val s = session(Route(shape, emptyList(), 1000.0, 100.0))
        val st = s.at(250.0, 0.0, 0)
        assertEquals(-1, st.maneuverIndex)
        assertEquals(75.0, st.timeRemainingSeconds, 0.5)
        assertEquals(st.distanceRemainingMeters, st.distanceToManeuverMeters, 0.0)
    }

    @Test
    fun veryLongRouteIsFast() {
        // 100000 points, 10 m apart: a route of 1000 km
        val n = 100_000
        val shape = List(n) { pt(it * 10.0, 0.0) }
        val r = Route(
            shape,
            listOf(
                Maneuver(10, "go", null, null, emptyList(), 0.0, 0.0, 0, 0),
                Maneuver(10, "turn", null, null, emptyList(), 0.0, 0.0, 50_000, 50_000),
                Maneuver(4, "end", null, null, emptyList(), 0.0, 0.0, n - 1, n - 1),
            ),
            (n - 1) * 10.0,
            (n - 1) * 1.0,
        )
        val s = session(r)
        val updates = 20_000
        // warm up the JIT
        repeat(500) { s.at(it * 25.0, 0.0, it * 1000L) }
        val s2 = session(r)
        val start = System.nanoTime()
        var st: NavState? = null
        for (i in 0 until updates) st = s2.at(i * 25.0, 5.0, i * 1000L)
        val avgMs = (System.nanoTime() - start) / 1e6 / updates
        assertTrue("average $avgMs ms per update", avgMs < 5.0)
        assertEquals((updates - 1) * 25.0, st!!.progressMeters, 2.0)
        assertEquals(1, s2.at(0.0, 0.0, 0).let { 1 }) // no exception on a position that is far behind
        // A jump to the far end of the route is found by widening the window
        val s3 = session(r)
        s3.at(0.0, 0.0, 0)
        val far = s3.at(900_000.0, 0.0, 1000)
        assertFalse(far.offRoute)
        assertEquals(900_000.0, far.progressMeters, 2.0)
        assertEquals(2, far.maneuverIndex)
    }

    @Test
    fun replaceRouteResets() {
        val s = session(straight())
        s.at(1000.0, 0.0, 0)
        for (i in 1..10) s.at(1000.0 + i * 10, 200.0, i * 1000L)
        assertTrue(s.at(1110.0, 200.0, 11_000).needsReroute)

        val newRoute = route(listOf(1100.0 to 200.0, 1100.0 to 1200.0))
        s.replaceRoute(newRoute)
        val st = s.at(1100.0, 200.0, 12_000)
        assertEquals(0.0, st.progressMeters, 1.0)
        assertFalse(st.offRoute)
        assertFalse(st.needsReroute)
        assertEquals(1000.0, st.distanceRemainingMeters, 1.5)
        assertEquals(1, st.maneuverIndex)
        // Off-route counters start from zero: one bad fix is not a reroute
        val bad = s.at(1500.0, 200.0, 13_000)
        assertTrue(bad.offRoute)
        assertFalse(bad.needsReroute)
    }

    @Test
    fun replaceRouteAfterArrivalStartsAgain() {
        val s = session(straight(500.0))
        assertTrue(s.at(500.0, 0.0, 0).arrived)
        s.replaceRoute(straight(1000.0))
        val st = s.at(100.0, 0.0, 1000)
        assertFalse(st.arrived)
        assertEquals(100.0, st.progressMeters, 1.0)
    }

    @Test
    fun hairpinThatPassesCloseDoesNotPullTheProgressForward() {
        // A complex junction: the route goes east, loops back 40 m north of itself and comes past the same place again.
        // A car 22 m off the first leg is only 18 m from the return leg, but the progress must stay on the first leg
        // (else the route line ahead of the car is cut away and the next maneuver is skipped).
        val r = route(listOf(0.0 to 0.0, 300.0 to 0.0, 300.0 to 40.0, 0.0 to 40.0, 0.0 to 400.0))
        val s = session(r)
        s.at(0.0, 0.0, 0)
        s.at(100.0, 1.0, 1000)
        val st = s.at(150.0, 22.0, 2000)
        assertEquals(150.0, st.progressMeters, 5.0)
        // later the car really drives the return leg (far from the first leg): the progress follows, fix by fix
        s.at(300.0, 20.0, 3000)
        s.at(250.0, 39.0, 4000)
        s.at(200.0, 39.0, 5000)
        val back = s.at(150.0, 39.0, 6000)
        assertEquals(300.0 + 40.0 + 150.0, back.progressMeters, 8.0)
    }
}
