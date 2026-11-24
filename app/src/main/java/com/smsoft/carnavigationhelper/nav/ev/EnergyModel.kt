package com.smsoft.carnavigationhelper.nav.ev

import com.smsoft.carnavigationhelper.nav.Route
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.min

/** The car: mass, drag, battery and charge curve. Editable profile of design section 2.2. */
data class VehicleProfile(
    val name: String,
    /** Usable battery capacity in kWh at SoH 1.0. */
    val usableKwh: Double,
    val kerbKg: Double,
    val driverKg: Double = 80.0,
    val payloadKg: Double = 0.0,
    /** Rolling resistance: 0.009 summer tyres, 0.011 winter tyres. */
    val crr: Double = 0.009,
    /** Drag area in m2 (0.267 x 2.36, approximate). */
    val cdA: Double = 0.63,
    val heatPump: Boolean = false,
    val soh: Double = 1.0,
    val curve: ChargeCurve,
) {
    val massKg: Double get() = kerbKg + driverKg + payloadKg
    val capacityKwh: Double get() = usableKwh * soh

    companion object {
        /** ID.3 Pure, 45 kWh NET usable (48 gross), 100 kW class. */
        fun id3Pure45(): VehicleProfile = VehicleProfile("ID.3 45", 45.0, 1700.0, curve = ChargeCurve.ID3_45_100)

        /** ID.3 Pro, 58 kWh NET usable (62 gross), 120 kW class: the default. */
        fun id3Pure58(): VehicleProfile = VehicleProfile("ID.3 58", 58.0, 1800.0, curve = ChargeCurve.ID3_58_120)

        /** ID.3 Pro S, 77 kWh NET usable (82 gross), 135 kW class. */
        fun id3Pro77(): VehicleProfile = VehicleProfile("ID.3 77", 77.0, 1900.0, curve = ChargeCurve.ID3_77_135)

        /** ID.3 77 kWh, 170 kW class (Pro S and newer). */
        fun id3ProS77(): VehicleProfile = VehicleProfile("ID.3 77 (170 kW)", 77.0, 1900.0, curve = ChargeCurve.ID3_77_170)
    }
}

/** Hook for the calibration table of design section 2.5 (nine buckets of speed band and temperature band). */
interface CalibrationProvider {
    /** Multiplier on the model energy, measured / predicted. 1.0 means uncalibrated. */
    fun factor(speedKmh: Double, tempC: Double): Double

    /** Relative standard deviation of the prediction. */
    fun sigmaRel(): Double
}

object NoCalibration : CalibrationProvider {
    override fun factor(speedKmh: Double, tempC: Double): Double = 1.0
    override fun sigmaRel(): Double = 0.10
}

enum class SpeedBand { SLOW, MEDIUM, FAST }

enum class TempBand { COLD, MILD, WARM }

/** Table of nine bucket factors, clamped to 0.75..1.40; missing buckets use 1.0. */
class CalibrationTable(
    private val factors: Map<Pair<SpeedBand, TempBand>, Double> = emptyMap(),
    private val sigma: Double = 0.10,
) : CalibrationProvider {
    override fun factor(speedKmh: Double, tempC: Double): Double {
        val sb = when {
            speedKmh < 60.0 -> SpeedBand.SLOW
            speedKmh <= 100.0 -> SpeedBand.MEDIUM
            else -> SpeedBand.FAST
        }
        val tb = when {
            tempC < 5.0 -> TempBand.COLD
            tempC <= 18.0 -> TempBand.MILD
            else -> TempBand.WARM
        }
        return (factors[sb to tb] ?: 1.0).coerceIn(0.75, 1.40)
    }

    override fun sigmaRel(): Double = sigma
}

/**
 * Cumulative energy and time along a route, in meters of the route shape. Any stretch costs O(log n).
 * [plannedKwh] adds the safety margins of design section 2.6.
 */
class RouteEnergyProfile(
    val totalM: Double,
    private val cumM: DoubleArray,
    private val cumWh: DoubleArray,
    private val cumS: DoubleArray,
    val elevationKnown: Boolean,
    val sigmaRel: Double,
    private val config: EvConfig,
) {
    private fun at(arr: DoubleArray, s: Double): Double {
        if (cumM.size < 2) return 0.0
        val x = s.coerceIn(0.0, cumM.last())
        var lo = 0
        var hi = cumM.size - 1
        while (hi - lo > 1) {
            val mid = (lo + hi) ushr 1
            if (cumM[mid] <= x) lo = mid else hi = mid
        }
        val span = cumM[hi] - cumM[lo]
        val f = if (span <= 0.0) 0.0 else (x - cumM[lo]) / span
        return arr[lo] + f * (arr[hi] - arr[lo])
    }

    fun cumulativeWh(s: Double): Double = at(cumWh, s)

    /** Mean energy in kWh between two along-route positions (no margin). */
    fun meanKwh(fromM: Double, toM: Double): Double = (at(cumWh, toM) - at(cumWh, fromM)) / 1000.0

    fun cumulativeSeconds(s: Double): Double = at(cumS, s)

    fun seconds(fromM: Double, toM: Double): Double = at(cumS, toM) - at(cumS, fromM)

    /** Margin that does not depend on the mean: elevation guess when no heights are known. */
    fun elevationMarginKwh(distM: Double): Double {
        if (elevationKnown || distM <= 0.0) return 0.0
        return config.elevationMissingKwhPer100Km * distM / 100_000.0 +
            config.elevationSigmaKwh * min(1.0, distM / 50_000.0)
    }

    /** Planned energy: E_mean x (1 + z x sigma) + elevation margin. */
    fun plannedKwh(fromM: Double, toM: Double): Double =
        meanKwh(fromM, toM) * (1.0 + config.z * sigmaRel) + elevationMarginKwh(toM - fromM)
}

/** Physics-based consumption model (design section 2). */
class EnergyModel(
    val vehicle: VehicleProfile,
    val config: EvConfig = EvConfig(),
    val calibration: CalibrationProvider = NoCalibration,
) {
    /** Drivetrain efficiency: [EvConfig.etaDriveLow] below 50 km/h, [EvConfig.etaDriveHigh] from 100 km/h, linear between. */
    fun etaDrive(speedMps: Double): Double {
        val kmh = speedMps * 3.6
        val f = ((kmh - 50.0) / 50.0).coerceIn(0.0, 1.0)
        return config.etaDriveLow + f * (config.etaDriveHigh - config.etaDriveLow)
    }

    /** Heating or cooling power in kW at the outside temperature. */
    fun hvacKw(tempC: Double): Double {
        val heat = min(config.hvacMaxKw, max(0.0, config.heatBelowC - tempC) * config.heatKwPerDeg)
        val heating = if (vehicle.heatPump) heat else heat * config.resistiveFactor
        val cooling = max(0.0, tempC - config.coolAboveC) * config.coolKwPerDeg
        return heating + cooling
    }

    /** Multiplier for a cold battery. */
    fun coldBatteryFactor(batteryTempC: Double): Double = when {
        batteryTempC >= 15.0 -> 1.0
        batteryTempC >= 5.0 -> 1.0 + (config.coldFactorAt5C - 1.0) * (15.0 - batteryTempC) / 10.0
        batteryTempC >= -5.0 -> config.coldFactorAt5C +
            (config.coldFactorAtMinus5C - config.coldFactorAt5C) * (5.0 - batteryTempC) / 10.0
        else -> config.coldFactorAtMinus5C
    }

    /** Mean energy in Wh taken from the battery for one segment (negative never: regeneration is floored at zero). */
    fun segmentWh(distM: Double, speedMps: Double, dhM: Double, tempC: Double, batteryTempC: Double = tempC): Double {
        if (distM <= 0.0) return 0.0
        val v = max(speedMps, 0.5)
        val m = vehicle.massKg
        val rho = 353.0 / (tempC + 273.15)
        val rolling = m * config.gravity * vehicle.crr * distM
        val aero = 0.5 * rho * vehicle.cdA * v * v * distM
        val potential = m * config.gravity * dhM
        val eta = etaDrive(v)
        val traction = if (potential >= 0.0) {
            (rolling + aero + potential) / eta
        } else {
            max(0.0, (rolling + aero) / eta + potential * config.etaRegen)
        }
        val auxJ = (config.baseAuxKw + hvacKw(tempC)) * 1000.0 * (distM / v)
        val wh = (traction + auxJ) / 3600.0
        return wh * coldBatteryFactor(batteryTempC) * calibration.factor(v * 3.6, tempC)
    }

    /** Mean kWh for a flat stretch, for example a detour to a charger. */
    fun flatKwh(distM: Double, speedKmh: Double, tempC: Double, batteryTempC: Double = tempC): Double =
        segmentWh(distM, speedKmh / 3.6, 0.0, tempC, batteryTempC) / 1000.0

    /** Relative uncertainty: calibrated (not below the minimum) plus the penalties for guessed inputs. */
    fun sigmaRel(tempIsGuess: Boolean, socIsManual: Boolean): Double =
        max(config.sigmaRelMin, calibration.sigmaRel()) +
            (if (tempIsGuess) config.sigmaTempGuessAdd else 0.0) +
            (if (socIsManual) config.sigmaManualSocAdd else 0.0)

    /**
     * Cuts the route into segments (one per maneuver, split at [EvConfig.segmentSplitM]) and builds prefix sums.
     * The speed of a maneuver is its length over its time, capped at [maxCruiseKmh]. [elevationM], when given, has one
     * height per shape point; otherwise the profile reports [RouteEnergyProfile.elevationKnown] = false.
     */
    fun buildProfile(
        route: Route,
        tempC: Double,
        batteryTempC: Double = tempC,
        maxCruiseKmh: Double = config.maxCruiseKmh,
        elevationM: List<Double>? = null,
        sigmaRel: Double = sigmaRel(tempIsGuess = false, socIsManual = false),
    ): RouteEnergyProfile {
        val index = RouteIndex(route.shape)
        val shapeLen = index.totalM
        val elevOk = elevationM != null && elevationM.size == route.shape.size && elevationM.size >= 2
        fun height(s: Double): Double {
            if (!elevOk) return 0.0
            return index.interpolate(s) { elevationM!![it] }
        }

        val items: List<Pair<Double, Double>> = route.maneuvers
            .filter { it.lengthMeters > 0.0 }
            .map { it.lengthMeters to it.timeSeconds }
            .ifEmpty { listOf(route.distanceMeters to route.durationSeconds) }
        val sumLen = items.sumOf { it.first }
        val cm = ArrayList<Double>()
        val cw = ArrayList<Double>()
        val cs = ArrayList<Double>()
        cm.add(0.0); cw.add(0.0); cs.add(0.0)
        if (shapeLen > 0.0 && sumLen > 0.0) {
            val ratio = shapeLen / sumLen
            val cap = max(config.minSpeedKmh, maxCruiseKmh) / 3.6
            var s0 = 0.0
            for ((len, time) in items) {
                val shapeSeg = len * ratio
                val n = max(1, ceil(shapeSeg / config.segmentSplitM).toInt())
                val raw = if (len > 0.0 && time > 0.0) len / time else config.unknownSpeedKmh / 3.6
                val v = raw.coerceIn(config.minSpeedKmh / 3.6, cap)
                for (k in 0 until n) {
                    val a = s0 + shapeSeg * k / n
                    val b = s0 + shapeSeg * (k + 1) / n
                    val d = b - a
                    val wh = segmentWh(d, v, height(b) - height(a), tempC, batteryTempC)
                    cm.add(b)
                    cw.add(cw.last() + wh)
                    cs.add(cs.last() + d / v)
                }
                s0 += shapeSeg
            }
        }
        return RouteEnergyProfile(
            totalM = cm.last(),
            cumM = cm.toDoubleArray(),
            cumWh = cw.toDoubleArray(),
            cumS = cs.toDoubleArray(),
            elevationKnown = elevOk,
            sigmaRel = sigmaRel,
            config = config,
        )
    }
}
