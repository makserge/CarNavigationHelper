package com.smsoft.carnavigationhelper.nav.ev

import kotlin.math.max
import kotlin.math.min

/**
 * DC power limit of the car by SOC. [upperBoundsFrac] are the upper edges of the SOC bands, [kw] the power in each band.
 * Table values are approximate public figures for planning (design section 3.1); a measured table can replace them.
 */
class ChargeCurve(
    val name: String,
    private val upperBoundsFrac: List<Double>,
    private val kw: List<Double>,
) {
    init {
        require(upperBoundsFrac.size == kw.size && kw.isNotEmpty()) { "bands and powers must match" }
    }

    fun kwAt(soc: Double): Double {
        val s = soc.coerceIn(0.0, 1.0)
        for (i in upperBoundsFrac.indices) {
            if (s < upperBoundsFrac[i] || i == upperBoundsFrac.lastIndex) return kw[i]
        }
        return kw.last()
    }

    companion object {
        private val BANDS = listOf(0.10, 0.30, 0.50, 0.60, 0.70, 0.80, 0.90, 1.00)

        val ID3_77_135 = ChargeCurve("ID.3 77 kWh 135 kW", BANDS, listOf(100.0, 130.0, 115.0, 95.0, 80.0, 65.0, 40.0, 20.0))
        val ID3_77_170 = ChargeCurve("ID.3 77 kWh 170 kW", BANDS, listOf(120.0, 165.0, 140.0, 110.0, 90.0, 70.0, 45.0, 20.0))
        // Approximate: scaled down from the 58 kWh table (the 45 kWh pack charges at up to about 100 kW)
        val ID3_45_100 = ChargeCurve("ID.3 45 kWh 100 kW", BANDS, listOf(75.0, 95.0, 85.0, 70.0, 58.0, 45.0, 30.0, 15.0))
        val ID3_58_120 = ChargeCurve("ID.3 58 kWh 120 kW", BANDS, listOf(90.0, 115.0, 100.0, 85.0, 70.0, 55.0, 35.0, 15.0))

        /** Constant power, for tests and simple cases. */
        fun flat(kw: Double): ChargeCurve = ChargeCurve("flat $kw kW", listOf(1.0), listOf(kw))
    }
}

/** Result of one charging session at a charger. Minutes exclude the fixed plug-in overhead. */
data class ChargeResult(val minutes: Double, val batteryKwh: Double, val gridKwh: Double)

/** Charge time integration (design section 3.1). */
class ChargeModel(private val config: EvConfig = EvConfig()) {

    /** Share of the curve power left at this battery temperature (piecewise linear). */
    fun dcDerate(batteryTempC: Double): Double {
        val t = batteryTempC
        return when {
            t >= 25.0 -> config.dcDerateAt25C
            t >= 15.0 -> lerp(config.dcDerateAt15C, config.dcDerateAt25C, (t - 15.0) / 10.0)
            t >= 5.0 -> lerp(config.dcDerateAt5C, config.dcDerateAt15C, (t - 5.0) / 10.0)
            t >= 0.0 -> lerp(config.dcDerateAt0C, config.dcDerateAt5C, t / 5.0)
            else -> config.dcDerateAt0C
        }
    }

    private fun lerp(a: Double, b: Double, f: Double) = a + (b - a) * f

    /** Rated power of the best point of a charger for the current type, with the shared-site limit applied. */
    fun ratedKw(charger: Charger, dc: Boolean): Double {
        val base = if (dc) charger.maxDcKw else charger.maxAcKw
        val shared = charger.siteSharedKw
        return if (shared != null && charger.pointCount > 1) min(base, config.siteShareFactor * shared) else base
    }

    /** Effective DC power: min(curve x temperature derate, charger kW). */
    fun dcPowerKw(curve: ChargeCurve, soc: Double, batteryTempC: Double, chargerKw: Double): Double =
        min(curve.kwAt(soc) * dcDerate(batteryTempC), chargerKw)

    /** AC power: min(on-board limit, charger kW) x efficiency; flat until 95 percent, then tapered. */
    fun acPowerKw(soc: Double, chargerKw: Double): Double {
        val p = min(config.acMaxKw, chargerKw) * config.acGridEfficiency
        return if (soc >= config.acTaperAboveSoc) p * config.acTaperFactor else p
    }

    /**
     * Integrates in [EvConfig.curveStepFrac] SOC steps: dt = C x step / P(SOC at the middle of the step).
     * Returns zero when [toSoc] is not above [fromSoc] or when the power is zero.
     */
    fun charge(
        vehicle: VehicleProfile,
        dc: Boolean,
        chargerKw: Double,
        fromSoc: Double,
        toSoc: Double,
        batteryTempC: Double = 25.0,
    ): ChargeResult {
        val from = fromSoc.coerceIn(0.0, 1.0)
        val to = toSoc.coerceIn(0.0, 1.0)
        if (to <= from || chargerKw <= 0.0) return ChargeResult(0.0, 0.0, 0.0)
        val c = vehicle.capacityKwh
        var soc = from
        var hours = 0.0
        while (soc < to - 1e-12) {
            val step = min(config.curveStepFrac, to - soc)
            val mid = soc + step / 2.0
            val p = if (dc) dcPowerKw(vehicle.curve, mid, batteryTempC, chargerKw) else acPowerKw(mid, chargerKw)
            if (p <= 0.0) return ChargeResult(Double.POSITIVE_INFINITY, c * (to - from), Double.POSITIVE_INFINITY)
            hours += c * step / p
            soc += step
        }
        val battery = c * (to - from)
        val eff = if (dc) config.dcGridEfficiency else config.acGridEfficiency
        return ChargeResult(hours * 60.0, battery, battery / eff)
    }

    /**
     * One integration pass from [fromSoc] up to [maxToSoc]: [ChargeProfile.at] then gives the result of [charge] for any target in
     * between without integrating again (the planner asks for many targets from the same start).
     */
    fun profile(
        vehicle: VehicleProfile,
        dc: Boolean,
        chargerKw: Double,
        fromSoc: Double,
        maxToSoc: Double,
        batteryTempC: Double = 25.0,
    ): ChargeProfile {
        val from = fromSoc.coerceIn(0.0, 1.0)
        val to = maxToSoc.coerceIn(0.0, 1.0)
        val step = config.curveStepFrac
        val c = vehicle.capacityKwh
        fun power(soc: Double): Double =
            if (chargerKw <= 0.0) 0.0 else if (dc) dcPowerKw(vehicle.curve, soc, batteryTempC, chargerKw) else acPowerKw(soc, chargerKw)
        val n = if (to <= from) 0 else Math.floor((to - from) / step + 1e-9).toInt()
        val h = DoubleArray(n + 1)
        for (k in 1..n) {
            val p = power(from + (k - 0.5) * step)
            h[k] = if (h[k - 1].isInfinite() || p <= 0.0) Double.POSITIVE_INFINITY else h[k - 1] + c * step / p
        }
        return ChargeProfile(c, from, step, h, ::power, if (dc) config.dcGridEfficiency else config.acGridEfficiency)
    }


    /** Battery temperature on arrival at a charger after [driveMinutes] of driving (rough warm-up, design 3.1). */
    fun arrivalBatteryTempC(startTempC: Double, driveMinutes: Double): Double =
        startTempC + min(config.batteryWarmupMaxC, config.batteryWarmupPerMin * max(0.0, driveMinutes))
}

/**
 * The charge time from one start SOC to any target up to a maximum, with one integration pass: [at] gives what
 * [ChargeModel.charge] gives for the same start and target (full steps are summed once, the last partial step is added).
 */
class ChargeProfile internal constructor(
    private val capacityKwh: Double,
    private val from: Double,
    private val step: Double,
    /** hours[k] = hours of the first k full steps (infinite once a step has no power). */
    private val hours: DoubleArray,
    private val powerOfPartial: (Double) -> Double,
    private val gridEfficiency: Double,
) {
    fun at(toSoc: Double): ChargeResult {
        val to = toSoc.coerceIn(0.0, 1.0)
        if (to <= from) return ChargeResult(0.0, 0.0, 0.0)
        val span = to - from
        var k = Math.floor(span / step + 1e-9).toInt().coerceAtMost(hours.size - 1)
        var h = hours[k]
        val rest = span - k * step
        if (rest > 1e-12) {
            val p = powerOfPartial(from + k * step + rest / 2.0)
            h += if (p <= 0.0) Double.POSITIVE_INFINITY else capacityKwh * rest / p
        }
        val battery = capacityKwh * span
        if (h.isInfinite()) return ChargeResult(Double.POSITIVE_INFINITY, battery, Double.POSITIVE_INFINITY)
        return ChargeResult(h * 60.0, battery, battery / gridEfficiency)
    }
}
