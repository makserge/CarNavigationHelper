package com.smsoft.carnavigationhelper.nav

import kotlin.math.abs
import kotlin.math.exp

/**
 * 21a: the bearing of the follow CAMERA (not of the arrow), smoothed (pure, unit-tested).
 *
 * The camera is moved five times a second; with the raw bearing (GPS, road snap, the route direction 30 m ahead that
 * steps at every vertex of the route) the map turned by a degree or two back and forth with every move. Each turn makes
 * MapLibre place the labels again: street names and house numbers near the corners of the map (where a small turn moves
 * them the most) went away and came back, and names along the roads flipped to stay upright ("labels flashing").
 *
 * - The wanted bearing is low-pass filtered with a time constant of [timeConstantSeconds] (by the clock, not per call),
 *   on the shortest way around the circle (359 -> 1 is 2 degrees, not 358).
 * - The camera gets a new bearing only when the filtered one differs from the last applied one by more than
 *   [deadbandDeg]: small jitter does not turn the map at all.
 * - A change of more than [resetDeg] at once (a U-turn, a new route, the first value) is taken at once, so a real
 *   change of direction is not followed with a long delay.
 */
class BearingSmoother(
    private val timeConstantSeconds: Double = TIME_CONSTANT_SECONDS,
    private val deadbandDeg: Double = DEADBAND_DEG,
    private val resetDeg: Double = RESET_DEG,
) {
    private var filtered: Double? = null
    private var applied: Double? = null
    private var lastMs: Long = 0L

    /** The bearing last given to the camera, or null when there was none yet. */
    val current: Double? get() = applied

    /**
     * The bearing to give the camera now for the wanted bearing [target] (degrees, any range; null = no bearing known,
     * the last applied one stays) at [nowMs].
     */
    fun update(target: Double?, nowMs: Long): Double? {
        if (target == null || !target.isFinite()) return applied
        val t = normalize(target)
        val f = filtered
        if (f == null || abs(diff(t, f)) > resetDeg) {
            filtered = t
            applied = t
            lastMs = nowMs
            return t
        }
        val dt = ((nowMs - lastMs) / 1000.0).coerceIn(0.0, MAX_DT_SECONDS)
        lastMs = nowMs
        val share = if (timeConstantSeconds <= 0.0) 1.0 else 1.0 - exp(-dt / timeConstantSeconds)
        val nf = normalize(f + diff(t, f) * share)
        filtered = nf
        val a = applied
        if (a == null || abs(diff(nf, a)) > deadbandDeg) applied = nf
        return applied
    }

    /** Forget everything: the next bearing is taken as it is. */
    fun reset() {
        filtered = null
        applied = null
        lastMs = 0L
    }

    companion object {
        /** Time constant of the low-pass filter, seconds. */
        const val TIME_CONSTANT_SECONDS = 1.0

        /** The camera bearing changes only by more than this, degrees. */
        const val DEADBAND_DEG = 1.5

        /** A change of more than this at once is taken without smoothing, degrees. */
        const val RESET_DEG = 45.0

        private const val MAX_DT_SECONDS = 5.0

        fun normalize(deg: Double): Double = ((deg % 360.0) + 360.0) % 360.0

        /** Shortest signed difference [a] - [b] in degrees, -180..180. */
        fun diff(a: Double, b: Double): Double {
            val d = normalize(a - b)
            return if (d > 180.0) d - 360.0 else d
        }
    }
}
