package com.smsoft.carnavigationhelper.nav

/**
 * Tells "the car is driving" from "the car stands" while no trip runs, from the speed of the position fixes. The map then
 * behaves as in a trip (follow camera, speed zoom, car arrow). It switches on at [ON_MPS] and off only after the car stood
 * below [OFF_MPS] for [OFF_HOLD_MS], so a red light or a short stop does not throw the map back to the north-up view.
 * Not thread safe, used from the UI thread.
 */
class FreeDriveDetector(
    private val onMps: Float = ON_MPS,
    private val offMps: Float = OFF_MPS,
    private val offHoldMs: Long = OFF_HOLD_MS,
) {
    var driving: Boolean = false
        private set
    private var slowSince = -1L

    /** A fix with [speedMps] (null = unknown, counts as slow) at [nowMs]. Returns whether the car is driving. */
    fun update(speedMps: Float?, nowMs: Long): Boolean {
        val v = speedMps ?: 0f
        if (v >= onMps) {
            driving = true
            slowSince = -1L
        } else if (driving) {
            if (v >= offMps) {
                slowSince = -1L
            } else {
                if (slowSince < 0) slowSince = nowMs
                if (nowMs - slowSince >= offHoldMs) {
                    driving = false
                    slowSince = -1L
                }
            }
        }
        return driving
    }

    /** No position fixes any more (the app left the front, a trip began): back to standing. */
    fun reset() {
        driving = false
        slowSince = -1L
    }

    companion object {
        const val ON_MPS = 1.4f     // 5 km/h: the car arrow and the follow camera from here
        const val OFF_MPS = 0.8f    // about 3 km/h
        const val OFF_HOLD_MS = 30_000L
    }
}
