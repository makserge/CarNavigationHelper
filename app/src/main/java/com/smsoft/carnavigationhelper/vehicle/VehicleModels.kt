package com.smsoft.carnavigationhelper.vehicle

import kotlin.math.abs
import kotlin.math.roundToInt

// Pure display models of the Charge and Battery tabs (change spec 2026-12-08, section C.3). No Android types; unit-tested.

object ChargingModel {
    /** HV current below this (negative = into the pack) counts as charging, in A. */
    const val CURRENT_LIMIT_A = -1.0

    /** A speed above this means driving (regen), not charging, in km/h. */
    const val MOVING_KMH = 1.0

    /** Charging: more than 1 A into the pack and not moving. [speedKmh] null = not VALID, which does not rule charging out. */
    fun isCharging(hvCurrentA: Double?, speedKmh: Double?): Boolean {
        if (hvCurrentA == null || hvCurrentA >= CURRENT_LIMIT_A) return false
        return speedKmh == null || speedKmh <= MOVING_KMH
    }
}

enum class CableState { PLUGGED, NOT_PLUGGED, UNKNOWN }

object CableModel {
    // Candidate thresholds: one cable seen (1938 mV), idle 4656 mV, CCS not seen. Between the two nothing is claimed
    const val PLUGGED_BELOW_MV = 3500.0
    const val UNPLUGGED_ABOVE_MV = 4300.0

    fun state(proximityMv: Double?): CableState = when {
        proximityMv == null -> CableState.UNKNOWN
        proximityMv < PLUGGED_BELOW_MV -> CableState.PLUGGED
        proximityMv > UNPLUGGED_ABOVE_MV -> CableState.NOT_PLUGGED
        else -> CableState.UNKNOWN
    }
}

object ChargerOutputModel {
    /** DC charging and idle show 0 A at the OBC: no output is shown below this current, in A. */
    const val MIN_CURRENT_A = 0.5

    /** The on-board charger's DC output in kW: 0.0 while the current is under [MIN_CURRENT_A] (both inputs were read), null when an input is missing. */
    fun kw(obcCurrentA: Double?, obcVoltageV: Double?): Double? {
        if (obcCurrentA == null || obcVoltageV == null) return null
        if (obcCurrentA < MIN_CURRENT_A) return 0.0
        return obcCurrentA * obcVoltageV / 1000.0
    }
}

// Mean of the valid CHARGE_POWER values of the last [windowMs]; the Charge tab feeds it with every redraw
class ChargePowerAverager(private val windowMs: Long = 60_000) {
    private val samples = ArrayDeque<Pair<Long, Double>>()

    /** [kw] null (not VALID) adds nothing. Samples must come in time order. */
    fun add(nowMs: Long, kw: Double?) {
        if (kw != null) samples.addLast(nowMs to kw)
        trim(nowMs)
    }

    fun mean(nowMs: Long): Double? {
        trim(nowMs)
        return if (samples.isEmpty()) null else samples.sumOf { it.second } / samples.size
    }

    fun clear() = samples.clear()

    private fun trim(nowMs: Long) {
        while (samples.isNotEmpty() && nowMs - samples.first().first > windowMs) samples.removeFirst()
    }
}

object TimeToFullModel {
    const val MIN_POWER_KW = 0.5
    const val ROUND_MIN = 5

    /** The capacity the time is based on: ENERGY_NOW / SOC_display when both are usable, else the preset (plan 4.4.6). */
    fun capacityKwh(energyNowKwh: Double?, socDisplayPct: Double?, presetKwh: Double): Double =
        if (energyNowKwh != null && socDisplayPct != null && socDisplayPct >= 5.0 && energyNowKwh > 0.0) {
            energyNowKwh / (socDisplayPct / 100.0)
        } else {
            presetKwh
        }

    /**
     * Minutes to 100 %, rounded to 5 min; null when there is no basis: SOC or power missing, power under 0.5 kW. The power is
     * the mean of CHARGE_POWER, capped at the charge limit times the HV voltage when both are known. No taper model.
     */
    fun minutes(
        socDisplayPct: Double?,
        capacityKwh: Double,
        meanPowerKw: Double?,
        limitA: Double?,
        hvVoltageV: Double?,
    ): Int? {
        if (socDisplayPct == null || meanPowerKw == null) return null
        var power = meanPowerKw
        if (limitA != null && hvVoltageV != null) power = minOf(power, limitA * hvVoltageV / 1000.0)
        if (power < MIN_POWER_KW) return null
        val energy = (100.0 - socDisplayPct).coerceAtLeast(0.0) / 100.0 * capacityKwh
        val minutes = energy / power * 60.0
        return (minutes / ROUND_MIN).roundToInt() * ROUND_MIN
    }

    /** "~2:30" with the unit "h", under one hour "~45" with "min". */
    fun text(minutes: Int): Pair<String, Boolean> =
        if (minutes < 60) "~$minutes" to true else "~%d:%02d".format(minutes / 60, minutes % 60) to false
}

enum class HeatLevel { UNREAD, NEUTRAL, BELOW, BELOW_STRONG, ABOVE, ABOVE_STRONG, OUTLIER, FAR }

// What the Cells page computes from the 108 cells of a check. Cell numbers count from 1 (DID 1E40 = cell 1)
data class CellStats(
    val readCount: Int,
    val medianMv: Double,
    val minMv: Int,
    val minCell: Int,
    val maxMv: Int,
    val maxCell: Int,
    val meanMv: Double,
    val sumV: Double,
    val outliers: List<Int>,
) {
    val spreadMv: Int get() = maxMv - minMv

    fun heat(mv: Int?): HeatLevel {
        if (mv == null) return HeatLevel.UNREAD
        val d = mv - medianMv
        return when {
            abs(d) > FAR_MV -> HeatLevel.FAR
            abs(d) > OUTLIER_MV -> HeatLevel.OUTLIER
            abs(d) < NEUTRAL_MV -> HeatLevel.NEUTRAL
            d < 0 -> if (mv <= minMv + spreadMv / 4.0) HeatLevel.BELOW_STRONG else HeatLevel.BELOW
            else -> if (mv >= maxMv - spreadMv / 4.0) HeatLevel.ABOVE_STRONG else HeatLevel.ABOVE
        }
    }

    companion object {
        const val NEUTRAL_MV = 2.0
        const val OUTLIER_MV = 30.0
        const val FAR_MV = 60.0
        const val OUTLIERS_SHOWN = 4

        // Null when no cell was read
        fun of(cells: List<Int?>): CellStats? {
            val read = cells.withIndex().filter { it.value != null }.map { it.index + 1 to it.value!! }
            if (read.isEmpty()) return null
            val sorted = read.map { it.second }.sorted()
            val n = sorted.size
            val median = if (n % 2 == 1) sorted[n / 2].toDouble() else (sorted[n / 2 - 1] + sorted[n / 2]) / 2.0
            val lowest = read.minBy { it.second } // first of equals
            val highest = read.maxBy { it.second }
            return CellStats(
                readCount = n,
                medianMv = median,
                minMv = lowest.second,
                minCell = lowest.first,
                maxMv = highest.second,
                maxCell = highest.first,
                meanMv = sorted.sum().toDouble() / n,
                sumV = sorted.sum() / 1000.0,
                outliers = read.filter { abs(it.second - median) > OUTLIER_MV }.map { it.first },
            )
        }
    }
}
