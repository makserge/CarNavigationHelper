package com.smsoft.carnavigationhelper.nav

import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sin

/**
 * Pure maths that keeps the car arrow inside the visible map while the follow camera glides (unit-tested).
 *
 * The arrow sits at the last fix (the puck jumps there quickly) while the camera glides to the same fix over a whole
 * fix interval, so at speed the arrow runs ahead of the camera and, braking or after a snapped jump, behind it. The
 * camera therefore aims at the fix plus a prediction (speed and acceleration, half of the move) and the target is
 * then shifted until the arrow is inside a safe box around the camera anchor. A camera that is far from the fix
 * (snap jump) catches up in a short eased move instead of a slow one.
 */
object CameraLead {
    /** Acceleration beyond this (m/s2) is a GPS artefact, not a car. */
    const val MAX_ACCEL = 5.0

    /** The prediction looks at most this far ahead (s). */
    const val MAX_LEAD_S = 2.5

    /** Shortest catch-up move (ms) when the arrow would leave the safe box. */
    const val CATCH_UP_MS = 250

    /** Share of the free half height / width that the arrow may use; the rest is the margin. */
    const val SAFE_FRACTION = 0.7

    /** Meters per dp at [zoom] and [latDeg] (512 dp tiles). */
    fun metersPerDp(zoom: Double, latDeg: Double): Double =
        40_075_016.686 / 512.0 * cos(Math.toRadians(latDeg.coerceIn(-80.0, 80.0))) / Math.pow(2.0, zoom)

    /** Distance the car covers in [leadS] seconds with [speedMps] and [accelMps2]; never negative (a car does not reverse). */
    fun leadMeters(speedMps: Double, accelMps2: Double, leadS: Double): Double {
        val t = leadS.coerceIn(0.0, MAX_LEAD_S)
        val v = speedMps.coerceAtLeast(0.0)
        val a = accelMps2.coerceIn(-MAX_ACCEL, MAX_ACCEL)
        // braking: the car stops, it does not drive backwards
        val tEff = if (a < 0.0 && v + a * t < 0.0) v / -a else t
        return (v * tEff + 0.5 * a * tEff * tEff).coerceAtLeast(0.0)
    }

    /** Low-passed acceleration from two speed samples; [prev] is the earlier estimate. */
    fun accel(prev: Double, prevSpeed: Double, speed: Double, dtS: Double): Double {
        if (dtS < 0.2 || dtS > 5.0) return prev.coerceIn(-MAX_ACCEL, MAX_ACCEL) * 0.5
        val raw = ((speed - prevSpeed) / dtS).coerceIn(-MAX_ACCEL, MAX_ACCEL)
        return prev + (raw - prev) * 0.5
    }

    /** Safe box around the camera anchor in car coordinates (meters): arrow forward offset in [-backM, frontM], sideways within +-sideM. */
    data class Box(val backM: Double, val frontM: Double, val sideM: Double)

    /**
     * Box from the free map area: [freeHeightDp] / [freeWidthDp] (inside the padding), [anchorFromBottomFrac] the
     * share of the free height that is below the anchor (0.5 = anchor in the middle).
     */
    fun safeBox(freeHeightDp: Double, freeWidthDp: Double, anchorFromBottomFrac: Double, mPerDp: Double): Box {
        val below = freeHeightDp * anchorFromBottomFrac.coerceIn(0.1, 0.9)
        val above = freeHeightDp - below
        // the tilted view shows less ground per dp near the bottom: be careful there
        return Box(
            backM = below * SAFE_FRACTION * mPerDp * 0.8,
            frontM = above * SAFE_FRACTION * mPerDp,
            sideM = freeWidthDp / 2.0 * SAFE_FRACTION * mPerDp,
        )
    }

    data class Plan(val targetLat: Double, val targetLon: Double, val durationMs: Int)

    private const val M_PER_DEG = 111_320.0

    /**
     * Where to point the camera: [arrowLat]/[arrowLon] is the fix, [camLat]/[camLon] where the camera is now,
     * [bearingDeg] the camera heading. Returns the target (arrow plus prediction, shifted into [box]) and the move
     * duration ([durationMs], shortened to [CATCH_UP_MS] when the arrow is outside the box at the present camera).
     */
    fun plan(
        arrowLat: Double, arrowLon: Double, camLat: Double, camLon: Double, bearingDeg: Double,
        speedMps: Double, accelMps2: Double, durationMs: Int, box: Box,
    ): Plan {
        val cosLat = cos(Math.toRadians(arrowLat)).coerceAtLeast(0.05)
        val b = Math.toRadians(bearingDeg)
        val fx = sin(b)
        val fy = cos(b) // forward unit vector (east, north)
        fun toCar(dLat: Double, dLon: Double): DoubleArray {
            val e = dLon * M_PER_DEG * cosLat
            val n = dLat * M_PER_DEG
            return doubleArrayOf(e * fx + n * fy, e * fy - n * fx) // forward, right
        }
        val lead = leadMeters(speedMps, accelMps2, durationMs / 2000.0)
        // target = arrow + lead ahead, then the arrow offset o = arrow - target is limited to the box
        var of = -lead
        var or = 0.0
        of = of.coerceIn(-box.backM, box.frontM)
        or = or.coerceIn(-box.sideM, box.sideM)
        // target = arrow - o (car frame -> east/north)
        val tE = -(of * fx + or * fy)
        val tN = -(of * fy - or * fx)
        val tLat = arrowLat + tN / M_PER_DEG
        val tLon = arrowLon + tE / (M_PER_DEG * cosLat)
        // arrow position relative to the camera as it is now
        val now = toCar(arrowLat - camLat, arrowLon - camLon)
        val outside = now[0] < -box.backM || now[0] > box.frontM || abs(now[1]) > box.sideM
        // a far jump (snap) is eased in a short move; never longer than asked
        val dur = if (outside) minOf(durationMs, CATCH_UP_MS) else durationMs
        return Plan(tLat, tLon, dur)
    }

    /** Distance helper for tests. */
    fun distM(lat1: Double, lon1: Double, lat2: Double, lon2: Double): Double =
        hypot((lat2 - lat1) * M_PER_DEG, (lon2 - lon1) * M_PER_DEG * cos(Math.toRadians(lat1)))
}
