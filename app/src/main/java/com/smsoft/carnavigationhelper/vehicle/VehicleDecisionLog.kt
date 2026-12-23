package com.smsoft.carnavigationhelper.vehicle

import java.util.Locale

/**
 * Compact decision log of the vehicle polling guard for the owner's analysis of real drives (lines in files/diag/announce.log, written through
 * the sink of the diag logger; nothing but numbers and short words, no personal data).
 *
 *   `veh-guard: PAUSE parked gps=0.0m/s veh=0.0km/h v12=12.41V still=31s touch=45s`
 *   `veh-guard: LIFT touch gps=0.1m/s veh=- v12=12.60V ...`
 *   `veh-guard: LIFT refused 12V ...`    `veh-guard: PAUSE skipped driving-evidence ...`
 *   `veh: sig=9/12 newest=1s link=CONNECTED parked=0 ref83=0 ref84=2`   (once per 10 s, see [VehicleDiagTicker])
 *
 * Reasons: [PARKED], [V12], [HEADUNIT], [LOCKGATE], [DRIVING_EVIDENCE] (a silence or a refusal that did not happen because the car is driving),
 * and for lifts [TOUCH], [MOVING], [FOCUS], [BUTTON]. The same line is not repeated within [repeatMs] (the 12 V rule is evaluated per Status).
 */
class VehicleDecisionLog(
    private val clock: () -> Long,
    private val sink: (String) -> Unit,
    private val repeatMs: Long = 10_000L,
) {
    private val last = HashMap<String, Long>()

    /** What the guard knew at the decision. Speeds null = none; [stillS] / [touchS] null = unknown. */
    class Context(
        val gpsMps: Float?,
        val vehicleKmh: Float?,
        val v12mV: Int?,
        val stillS: Long?,
        val touchS: Long?,
    )

    @Synchronized
    fun pause(reason: String, c: Context) = emit("PAUSE $reason", c)

    @Synchronized
    fun lift(reason: String, c: Context) = emit("LIFT $reason", c)

    /** A silence or a lift that was asked for and refused / skipped ("LIFT refused 12V", "PAUSE skipped driving-evidence"). */
    @Synchronized
    fun refused(what: String, reason: String, c: Context) = emit("$what refused $reason", c)

    @Synchronized
    fun skipped(what: String, reason: String, c: Context) = emit("$what skipped $reason", c)

    /** Focus and other state changes that are no pause/lift of the parked rule. */
    @Synchronized
    fun note(text: String, c: Context) = emit(text, c)

    private fun emit(what: String, c: Context) {
        val now = clock()
        val prev = last[what]
        if (prev != null && now - prev < repeatMs) return
        last[what] = now
        sink("veh-guard: $what ${context(c)}")
    }

    companion object {
        const val PARKED = "parked"
        const val V12 = "12V"
        const val HEADUNIT = "headunit"
        const val LOCKGATE = "lockgate"
        const val DRIVING_EVIDENCE = "driving-evidence"
        const val TOUCH = "touch"
        const val MOVING = "moving"
        const val FOCUS = "focus"
        const val BUTTON = "button"

        fun context(c: Context): String =
            "gps=${num(c.gpsMps?.toDouble(), 1, "m/s")} veh=${num(c.vehicleKmh?.toDouble(), 1, "km/h")} " +
                "v12=${c.v12mV?.let { String.format(Locale.ROOT, "%.2fV", it / 1000.0) } ?: "-"} " +
                "still=${c.stillS?.let { "${it}s" } ?: "-"} touch=${c.touchS?.let { "${it}s" } ?: "-"}"

        private fun num(v: Double?, decimals: Int, unit: String): String =
            if (v == null) "-" else String.format(Locale.ROOT, "%.${decimals}f%s", v, unit)

        /** The once-per-10-s status line. [newestAgeMs] null = no signal yet. */
        fun statusLine(
            fresh: Int,
            total: Int,
            newestAgeMs: Long?,
            link: LinkState,
            parked: Boolean,
            paused: Boolean,
            ref83: Int,
            ref84: Int,
        ): String =
            "veh: sig=$fresh/$total newest=${newestAgeMs?.let { "${it / 1000}s" } ?: "-"} link=${link.name} " +
                "parked=${if (parked) 1 else 0} paused=${if (paused) 1 else 0} ref83=$ref83 ref84=$ref84"
    }
}
