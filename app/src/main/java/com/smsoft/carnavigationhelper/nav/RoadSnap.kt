package com.smsoft.carnavigationhelper.nav

import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.min

/**
 * Snaps the position of a driving car (no trip, so no route line) to the nearest road of the map: the car arrow then stays on
 * the road and points along it. Pure geometry, the roads come from the rendered map ([roads] are polylines in degrees).
 * Never invents a position: with no fitting road, a slow car or no roads it returns null and the raw fix is used.
 */
object RoadSnap {
    data class Snapped(val point: RoutePoint, val bearingDeg: Double, val distanceM: Double)

    /** A car slower than this is parking or crawling: no snapping (it could end up on the wrong road). */
    const val MIN_SPEED_MPS = 1.4f

    /** Largest distance to a road that still counts, widened by the fix's own error but kept within these limits. */
    const val MIN_RADIUS_M = 15.0
    const val MAX_RADIUS_M = 35.0

    /** A road that runs more than this many degrees across the direction of travel is not the road the car is on. */
    const val MAX_ANGLE_DEG = 50.0

    /** One degree of angle counts like this many meters when candidates are ranked (a parallel road loses to the one the car follows). */
    private const val ANGLE_WEIGHT_M_PER_DEG = 0.25

    fun snap(
        lat: Double,
        lon: Double,
        bearingDeg: Float?,
        speedMps: Float?,
        accuracyM: Float?,
        roads: List<List<RoutePoint>>,
    ): Snapped? {
        if (speedMps == null || speedMps < MIN_SPEED_MPS || roads.isEmpty()) return null
        val radius = ((accuracyM ?: 10f) * 1.5).coerceIn(MIN_RADIUS_M, MAX_RADIUS_M)
        // Meters per degree around the fix (flat earth is exact enough over a few dozen meters)
        val mx = 111_320.0 * cos(Math.toRadians(lat))
        val my = 110_540.0
        var best: Snapped? = null
        var bestScore = Double.MAX_VALUE
        for (line in roads) {
            for (i in 0 until line.size - 1) {
                val ax = (line[i].lon - lon) * mx
                val ay = (line[i].lat - lat) * my
                val bx = (line[i + 1].lon - lon) * mx
                val by = (line[i + 1].lat - lat) * my
                val dx = bx - ax
                val dy = by - ay
                val len2 = dx * dx + dy * dy
                if (len2 < 1e-6) continue
                val t = (-(ax * dx + ay * dy) / len2).coerceIn(0.0, 1.0)
                val px = ax + t * dx
                val py = ay + t * dy
                val dist = hypot(px, py)
                if (dist > radius) continue
                // Direction of this stretch (clockwise from north), the way the car goes: the one closer to its bearing
                val forward = (Math.toDegrees(atan2(dx, dy)) + 360.0) % 360.0
                var dir = forward
                var angle = 0.0
                if (bearingDeg != null) {
                    val d1 = angleDiff(bearingDeg.toDouble(), forward)
                    val d2 = angleDiff(bearingDeg.toDouble(), (forward + 180.0) % 360.0)
                    if (d1 <= d2) {
                        angle = d1
                    } else {
                        angle = d2
                        dir = (forward + 180.0) % 360.0
                    }
                    if (angle > MAX_ANGLE_DEG) continue
                }
                val score = dist + angle * ANGLE_WEIGHT_M_PER_DEG
                if (score < bestScore) {
                    bestScore = score
                    best = Snapped(RoutePoint(lat + py / my, lon + px / mx), dir, dist)
                }
            }
        }
        return best
    }

    private fun angleDiff(a: Double, b: Double): Double {
        val d = abs(a - b) % 360.0
        return min(d, 360.0 - d)
    }
}
