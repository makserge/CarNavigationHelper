package com.smsoft.carnavigationhelper.vehicle

/**
 * App-side 12 V rule (2026-12-14, car alarm incident; car-locked-detection 7.3 / 7.5). The adapter's 12 V reading (Status, in the adapter's
 * own millivolts, about 0.3 V under the car's value) is the only passive signal that moves when the car is locked: 14.6 to 15.0 V awake or
 * charging, about 13.2 V within 10 s after the lock, 12.2 to 12.7 V after a few minutes. It can prove "not awake", never "unlocked". So it is
 * only ever a block, never a permit: it silences the polling (same path as a focus loss / the parked dead-man) and only a real touch together
 * with a healthy 12 V lifts it again.
 *
 * Silence when [LOW_MV] is undercut, or when the voltage fell by more than [FALL_MV] within [FALL_WINDOW_MS] from the last value at or above
 * [RESUME_MV], EXCEPT while fresh charging evidence exists (a charging car keeps ECUs and the 12 V network up, also locked and at 13.4 V; then only
 * the 30 s parked rule limits the polling). Resume needs [RESUME_MV] or fresh charging evidence.
 */
class TwelveVoltRule(private val clock: () -> Long) {
    // The last sample at or above RESUME_MV: its value and the time it arrived
    private var highMv = 0
    private var highAtMs = Long.MIN_VALUE

    /** Feeds one Status sample; true = silence the polling now. An invalid sample (0 or 0xFFFF: sensor fault, no reading) decides nothing. */
    @Synchronized
    fun onSample(mv: Int, charging: Boolean): Boolean {
        if (!valid(mv)) return false
        val now = clock()
        if (mv >= RESUME_MV) {
            highMv = mv
            highAtMs = now
        }
        if (charging) return false
        if (mv < LOW_MV) return true
        return highAtMs != Long.MIN_VALUE && now - highAtMs <= FALL_WINDOW_MS && highMv - mv > FALL_MV
    }

    companion object {
        /** Below this the car is not awake (the locked plateau is 13.2 V). */
        const val LOW_MV = 13_700

        /** Resume threshold and the reference level of the fall rule (the adapter's DC-DC "on" level). */
        const val RESUME_MV = 14_000

        /** A fall of more than this ... */
        const val FALL_MV = 1_000

        /** ... within this time, measured from the last value at or above [RESUME_MV]. */
        const val FALL_WINDOW_MS = 30_000L

        /** Charging evidence: HV power into the pack of at least this many kW ... */
        const val CHARGING_KW = 1.0

        /** ... received within this time. */
        const val CHARGING_EVIDENCE_MS = 10_000L

        fun valid(mv: Int): Boolean = mv in 1 until 0xFFFF

        /** Resume only with a known healthy 12 V, or with fresh charging evidence. An unknown or invalid reading does not allow it. */
        fun resumeOk(mv: Int?, charging: Boolean): Boolean = charging || (mv != null && valid(mv) && mv >= RESUME_MV)
    }
}

/** Fresh charging evidence from the data store: HV power of at least [TwelveVoltRule.CHARGING_KW] into the pack (negative), received within 10 s. */
object ChargingEvidence {
    fun fresh(signals: Map<Int, SignalState>, nowMs: Long): Boolean {
        val s = signals[SignalIds.HV_POWER] ?: return false
        if (s.state != QualityState.VALID || s.linkLost) return false
        val kw = s.physical ?: return false
        val age = s.ageMs(nowMs) ?: return false
        return kw <= -TwelveVoltRule.CHARGING_KW && age <= TwelveVoltRule.CHARGING_EVIDENCE_MS
    }
}
