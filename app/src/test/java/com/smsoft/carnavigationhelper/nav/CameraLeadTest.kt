package com.smsoft.carnavigationhelper.nav

import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class CameraLeadTest {
    private val box = CameraLead.safeBox(260.0, 910.0, 0.5, CameraLead.metersPerDp(16.0, 49.0))
    private val mDeg = 111_320.0

    /** Arrow offset from the target in car frame (forward, right) for a northbound car. */
    private fun offsetNorth(arrowLat: Double, arrowLon: Double, p: CameraLead.Plan): Pair<Double, Double> =
        Pair((arrowLat - p.targetLat) * mDeg, (arrowLon - p.targetLon) * mDeg * cos(Math.toRadians(arrowLat)))

    @Test fun leadNeverNegativeAndStopsWhenBraking() {
        assertEquals(30.0, CameraLead.leadMeters(30.0, 0.0, 1.0), 1e-9)
        assertEquals(0.0, CameraLead.leadMeters(0.0, -3.0, 2.0), 1e-9)
        // 10 m/s braking at 5 m/s2 stops after 2 s at 10 m, not -x
        assertEquals(10.0, CameraLead.leadMeters(10.0, -5.0, 2.5), 1e-9)
        assertTrue(CameraLead.leadMeters(20.0, 9.0, 99.0) > 0.0)
    }

    @Test fun targetIsAheadOfArrowAtSpeed() {
        val p = CameraLead.plan(49.0, 12.0, 49.0, 12.0, 0.0, 20.0, 0.0, 1000, box)
        val (f, r) = offsetNorth(49.0, 12.0, p)
        assertEquals(-10.0, f, 0.5) // half of a 1 s move at 20 m/s
        assertEquals(0.0, r, 0.01)
    }

    @Test fun arrowAlwaysInsideBoxDuringAccelDecelAndSnapJump() {
        var lat = 49.0
        var camLat = 49.0
        var v = 0.0
        var a = 0.0
        var prevV = 0.0
        // 0 -> 38 m/s accelerating, then hard braking to 0, with a 90 m snap jump in the middle
        val speeds = (0..20).map { it * 2.0 } + (1..19).map { 38.0 - it * 2.0 }
        for ((i, s) in speeds.withIndex()) {
            v = s
            a = CameraLead.accel(a, prevV, v, 1.0)
            prevV = v
            lat += v / mDeg
            if (i == 15) lat += 90.0 / mDeg // snap jump forward
            val plan = CameraLead.plan(lat, 12.0, camLat, 12.0, 0.0, v, a, 1000, box)
            val (f, r) = offsetNorth(lat, 12.0, plan)
            assertTrue("step $i forward offset $f", f >= -box.backM - 1e-6 && f <= box.frontM + 1e-6)
            assertTrue(abs(r) <= box.sideM + 1e-6)
            if (i == 15) assertEquals(CameraLead.CATCH_UP_MS, plan.durationMs) // camera far from the jumped arrow: short catch-up
            else assertTrue("step $i", plan.durationMs == 1000 || plan.durationMs == CameraLead.CATCH_UP_MS)
            camLat = plan.targetLat // the camera reaches the target
        }
    }

    @Test fun lagFarBeyondBoxIsClampedIntoMargin() {
        // enormous lead cannot push the arrow out: 40 m/s, 2.5 s lead = 100 m > back limit
        val tiny = CameraLead.Box(30.0, 60.0, 50.0)
        val p = CameraLead.plan(49.0, 12.0, 49.0, 12.0, 0.0, 40.0, 4.0, 3000, tiny)
        val (f, _) = offsetNorth(49.0, 12.0, p)
        assertEquals(-30.0, f, 0.01)
    }

    @Test fun worksWithRotatedBearing() {
        val b = 90.0 // heading east
        val p = CameraLead.plan(49.0, 12.0, 49.0, 12.0, b, 15.0, 0.0, 1000, box)
        val dE = (12.0 - p.targetLon) * mDeg * cos(Math.toRadians(49.0))
        assertEquals(-7.5, dE, 0.3)
        assertEquals(0.0, (49.0 - p.targetLat) * mDeg, 0.01)
        assertTrue(sin(Math.toRadians(b)) > 0.99)
    }

    @Test fun accelEstimateConvergesAndIgnoresBadIntervals() {
        var a = 0.0
        var prev = 0.0
        for (i in 1..6) { a = CameraLead.accel(a, prev, i * 3.0, 1.0); prev = i * 3.0 }
        assertEquals(3.0, a, 0.2)
        assertTrue(CameraLead.accel(a, 0.0, 100.0, 0.05) <= a)
    }
}

class ArrowDeadReckonTest {
    @Test fun predictsAlongRouteAndCaps() {
        assertEquals(120.0, ArrowDeadReckon.predictedProgress(100.0, 0, 1000, 20.0, 0.0, 1000.0), 1e-9)
        // fix stale for 20 s: only MAX_AGE_S counts
        assertEquals(100.0 + 20.0 * 2.5, ArrowDeadReckon.predictedProgress(100.0, 0, 20_000, 20.0, 0.0, 1000.0), 1e-9)
        assertEquals(1000.0, ArrowDeadReckon.predictedProgress(990.0, 0, 1000, 20.0, 0.0, 1000.0), 1e-9)
    }

    @Test fun followGlidesAfterStaleThenJump() {
        var shown = 100.0
        // fix was stale 3 s, then the target is 48 m ahead: no teleport, several steps at 100 ms
        val target = 148.0
        var steps = 0
        while (shown < target - 1e-9 && steps < 100) {
            val before = shown
            shown = ArrowDeadReckon.follow(shown, target, 0.1, 16.0)
            assertTrue(shown - before <= (1.5 * 16.0 + 12.0) * 0.1 + 1e-9)
            steps++
        }
        assertTrue(steps in 2..20)
        // a target behind (late fix) only pulls back slowly
        assertEquals(100.0 - 0.8, ArrowDeadReckon.follow(100.0, 90.0, 0.1, 16.0), 1e-9)
        // a real jump is taken at once
        assertEquals(900.0, ArrowDeadReckon.follow(100.0, 900.0, 0.1, 16.0), 1e-9)
    }
}
