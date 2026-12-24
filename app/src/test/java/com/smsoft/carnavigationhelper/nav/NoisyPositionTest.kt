package com.smsoft.carnavigationhelper.nav

import java.util.Random
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.hypot
import kotlin.math.sqrt
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The matching with the position quality seen in the car: about 37 m accuracy, one fix per second, an error that drifts
 * over many seconds. Each case is many seeded drives, so the rates are the same on every run.
 */
class NoisyPositionTest {

    private val mPerDeg = 6_371_000.0 * Math.PI / 180.0

    private fun pt(x: Double, y: Double) = RoutePoint(50.0 + y / mPerDeg, 8.0 + x / (mPerDeg * cos(Math.toRadians(50.0))))

    /** A path of straight pieces, with a point every 10 m when it is used as the route. */
    private class Path(vararg val corners: Pair<Double, Double>) {
        val cum = DoubleArray(corners.size).also {
            for (i in 1 until corners.size) {
                it[i] = it[i - 1] + hypot(corners[i].first - corners[i - 1].first, corners[i].second - corners[i - 1].second)
            }
        }
        val length get() = cum.last()

        private fun piece(d: Double) = (1 until corners.size - 1).firstOrNull { d < cum[it] } ?: (corners.size - 1)

        fun at(d: Double): Pair<Double, Double> {
            val i = piece(d)
            val f = ((d - cum[i - 1]) / (cum[i] - cum[i - 1])).coerceIn(0.0, 1.0)
            val (ax, ay) = corners[i - 1]
            val (bx, by) = corners[i]
            return ax + f * (bx - ax) to ay + f * (by - ay)
        }

        /** Clockwise from north. */
        fun bearing(d: Double): Double {
            val i = piece(d)
            val deg = Math.toDegrees(atan2(corners[i].first - corners[i - 1].first, corners[i].second - corners[i - 1].second))
            return (deg + 360.0) % 360.0
        }
    }

    private fun route(path: Path): Route {
        val shape = ArrayList<RoutePoint>()
        val begin = ArrayList<Int>()
        for (i in 1 until path.corners.size) {
            begin.add(shape.size)
            val len = path.cum[i] - path.cum[i - 1]
            val n = Math.round(len / 10.0).toInt().coerceAtLeast(1)
            for (k in 0 until n) path.at(path.cum[i - 1] + len * k / n).let { shape.add(pt(it.first, it.second)) }
        }
        begin.add(shape.size)
        path.corners.last().let { shape.add(pt(it.first, it.second)) }
        val maneuvers = begin.indices.map { k ->
            val len = if (k + 1 < path.cum.size) path.cum[k + 1] - path.cum[k] else 0.0
            Maneuver(if (k == begin.lastIndex) 4 else 10, "m$k", null, null, emptyList(), len, len / 10.0, begin[k], begin.getOrElse(k + 1) { begin[k] })
        }
        return Route(shape, maneuvers, path.length, path.length / 10.0)
    }

    /** What the receiver reports: position with a slowly drifting error, speed and direction (each may be missing). */
    private inner class Receiver(seed: Long, val accuracy: Double, val tau: Double, val speedKnown: Boolean, val bearingKnown: Boolean) {
        private val random = Random(seed)
        // The accuracy is the radius of 68 %: 1.515 sigma of one axis
        private val sigma = accuracy / 1.515
        private var ex = random.nextGaussian() * sigma
        private var ey = random.nextGaussian() * sigma
        private var t = 0L

        fun feed(session: NavigationSession, path: Path, d: Double, speed: Double): NavState {
            val a = exp(-1.0 / tau)
            val b = sqrt(1 - a * a) * sigma
            ex = a * ex + b * random.nextGaussian()
            ey = a * ey + b * random.nextGaussian()
            t += 1000
            val (x, y) = path.at(d)
            val v = (speed + random.nextGaussian() * 0.4 * (if (speed > 0) 1 else 0)).coerceAtLeast(0.0).toFloat()
            val brg = ((path.bearing(d) + random.nextGaussian() * 8 + 360) % 360).toFloat()
            return step(
                session, pt(x + ex, y + ey), v.takeIf { speedKnown }, t, accuracy.toFloat(),
                brg.takeIf { bearingKnown && speed > 0 },
            )
        }
    }

    private fun step(s: NavigationSession, p: RoutePoint, speed: Float?, t: Long, accuracy: Float, bearing: Float?): NavState =
        s.update(p, speed, t, accuracy, bearing)

    private val corner = Path(0.0 to 0.0, 1000.0 to 0.0, 1000.0 to -1500.0)

    /** Share of the drives for which [bad] is true. */
    private fun rate(runs: Int = RUNS, bad: (Long) -> Boolean): Double = (1..runs).count { bad(it.toLong()) } / runs.toDouble()

    // Drives up to 50 m before the turn, waits there for a minute
    private fun passedWhileWaiting(speedKnown: Boolean, tau: Double) = rate { seed ->
        val s = NavigationSession(route(corner))
        val r = Receiver(seed, 37.0, tau, speedKnown, bearingKnown = speedKnown)
        var passed = false
        var d = 0.0
        while (d < 950.0) {
            passed = r.feed(s, corner, d, 10.0).maneuverIndex > 1 || passed
            d += 10.0
        }
        repeat(60) { passed = r.feed(s, corner, 950.0, 0.0).maneuverIndex > 1 || passed }
        passed
    }

    // Five minutes in town exactly on the route, with turns and stops
    private val town = Path(
        0.0 to 0.0, 500.0 to 0.0, 500.0 to 400.0, 1100.0 to 400.0, 1100.0 to -200.0, 1900.0 to -200.0, 1900.0 to 600.0, 3000.0 to 600.0,
    )

    private fun falseReroutes(speedKnown: Boolean, bearingKnown: Boolean, tau: Double) = rate { seed ->
        val s = NavigationSession(route(town))
        val r = Receiver(seed, 37.0, tau, speedKnown, bearingKnown)
        var d = 0.0
        var reroute = false
        for (i in 0 until 300) {
            val v = if (i % 60 >= 45) 0.0 else 10.0
            reroute = r.feed(s, town, d, v).needsReroute || reroute
            d += v
        }
        reroute
    }

    /** Sorted seconds from leaving the route at [leaveAt] until a new route is asked for (999: not within two minutes). */
    private fun detection(driven: Path, leaveAt: Double, speed: Double, speedKnown: Boolean, bearingKnown: Boolean, tau: Double = 12.0, accuracy: Double = 37.0): List<Int> =
        (1..RUNS).map { seed ->
            // The times below are for the noise handling with a 40 m limit; the app's REROUTE_DISTANCE_M (100 m) adds its own delay
            val s = NavigationSession(route(corner), NavigationSession.Config(offRouteDistanceMeters = 40.0))
            val r = Receiver(seed.toLong(), accuracy, tau, speedKnown, bearingKnown)
            var d = leaveAt - 400.0
            // The route is entered in the middle: some fixes to find it
            repeat(5) { r.feed(s, driven, d, 0.0) }
            while (d < leaveAt) { r.feed(s, driven, d, speed); d += speed }
            (1..120).firstOrNull { val st = r.feed(s, driven, d, speed); d += speed; st.needsReroute } ?: 999
        }.sorted()

    private val missedTurn = Path(0.0 to 0.0, 3000.0 to 0.0)
    private val sideRoad = Path(0.0 to 0.0, 600.0 to 0.0, 600.0 to 2500.0)
    private val uTurn = Path(0.0 to 0.0, 700.0 to 0.0, 700.0 to 8.0, -2000.0 to 8.0)
    private val fork = Path(0.0 to 0.0, 500.0 to 0.0, 2500.0 to 1000.0)

    private fun check(name: String, value: Double, max: Double) {
        println("RATE $name = $value (max $max)")
        assertTrue("$name: $value > $max", value <= max)
    }

    private fun checkDetection(name: String, seconds: List<Int>, median: Int, p95: Int) {
        val m = seconds[seconds.size / 2]
        val p = seconds[seconds.size * 95 / 100]
        println("RATE $name median=$m p95=$p max=${seconds.last()}")
        assertTrue("$name: median $m, 95 % $p", m <= median && p <= p95)
        assertTrue("$name: missed", seconds.last() < 999)
    }

    // Before the change: 0.55 with a speed and 0.59 without
    @Test
    fun turnIsNotPassedWhileWaitingBeforeIt() {
        for (tau in listOf(1.0, 12.0, 30.0)) {
            check("passed early, speed, tau $tau", passedWhileWaiting(true, tau), 0.06)
            check("passed early, no speed, tau $tau", passedWhileWaiting(false, tau), 0.10)
        }
    }

    // Before the change: 0.49 to 0.57
    @Test
    fun noRerouteOnTheRoute() {
        for (tau in listOf(1.0, 12.0, 30.0)) {
            check("reroute, all, tau $tau", falseReroutes(true, true, tau), 0.02)
            check("reroute, no bearing, tau $tau", falseReroutes(true, false, tau), 0.02)
            check("reroute, no speed, tau $tau", falseReroutes(false, false, tau), 0.02)
        }
    }

    @Test
    fun wrongTurnsAreStillNoticed() {
        for ((sp, br) in listOf(true to true, true to false, false to false)) {
            val known = "speed $sp bearing $br"
            checkDetection("missed turn, $known", detection(missedTurn, 1000.0, 10.0, sp, br), 18, 23)
            checkDetection("side road, $known", detection(sideRoad, 600.0, 10.0, sp, br), 18, 23)
            checkDetection("u-turn, $known", detection(uTurn, 700.0, 10.0, sp, br), if (sp) 20 else 30, if (sp) 25 else 36)
            checkDetection("fork, $known", detection(fork, 500.0, 10.0, sp, br), 28, 35)
        }
    }

    // The driven turn has to be passed soon after it, and the estimate has to stay near the car
    @Test
    fun drivenTurnsArePassedInTime() {
        for (speedKnown in listOf(true, false)) {
            val delays = ArrayList<Int>()
            val errors = ArrayList<Double>()
            for (seed in 1..RUNS) {
                val s = NavigationSession(route(corner))
                val r = Receiver(seed.toLong(), 37.0, 12.0, speedKnown, speedKnown)
                var d = 0.0
                var at = 999
                while (d < 1800.0) {
                    val st = r.feed(s, corner, d, 10.0)
                    if (st.maneuverIndex > 1 && at == 999) at = ((d - 1000) / 10).toInt()
                    if (d > 200) errors.add(Math.abs(st.progressMeters - d))
                    d += 10.0
                }
                delays.add(at)
            }
            delays.sort(); errors.sort()
            println("RATE turn passed, speed $speedKnown: 5%=${delays[RUNS / 20]} median=${delays[RUNS / 2]} 95%=${delays[RUNS * 95 / 100]} max=${delays.last()} s; error median=${errors[errors.size / 2]} 95%=${errors[errors.size * 95 / 100]} m")
            assertTrue(delays[RUNS / 2] <= (if (speedKnown) 4 else 6) && delays[RUNS * 95 / 100] <= (if (speedKnown) 7 else 12))
            assertTrue(errors[errors.size * 95 / 100] < 80.0)
        }
    }

    @Test
    fun arrivesNearTheEndAndNotOnTheOtherCarriageway() {
        val back = Path(0.0 to 0.0, 1000.0 to 0.0, 1000.0 to 25.0, 300.0 to 25.0)
        for ((name, path) in listOf("straight" to corner, "carriageway" to back)) for (speedKnown in listOf(true, false)) {
            var early = 0
            var never = 0
            for (seed in 1..RUNS) {
                val s = NavigationSession(route(path))
                val r = Receiver(seed.toLong(), 37.0, 12.0, speedKnown, speedKnown)
                var d = 0.0
                var at = -1.0
                while (d < path.length && at < 0) { if (r.feed(s, path, d, 10.0).arrived) at = d; d += 10.0 }
                var wait = 0
                while (at < 0 && wait++ < 60) if (r.feed(s, path, path.length, 0.0).arrived) at = path.length
                if (at < 0) never++ else if (at < path.length - 200) early++
            }
            check("arrival early, $name, speed $speedKnown", early / RUNS.toDouble(), 0.05)
            check("arrival never, $name, speed $speedKnown", never / RUNS.toDouble(), 0.05)
        }
    }

    // A source that always says speed 0 or always the same bearing must not stop the guidance
    @Test
    fun wrongSpeedOrBearingFromTheSource() {
        for ((name, speed, bearing) in listOf(Triple("speed 0", 0f, null), Triple("bearing 0", 10f, 0f))) {
            var lost = 0
            for (seed in 1..RUNS) {
                val s = NavigationSession(route(corner))
                val random = Random(seed.toLong())
                var last: NavState? = null
                for (i in 0..180) {
                    val (x, y) = corner.at(i * 10.0)
                    last = step(s, pt(x + random.nextGaussian() * 24, y + random.nextGaussian() * 24), speed, i * 1000L, 37f, bearing)
                }
                if (Math.abs(last!!.progressMeters - 1800.0) > 150.0) lost++
            }
            check("lost with constant $name", lost / RUNS.toDouble(), 0.02)
        }
    }

    @Test
    fun uselessPositionsNeitherMoveTheCarNorReroute() {
        val s = NavigationSession(route(corner))
        step(s, pt(500.0, 0.0), 0f, 0, 37f, null)
        for (i in 1..30) {
            val st = step(s, pt(900.0, 400.0), 0f, i * 1000L, 500f, null)
            assertFalse(st.offRoute || st.needsReroute)
            assertEquals(500.0, st.progressMeters, 1.0)
        }
    }

    @Test
    fun theFirstGoodPositionCorrectsTheEstimate() {
        val s = NavigationSession(route(corner))
        step(s, pt(560.0, 0.0), 0f, 0, 37f, null)
        assertEquals(500.0, step(s, pt(500.0, 0.0), 0f, 1000, 5f, null).progressMeters, 1.0)
    }

    private companion object {
        const val RUNS = 300
    }
}
