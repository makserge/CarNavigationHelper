package com.smsoft.carnavigationhelper.nav

/**
 * Between two navigation positions (one per second, sometimes stale for seconds) the car arrow is moved along the
 * route by speed and acceleration, so it glides instead of stepping 15-25 m (pure, unit-tested).
 */
object ArrowDeadReckon {
    /** No prediction further than this after the last fix (s): a lost fix must not carry the arrow away. */
    const val MAX_AGE_S = 3.0

    /** Where the car should be along the route now: [progressM] at [fixMs]. */
    fun predictedProgress(progressM: Double, fixMs: Long, nowMs: Long, speedMps: Double, accelMps2: Double, totalM: Double): Double {
        val age = ((nowMs - fixMs) / 1000.0).coerceIn(0.0, MAX_AGE_S)
        // the cap of CameraLead.MAX_LEAD_S also bounds acceleration based growth
        val ahead = CameraLead.leadMeters(speedMps, accelMps2, minOf(age, CameraLead.MAX_LEAD_S + 0.5))
        return (progressM + ahead).coerceIn(0.0, totalM.coerceAtLeast(0.0))
    }

    /**
     * The displayed progress moves toward [target] with a limited rate: forward at most (1.5 x speed + [CATCH_UP_MPS]),
     * back at most half the speed, so a late fix or a snap makes the arrow glide, not teleport. A gap over [TELEPORT_M]
     * (new route, real jump) is taken at once.
     */
    fun follow(displayed: Double, target: Double, dtS: Double, speedMps: Double): Double {
        val dt = dtS.coerceIn(0.0, 1.0)
        val gap = target - displayed
        if (kotlin.math.abs(gap) > TELEPORT_M) return target
        val v = speedMps.coerceAtLeast(0.0)
        val maxFwd = (1.5 * v + CATCH_UP_MPS) * dt
        val maxBack = 0.5 * v * dt
        return displayed + gap.coerceIn(-maxBack, maxFwd)
    }

    const val CATCH_UP_MPS = 12.0
    const val TELEPORT_M = 250.0
}
