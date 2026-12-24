package com.smsoft.carnavigationhelper.nav

import kotlin.math.abs
import kotlin.math.max

/**
 * The distance driven along the route, estimated from positions with a large error (tens of meters, drifting over many
 * seconds). With a known speed the car is moved by its speed and the positions only correct it slowly (a Kalman filter
 * in one dimension). Without a speed the estimate follows the positions only while they really move on.
 * Pure logic, not thread safe.
 */
internal class NoisyProgress {

    var progress = 0.0
        private set
    /** The largest [progress] so far. */
    var farthest = 0.0
        private set

    private var variance = 0.0
    private var timeMs = 0L
    // Driven while the positions were not usable (off route, a pause): the next match may be that much farther away
    var untracked = 0.0
        private set
    private var outliers = 0
    // The latest matches, for telling driving from standing without a speed
    private val recent = ArrayDeque<Pair<Long, Double>>()

    fun reset() {
        progress = 0.0
        farthest = 0.0
        variance = 0.0
        timeMs = 0L
        untracked = 0.0
        outliers = 0
        recent.clear()
    }

    fun start(along: Double, accuracy: Double, atMs: Long) {
        reset()
        progress = along
        farthest = along
        variance = sigma(accuracy).let { it * it }
        timeMs = atMs
    }

    /** [along]: the match of the position on the route. [floor]: the estimate never goes back behind it. */
    fun update(along: Double, accuracy: Double, speedMps: Float?, atMs: Long, onRoute: Boolean, floor: Double) {
        val dt = ((atMs - timeMs) / 1000.0).coerceIn(0.0, 60.0)
        timeMs = atMs
        val v = speedMps?.takeIf { it.isFinite() }?.toDouble()
        if (!onRoute || dt > MAX_STEP_SECONDS) {
            untracked += (v ?: ASSUMED_SPEED_MPS) * dt
            if (!onRoute) {
                outliers = 0
                recent.clear()
                return
            }
        }
        val gap = along - progress
        if (abs(gap) > GATE * accuracy + untracked) {
            // One wild position is ignored, several in a row mean that the estimate is wrong
            if (++outliers >= OUTLIERS_TO_JUMP) {
                val farthestBefore = farthest
                start(max(along, floor), accuracy, atMs)
                farthest = max(farthest, farthestBefore)
                return
            }
        } else {
            outliers = 0
        }
        if (v == null) followPositions(along, accuracy, atMs) else followSpeed(along, accuracy, v, dt)
        progress = max(progress, floor)
        farthest = max(farthest, progress)
    }

    private fun followSpeed(along: Double, accuracy: Double, v: Double, dt: Double) {
        if (untracked > 0.0) {
            variance += untracked * untracked
            untracked = 0.0
        } else {
            // Standing: whatever the positions do, the car does not move
            if (v < STANDING_MPS) return
            progress += v * dt
            val drift = SPEED_ERROR * v + 0.5
            variance += drift * drift * dt
        }
        if (outliers > 0) return
        // Errors that drift are not independent: a position counts less than its accuracy suggests
        val noise = CORRELATION * sigma(accuracy).let { it * it }
        val gain = variance / (variance + noise)
        progress += gain * (along - progress)
        variance *= 1 - gain
    }

    private fun followPositions(along: Double, accuracy: Double, atMs: Long) {
        untracked = 0.0
        recent.addLast(atMs to along)
        while (atMs - recent.first().first > WINDOW_MS) recent.removeFirst()
        if (outliers > 0) return
        val gap = along - progress
        if (along - recent.first().second > MOVED * accuracy) {
            progress += FOLLOW_GAIN * gap
        } else if (abs(gap) > accuracy) {
            // Only what the error does not explain
            progress += if (gap > 0) gap - accuracy else gap + accuracy
        }
    }

    // The accuracy is the radius that holds 68 % of the positions; this is the deviation along one axis
    private fun sigma(accuracy: Double) = accuracy / 1.515

    private companion object {
        const val GATE = 2.0
        const val OUTLIERS_TO_JUMP = 3
        const val STANDING_MPS = 1.0
        const val SPEED_ERROR = 0.1
        const val CORRELATION = 5.0
        const val MAX_STEP_SECONDS = 5.0
        const val ASSUMED_SPEED_MPS = 15.0
        const val WINDOW_MS = 12_000L
        const val MOVED = 2.0
        const val FOLLOW_GAIN = 0.4
    }
}
