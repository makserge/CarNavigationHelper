package com.smsoft.carnavigationhelper.nav

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AutoZoomTest {
    private val cfg = AutoZoomConfig()
    private val car = ZoomView()

    @Test
    fun roadAheadGrowsWithTheSpeed() {
        // standing and in town: 200 m; then 12 s of driving growing to 50 s on the motorway, capped at 1.9 km
        assertEquals(200.0, AutoZoom.lookAheadM(0), 1e-9)
        assertEquals(200.0, AutoZoom.lookAheadM(null), 1e-9)
        assertEquals(200.0, AutoZoom.lookAheadM(30), 1e-9)
        assertEquals(200.0, AutoZoom.lookAheadM(50), 1e-9)
        assertTrue(AutoZoom.lookAheadM(80) in 500.0..650.0)
        assertTrue(AutoZoom.lookAheadM(100) in 900.0..1_050.0)
        assertTrue(AutoZoom.lookAheadM(130) in 1_700.0..1_900.0)
        assertEquals(AutoZoom.lookAheadM(130), AutoZoom.lookAheadM(200), 100.0)
        assertTrue(AutoZoom.lookAheadM(250) <= AutoZoom.MAX_AHEAD_M)
        var last = 0.0
        for (v in 0..160) {
            val m = AutoZoom.lookAheadM(v)
            assertTrue("never less road ahead when faster ($v)", m >= last)
            // no jumps: a km/h more never adds more than 60 m
            if (v > 0) assertTrue("step at $v: ${m - last}", m - last <= 60.0)
            last = m
        }
        // the floor is in the range that shows the next cross streets on the low car screen
        assertTrue(AutoZoom.MIN_AHEAD_M in 180.0..230.0)
    }

    @Test
    fun distanceBecomesZoomWithTheRealGeometry() {
        // car box at 49 degrees north, tilt 45, the car 268 dp below the top of the free map: 630 dp of ground ahead
        assertEquals(630.0, AutoZoom.groundAheadDp(car), 2.0)
        assertEquals(16.8, AutoZoom.zoomForAhead(280.0, car), 0.05)
        assertEquals(17.3, AutoZoom.zoomForAhead(200.0, car), 0.05)
        assertEquals(18.04, AutoZoom.zoomForAhead(120.0, car), 0.05)
        assertEquals(14.06, AutoZoom.zoomForAhead(1_900.0, car), 0.02)
        // half the distance is one zoom level closer
        assertEquals(1.0, AutoZoom.zoomForAhead(500.0, car) - AutoZoom.zoomForAhead(1_000.0, car), 1e-9)
        // and back
        for (m in listOf(120.0, 200.0, 800.0, 1_900.0)) assertEquals(m, AutoZoom.aheadForZoom(AutoZoom.zoomForAhead(m, car), car), 1e-6)
        // the old fixed 17.5 showed only about 175 m of road, also at standstill and in town
        assertEquals(175.0, AutoZoom.aheadForZoom(17.5, car), 5.0)
        // less room above the car (a bigger interface, a status bar): zoomed out more for the same road
        val low = car.copy(aheadDp = 180.0)
        assertTrue(AutoZoom.zoomForAhead(500.0, low) < AutoZoom.zoomForAhead(500.0, car) - 0.3)
        assertEquals(500.0, AutoZoom.aheadForZoom(AutoZoom.zoomForAhead(500.0, low), low), 1e-6)
        // a taller view, a flat map, the equator: the same road still comes out
        for (view in listOf(car.copy(viewHeightDp = 674.0, aheadDp = 400.0), car.copy(tiltDeg = 0.0), car.copy(latDeg = 0.0), car.copy(latDeg = 60.0))) {
            assertEquals(500.0, AutoZoom.aheadForZoom(AutoZoom.zoomForAhead(500.0, view), view), 1e-6)
        }
        // further north the same zoom shows less ground: a smaller zoom number is needed for the same road
        assertTrue(AutoZoom.zoomForAhead(500.0, car.copy(latDeg = 60.0)) < AutoZoom.zoomForAhead(500.0, car))
        // a flat map shows less road above the car than the tilted one: exactly the dp above the car
        assertTrue(AutoZoom.groundAheadDp(car.copy(tiltDeg = 0.0)) < AutoZoom.groundAheadDp(car))
        assertEquals(268.0, AutoZoom.groundAheadDp(car.copy(tiltDeg = 0.0)), 1e-6)
    }

    @Test
    fun zoomBySpeedWithoutAManeuverNear() {
        // town: about 17.3 (was 16.8, closer view); motorway: about 14.0 (was 13.5)
        assertEquals(17.3, AutoZoom.target(0, null, cfg, car), 0.05)
        assertEquals(17.3, AutoZoom.target(50, null, cfg, car), 0.05)
        assertTrue(AutoZoom.target(100, null, cfg, car) in 14.9..15.3)
        assertEquals(14.13, AutoZoom.target(130, null, cfg, car), 0.05)
        assertEquals(AutoZoom.target(130, null, cfg, car), AutoZoom.target(180, null, cfg, car), 0.1)
        // a maneuver far away changes nothing: a long motorway stretch stays zoomed out
        assertEquals(AutoZoom.target(130, null, cfg, car), AutoZoom.target(130, 35_000.0, cfg, car), 1e-9)
        assertEquals(AutoZoom.target(50, null, cfg, car), AutoZoom.target(50, 5_000.0, cfg, car), 1e-9)
    }

    @Test
    fun aManeuverInRangeIsFramedAndTheViewZoomsInSteadily() {
        // 130 km/h: the maneuver enters the view about 50 s before it (1.9 km), not 250 m before it
        val free = AutoZoom.target(130, null, cfg, car)
        assertEquals(free, AutoZoom.target(130, 2_000.0, cfg, car), 1e-9)
        assertTrue(AutoZoom.target(130, 1_500.0, cfg, car) > free)
        assertTrue(1_500.0 / (130 / 3.6) > 40.0)
        // from there the zoom only goes in while the car comes closer, without a jump
        var last = free
        var d = 1_800.0
        while (d >= 0.0) {
            val z = AutoZoom.target(130, d, cfg, car)
            assertTrue("zooming in at $d", z >= last - 1e-9)
            // 36 m of driving (one second) never changes the zoom by more than 0.45 (the smoothing caps a step at 0.5)
            assertTrue("step at $d: ${z - last}", z - last <= 0.45)
            // the junction is on the screen: the road shown reaches beyond the maneuver point
            assertTrue("junction visible at $d", AutoZoom.aheadForZoom(z, car) >= d - 1e-6)
            last = z
            d -= 36.0
        }
        // at the turn the junction is shown close: about 120 m of road, zoom 18
        // 17a: at 130 km/h never less than 8 s of road (289 m); the 120 m view (zoom 18) is the town junction
        assertEquals(AutoZoom.zoomForAhead(130 / 3.6 * AutoZoom.JUNCTION_MIN_SECONDS, car), AutoZoom.target(130, 0.0, cfg, car), 1e-9)
        assertEquals(18.0, AutoZoom.target(40, 0.0, cfg, car), 0.05)
        assertEquals(130 / 3.6 * AutoZoom.JUNCTION_MIN_SECONDS, AutoZoom.wantedAheadM(130, 20.0), 1e-9)
        assertEquals(920.0, AutoZoom.wantedAheadM(130, 800.0), 1e-9)
        // town: the maneuver is framed from 174 m on, down to the same close view
        assertEquals(200.0, AutoZoom.wantedAheadM(40, 400.0), 1e-9)
        assertEquals(184.0, AutoZoom.wantedAheadM(40, 160.0), 1e-9)
        assertEquals(120.0, AutoZoom.wantedAheadM(40, 50.0), 1e-9)
        // nonsense distances are ignored
        assertEquals(AutoZoom.lookAheadM(90), AutoZoom.wantedAheadM(90, Double.NaN), 1e-9)
        assertEquals(AutoZoom.lookAheadM(90), AutoZoom.wantedAheadM(90, -5.0), 1e-9)
    }

    @Test
    fun settingsAreLimits() {
        // the far and near values of the settings clamp the automatic zoom
        val narrow = AutoZoomConfig(true, 15.0, 16.5)
        assertEquals(15.0, AutoZoom.target(130, null, narrow, car), 1e-9)
        assertEquals(16.5, AutoZoom.target(0, null, narrow, car), 1e-9)
        assertEquals(16.5, AutoZoom.target(130, 10.0, narrow, car), 1e-9)
        // the defaults leave the whole range free
        assertEquals(14.0, AutoZoom.DEFAULT_FAR, 0.0)
        assertEquals(18.0, AutoZoom.DEFAULT_NEAR, 0.0)
        assertTrue(AutoZoom.DEFAULT_FAR in AutoZoom.FAR_RANGE && AutoZoom.DEFAULT_NEAR in AutoZoom.NEAR_RANGE)
    }

    @Test
    fun disabledIsAFixedZoom() {
        val off = AutoZoomConfig(false, 15.0, 17.5)
        assertEquals(16.25, AutoZoom.target(0, null, off), 1e-9)
        assertEquals(16.25, AutoZoom.target(130, 50.0, off), 1e-9)
    }

    @Test
    fun smoothingGlides() {
        assertEquals(16.0, AutoZoom.smooth(null, 16.0), 0.0)
        // inside the dead band nothing moves
        assertEquals(16.0, AutoZoom.smooth(16.0, 16.02), 0.0)
        assertEquals(16.0, AutoZoom.smooth(16.0, 15.98), 0.0)
        // half of the way, at most 0.5 per update
        assertEquals(16.1, AutoZoom.smooth(16.0, 16.2), 1e-9)
        assertEquals(16.5, AutoZoom.smooth(16.0, 17.5), 1e-9)
        assertEquals(15.5, AutoZoom.smooth(16.0, 14.0), 1e-9)
        // after a turn on the motorway (18 back to 14): out in about 8 updates, every step smaller than the last
        // or at the limit, never past the target
        var z = 18.0
        var steps = 0
        var lastStep = AutoZoom.MAX_STEP
        while (z - 14.0 > 0.1 && steps < 100) {
            val next = AutoZoom.smooth(z, 14.0)
            val step = z - next
            assertTrue(step > 0.0 && step <= AutoZoom.MAX_STEP + 1e-9 && step <= lastStep + 1e-9)
            assertTrue(next >= 14.0)
            lastStep = step
            z = next
            steps++
        }
        assertTrue("steps $steps", steps in 5..12)
    }

    @Test
    fun speedIsLowPassFiltered() {
        // the first value is taken as it is
        assertEquals(80.0, AutoZoom.filteredKmh(null, 80, 1.0), 1e-9)
        assertEquals(0.0, AutoZoom.filteredKmh(null, null, 1.0), 1e-9)
        // a step from 100 to 0 km/h: 63 % of the way after the time constant of 2 s, almost there after 8 s
        var v = 100.0
        repeat(2) { v = AutoZoom.filteredKmh(v, 0, 1.0) }
        assertEquals(36.8, v, 0.5)
        repeat(6) { v = AutoZoom.filteredKmh(v, 0, 1.0) }
        assertTrue(v < 3.0)
        // the same after irregular intervals: only the time counts
        var w = 100.0
        for (dt in listOf(0.4, 0.7, 0.4, 0.5)) w = AutoZoom.filteredKmh(w, 0, dt)
        assertEquals(36.8, w, 0.5)
        // no time, no change; a long gap is the new value (and never beyond it)
        assertEquals(100.0, AutoZoom.filteredKmh(100.0, 0, 0.0), 1e-9)
        assertTrue(AutoZoom.filteredKmh(100.0, 0, 60.0) in 0.0..9.0)
        assertTrue(AutoZoom.SPEED_FILTER_SECONDS <= 2.0)
        assertEquals(50.0, AutoZoom.filteredKmh(Double.NaN, 50, 1.0), 1e-9)
    }

    @Test
    fun slowingDownChangesTheZoomOverSecondsWithoutPumping() {
        // from 100 km/h to a stop at a traffic light, one fix per second: the zoom goes in by 2.4 levels
        var speed: Double? = null
        var zoom: Double? = null
        fun step(kmh: Int): Double {
            speed = AutoZoom.filteredKmh(speed, kmh, 1.0)
            zoom = AutoZoom.smooth(zoom, AutoZoom.target(speed, null, cfg, car))
            return zoom!!
        }
        repeat(20) { step(100) }
        val cruising = zoom!!
        assertEquals(AutoZoom.target(100, null, cfg, car), cruising, 0.05)
        var last = cruising
        val steps = mutableListOf<Double>()
        // braking to zero within 6 s, then standing
        for (kmh in listOf(85, 70, 50, 30, 15, 0) + List(30) { 0 }) {
            val z = step(kmh)
            assertTrue("only zooming in while slowing down", z >= last - 1e-9)
            steps += z - last
            last = z
        }
        // gradual: no update moves more than half a level, and half of the way takes at least 2 s (faster than before)
        assertTrue(steps.max() <= AutoZoom.MAX_STEP + 1e-9)
        val total = last - cruising
        var sum = 0.0
        val half = steps.indexOfFirst { sum += it; sum >= total / 2 }
        assertTrue("half way after ${half + 1} s", half + 1 in 2..5)
        // and it arrives: the standing view with 280 m of road ahead
        assertEquals(AutoZoom.target(0, null, cfg, car), last, 0.05)
        assertEquals(200.0, AutoZoom.aheadForZoom(last, car), 12.0)

        // stop and go: the speed swings between 0 and 40 km/h every 3 s, the zoom does not move at all
        val before = zoom!!
        for (i in 0 until 30) step(if ((i / 3) % 2 == 0) 40 else 0)
        assertEquals(before, zoom!!, 1e-9)
        // a country road with speed swinging 70..90 every 2 s: the zoom stays within 0.3 of a level (faster filter)
        speed = null; zoom = null
        repeat(20) { step(80) }
        val steady = zoom!!
        var min = steady
        var max = steady
        for (i in 0 until 40) {
            val z = step(if ((i / 2) % 2 == 0) 90 else 70)
            min = minOf(min, z); max = maxOf(max, z)
        }
        assertTrue("swing ${max - min}", max - min < 0.3)
    }

    @Test
    fun cameraGlidesForAsLongAsTheFixesAreApart() {
        // unknown interval: one second
        assertEquals(1_000, FollowCamera.moveDurationMs(null, 5_000L))
        assertEquals(1_000, FollowCamera.moveDurationMs(4_000L, null))
        // the measured interval, so the move ends when the next fix comes
        assertEquals(1_000, FollowCamera.moveDurationMs(4_000L, 5_000L))
        assertEquals(700, FollowCamera.moveDurationMs(4_300L, 5_000L))
        assertEquals(1_300, FollowCamera.moveDurationMs(3_700L, 5_000L))
        // a burst of fixes or a late one: inside 300..1500 ms
        assertEquals(300, FollowCamera.moveDurationMs(4_950L, 5_000L))
        assertEquals(1_500, FollowCamera.moveDurationMs(1_000L, 5_000L))
        // a clock that went back
        assertEquals(1_000, FollowCamera.moveDurationMs(6_000L, 5_000L))
        assertEquals(1_000, FollowCamera.moveDurationMs(5_000L, 5_000L))
        // without a fix for 1.6 s the timer moves the camera
        assertTrue(FollowCamera.lateMoveDue(null, 10_000L))
        assertFalse(FollowCamera.lateMoveDue(9_000L, 10_000L))
        assertTrue(FollowCamera.lateMoveDue(8_400L, 10_000L))
        assertTrue(FollowCamera.LATE_FIX_MS > FollowCamera.FOLLOW_MOVE_MAX_MS)
    }

    @Test
    fun configIsSanitized() {
        val c = AutoZoomConfig(true, 18.0, 15.2).sanitized()
        assertTrue(c.farZoom <= c.nearZoom - AutoZoom.MIN_SPAN + 1e-9)
        assertTrue(c.farZoom in AutoZoom.FAR_RANGE && c.nearZoom in AutoZoom.NEAR_RANGE)
        val bad = AutoZoomConfig(true, Double.NaN, Double.POSITIVE_INFINITY).sanitized()
        assertEquals(AutoZoom.DEFAULT_FAR, bad.farZoom, 1e-9)
        assertEquals(AutoZoom.DEFAULT_NEAR, bad.nearZoom, 1e-9)
    }

    @Test
    fun aZoomHoveringAroundAWholeLevelDoesNotSwapTheTilesAgainAndAgain() {
        // 18a: the wanted zoom wanders around 16.0 with the speed; the camera stays on one side of the level
        var z: Double? = null
        var crossings = 0
        for (wanted in listOf(15.95, 16.02, 15.97, 16.04, 15.99, 16.08, 15.93, 16.01, 15.96, 16.05)) {
            val next = AutoZoom.holdTileLevel(z, wanted)
            if (z != null && kotlin.math.floor(z) != kotlin.math.floor(next)) crossings++
            assertTrue("never far from the wanted zoom", kotlin.math.abs(next - wanted) < AutoZoom.TILE_LEVEL_HYSTERESIS)
            z = next
        }
        assertEquals(0, crossings)
        // the same from above
        z = 16.03
        for (wanted in listOf(15.98, 16.02, 15.95, 16.0, 15.91)) {
            val next = AutoZoom.holdTileLevel(z, wanted)
            assertEquals(16.0, kotlin.math.floor(next), 0.0)
            z = next
        }
    }

    @Test
    fun aRealZoomChangeCrossesTheLevelOnce() {
        assertEquals(16.3, AutoZoom.holdTileLevel(null, 16.3), 0.0)
        assertEquals(16.4, AutoZoom.holdTileLevel(16.3, 16.4), 0.0)
        // in: held just below 16 until clearly above, then the wanted zoom itself
        var z = 15.6
        var crossings = 0
        var w = 15.6
        while (w < 17.5) {
            w += 0.04
            val next = AutoZoom.holdTileLevel(z, w)
            if (kotlin.math.floor(z) != kotlin.math.floor(next)) crossings++
            z = next
        }
        assertEquals(2, crossings)
        assertEquals(w, z, 0.0)
        // out again: 17 and 16 are crossed once each
        crossings = 0
        while (w > 15.5) {
            w -= 0.04
            val next = AutoZoom.holdTileLevel(z, w)
            if (kotlin.math.floor(z) != kotlin.math.floor(next)) crossings++
            z = next
        }
        assertEquals(2, crossings)
        assertEquals(w, z, 0.0)
        // a jump over several levels (zoom button, start) passes
        assertEquals(18.5, AutoZoom.holdTileLevel(14.2, 18.5), 0.0)
        assertEquals(14.2, AutoZoom.holdTileLevel(18.5, 14.2), 0.0)
        assertEquals(16.2, AutoZoom.holdTileLevel(Double.NaN, 16.2), 0.0)
    }
}
