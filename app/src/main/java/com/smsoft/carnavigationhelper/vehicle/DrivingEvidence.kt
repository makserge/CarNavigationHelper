package com.smsoft.carnavigationhelper.vehicle

/** The vehicle's own speed as evidence that the car is moving (pure, tested). */
object DrivingEvidence {
    /** A SPEED value older than this does not count (the DRIVING batch refreshes it about every 2 to 7 s). */
    const val FRESH_MS = 12_000L

    /** Speed in km/h from a fresh, valid SPEED signal, else null. */
    fun kmh(signals: Map<Int, SignalState>, nowMs: Long): Float? {
        val s = signals[SignalIds.SPEED] ?: return null
        if (s.state != QualityState.VALID || s.linkLost) return null
        val v = s.physical ?: return null
        val age = s.ageMs(nowMs) ?: return null
        if (age > FRESH_MS) return null
        return v.toFloat()
    }
}
