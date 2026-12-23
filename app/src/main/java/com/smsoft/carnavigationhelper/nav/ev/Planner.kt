package com.smsoft.carnavigationhelper.nav.ev

import com.smsoft.carnavigationhelper.nav.Route
import com.smsoft.carnavigationhelper.nav.RoutePoint
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/** The plan types in the order the choice shows them: the cheapest first, and it is the default. */
enum class PlanMode {
    CHEAPEST, FASTEST, FEWEST_STOPS;

    companion object {
        val DEFAULT = CHEAPEST
        val ordered: List<PlanMode> get() = entries.toList()
    }
}

/** User inputs of a plan. Null numbers fall back to [EvConfig]. SOC values are fractions 0..1. */
data class PlanOptions(
    val startSocFrac: Double,
    val vehicle: VehicleProfile = VehicleProfile.id3Pure58(),
    val mode: PlanMode = PlanMode.FASTEST,
    /** Position along the route where the plan starts; 0 for a new trip, larger for a replan. */
    val startAlongM: Double = 0.0,
    val reserveDestFrac: Double? = null,
    val reserveStopFrac: Double? = null,
    val maxChargeFrac: Double? = null,
    val maxCruiseKmh: Double? = null,
    /** Outside temperature; null means unknown (default temperature and a wider margin). */
    val tempC: Double? = null,
    val batteryTempC: Double? = null,
    val includeAc: Boolean = false,
    /** True when the SOC was typed in by hand (wider margin). */
    val socIsManual: Boolean = false,
    val valueOfTimeEurPerHour: Double? = null,
    /** The user's home electricity price (EUR/kWh) for the battery energy the trip uses; null = the default tariff AC price. */
    val homePriceEurPerKwh: Double? = null,
    val prefs: OperatorPreferences = OperatorPreferences.NONE,
    val calibration: CalibrationProvider = NoCalibration,
    /** One height in meters per route shape point, when known. */
    val elevationM: List<Double>? = null,
    /** Cancellation checkpoint and stage report of a running plan; not part of the plan inputs. */
    val hooks: PlanHooks = PlanHooks.NONE,
)

/** What the planner reports while it runs. */
enum class EvStage { POSITION, ROUTE, SOC, CHARGERS, STOPS }

/**
 * [cancel] is called at checkpoints of the blocking work and throws when the plan is not wanted any more; [stage] says what is computed.
 */
class PlanHooks(val cancel: () -> Unit = {}, val stage: (EvStage) -> Unit = {}) {
    companion object {
        val NONE = PlanHooks()
    }
}

data class PlanStop(
    val charger: Charger,
    val alongM: Double,
    val arrivalSocFrac: Double,
    /** SOC the plan charges to. */
    val departureSocFrac: Double,
    /** Time spent charging only. */
    val chargeMinutes: Double,
    /** Charging plus plug-in overhead plus the detour to and from the charger. */
    val stopMinutes: Double,
    val gridKwh: Double,
    val ratedKw: Double,
    val dc: Boolean,
    val cost: StopCost,
    val operatorMode: OperatorMode,
    val batteryTempOnArrivalC: Double,
    /** The user's maximum charge target of this plan (fraction). */
    val userLimitFrac: Double = 1.0,
    /** Part of [chargeMinutes] spent above [userLimitFrac] (the slow end of the charge curve); 0 when the stop stays below it. */
    val minutesAboveLimit: Double = 0.0,
    /** True for the last stop before the destination. */
    val lastStop: Boolean = false,
) {
    /** Shown as "price estimated" next to the cost. */
    val priceEstimated: Boolean get() = cost.priceEstimated

    /** The stop charges above the user's maximum charge target ("fewest stops" final charge, or a plan that needs it). */
    val aboveLimit: Boolean get() = departureSocFrac > userLimitFrac + 1e-6
}

/** Where the price of the battery energy used by the trip comes from. */
enum class EnergyPriceSource { HOME, DEFAULT_TARIFF, BUILTIN }

data class PlanLeg(
    val fromAlongM: Double,
    val toAlongM: Double,
    val distanceM: Double,
    val driveMinutes: Double,
    /** Mean energy of the leg (without margins). */
    val energyKwh: Double,
    /** Energy the plan reserves for the leg (with margins). */
    val plannedKwh: Double,
    val startSocFrac: Double,
    val arrivalSocFrac: Double,
    /** Index in [PlanResult.stops] of the stop that ends this leg, or null for the destination. */
    val toStopIndex: Int?,
)

data class PlanTotals(
    val distanceM: Double,
    val driveMinutes: Double,
    val stopMinutes: Double,
    val totalMinutes: Double,
    val energyKwh: Double,
    val cost: Double,
    val stopsWithEstimatedPrice: Int,
    /** Battery energy used by the trip itself: (start SOC - destination SOC) x capacity. Negative when the plan arrives fuller than it started. */
    val batteryDeltaKwh: Double = 0.0,
    /** Price assumed for [batteryDeltaKwh] (EUR/kWh): the home electricity price, else the default tariff AC price, else the built-in AC fallback. */
    val energyPriceEurPerKwh: Double = 0.0,
    /** True when [energyPriceEurPerKwh] is the built-in fallback, not a price the user entered. */
    val energyPriceEstimated: Boolean = false,
    val energyPriceSource: EnergyPriceSource = if (energyPriceEstimated) EnergyPriceSource.BUILTIN else EnergyPriceSource.DEFAULT_TARIFF,
) {
    /** True when at least one stop price is estimated: show "cost incomplete" or "by your tariffs". */
    val costIncomplete: Boolean get() = stopsWithEstimatedPrice > 0

    /** Value of the battery energy used (the part not bought at the stops). */
    val energyValueEur: Double get() = batteryDeltaKwh * energyPriceEurPerKwh

    /** Charging stops plus the value of the battery used. */
    val totalEur: Double get() = cost + energyValueEur

    /** Total cost per 100 km, or null for a zero distance. */
    val eurPer100Km: Double? get() = if (distanceM > 0.0) totalEur / (distanceM / 1000.0) * 100.0 else null

    companion object {
        val EMPTY = PlanTotals(0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0)
    }
}

enum class PlanStatus { OK, TIGHT, NO_CHARGER_REACHABLE, INVALID_INPUT }

enum class WarningCode {
    ELEVATION_MISSING, TEMPERATURE_GUESSED, SOC_MANUAL, TIGHT_PLAN, PRICE_ESTIMATED, AC_STOP, PRECONDITION_HINT,
    AVOIDED_OPERATOR_USED,
    /** A stop charges above the user's maximum charge target (the plan needs it, or the plan type asks for it). */
    HIGH_CHARGE_TARGET,
}

data class PlanWarning(val code: WarningCode, val message: String)

/** Why no plan exists, and what would help. */
data class PlanFailure(
    val message: String,
    /** Farthest point of the route reachable with every possible charge, in meters along the route. */
    val farthestReachableAlongM: Double,
    /** SOC needed when leaving the last reachable point to get to the next charger or the destination. Above 1 = impossible. */
    val neededDepartureSocFrac: Double,
    /** Chargers (any power, any operator) around the farthest reachable point. */
    val nearestChargers: List<Charger>,
)

data class PlanResult(
    val status: PlanStatus,
    val legs: List<PlanLeg>,
    val stops: List<PlanStop>,
    val totals: PlanTotals,
    val warnings: List<PlanWarning>,
    val failure: PlanFailure? = null,
) {
    val ok: Boolean get() = status == PlanStatus.OK || status == PlanStatus.TIGHT
}

/**
 * EV route planner (design section 5): dynamic programming over corridor chargers ordered by distance along the base
 * route. The state is the arrival SOC at a charger (2 percent buckets); the mode only changes the objective.
 * Pure Kotlin, no Android.
 */
open class Planner(private val config: EvConfig = EvConfig()) {
    private val corridor = Corridor(config)
    private val charging = ChargeModel(config)
    private val costFn = CostFunction(config)

    /** Replan from the car's current [position] and SOC: the same algorithm with the route start moved. */
    fun replan(
        route: Route,
        source: ChargerSource,
        options: PlanOptions,
        position: RoutePoint,
        currentSocFrac: Double,
    ): PlanResult {
        val pr = RouteIndex(route.shape).project(position)
        return plan(route, source, options.copy(startSocFrac = currentSocFrac, startAlongM = pr.alongM))
    }

    open fun plan(route: Route, source: ChargerSource, options: PlanOptions): PlanResult {
        if (route.shape.size < 2) return invalid("The route has no shape.")
        if (!options.startSocFrac.isFinite() || options.startSocFrac <= 0.0 || options.startSocFrac > 1.0) return invalid("Start SOC must be above 0 and at most 100 percent.")
        // Everything but the mode is the same for the three plan types: the profile, the candidates and the extraction are kept
        val key = options.copy(mode = PlanMode.FASTEST, hooks = PlanHooks.NONE)
        val prep = synchronized(this) {
            prepared?.takeIf { it.route === route && it.source === source && it.key == key }
                ?: prepare(route, source, options, key).also { prepared = it }
        }
        synchronized(prep) { prep.results[options.mode] }?.let { return it }
        val ctx = prep.ctx

        val floor = config.hardFloorFrac
        val userStop = max(floor, options.reserveStopFrac ?: config.reserveStopFrac)
        val userDest = max(floor, options.reserveDestFrac ?: config.reserveDestFrac)
        val userCap = min(1.0, options.maxChargeFrac ?: config.maxChargeFrac)
        // "Fewest stops" may charge the LAST stop before the destination above the user's limit (owner decision 2026-12-17);
        // every other stop, and every stop of the other plan types, keeps the limit
        val finalCap = if (options.mode == PlanMode.FEWEST_STOPS) max(userCap, min(1.0, config.fewestStopsMaxChargeFrac)) else userCap
        val attempts = ArrayList<Attempt>()
        // Every reserve level is tried at the cap first, then at the higher charge choices (80, 90, 100 percent: an emergency fallback,
        // graduated so the slow top band is only paid for as far as needed), and only then are the reserves lowered
        val fallbackCaps = if (userCap >= 1.0 - 1e-9) emptyList()
        else MaxCharge.CHOICES.map { it / 100.0 }.filter { it > userCap + 1e-9 && it < 1.0 - 1e-9 } + 1.0
        fun withCaps(stop: Double, dest: Double, ac: Boolean, tight: Boolean) {
            attempts.add(Attempt(stop, dest, config.corridorWidthKm, config.sparseWidthKm, ac, tight, userCap, finalCap))
            for (c in fallbackCaps) attempts.add(Attempt(stop, dest, config.corridorWidthKm, config.sparseWidthKm, ac, tight, c, max(c, finalCap)))
        }
        withCaps(userStop, userDest, options.includeAc, false)
        if (userStop > floor || userDest > floor) withCaps(floor, floor, options.includeAc, true)
        attempts.add(Attempt(floor, floor, config.fallbackWidthKm, config.fallbackWidthKm, true, true, 1.0, 1.0))

        val hooks = options.hooks
        for (a in attempts) {
            hooks.cancel()
            val cands = synchronized(prep) { prep.cands[CandKey(a.widthKm, a.sparseKm, a.includeAc)] } ?: run {
                hooks.stage(EvStage.CHARGERS)
                candidates(ctx, source, a, hooks).also { synchronized(prep) { prep.cands[CandKey(a.widthKm, a.sparseKm, a.includeAc)] = it } }
            }
            hooks.stage(EvStage.STOPS)
            val sol = Solver(ctx, a, cands, options.mode, hooks).solve() ?: continue
            return buildResult(ctx, a, sol, userCap).also { r -> synchronized(prep) { prep.results[options.mode] = r } }
        }
        return failure(ctx, source, hooks, prep).also { r -> synchronized(prep) { prep.results[options.mode] = r } }
    }

    // ---------------------------------------------------------------- internals

    /** What is the same for every plan type of one trip (route, source, inputs): the context and what was looked up for it. */
    private class Prepared(val route: Route, val source: ChargerSource, val key: PlanOptions, val ctx: Context) {
        val cands = HashMap<CandKey, List<CorridorCharger>>()
        val results = HashMap<PlanMode, PlanResult>()
        var failureAll: List<CorridorCharger>? = null
    }

    private data class CandKey(val widthKm: Double, val sparseKm: Double, val includeAc: Boolean)

    private fun prepare(route: Route, source: ChargerSource, options: PlanOptions, key: PlanOptions): Prepared {
        val index = RouteIndex(route.shape)
        val vehicle = options.vehicle
        val tempGuess = options.tempC == null
        val temp = options.tempC ?: config.defaultTempC
        val tBat = options.batteryTempC ?: temp
        val energy = EnergyModel(vehicle, config, options.calibration)
        val sigma = energy.sigmaRel(tempGuess, options.socIsManual)
        val profile = energy.buildProfile(
            route, temp, tBat, options.maxCruiseKmh ?: config.maxCruiseKmh, options.elevationM, sigma,
        )
        val startAlong = options.startAlongM.coerceIn(0.0, profile.totalM)
        return Prepared(route, source, key, Context(options, energy, profile, index, temp, tBat, tempGuess, startAlong))
    }

    @Volatile
    private var prepared: Prepared? = null

    private class Context(
        val options: PlanOptions,
        val energy: EnergyModel,
        val profile: RouteEnergyProfile,
        val index: RouteIndex,
        val tempC: Double,
        val batteryTempC: Double,
        val tempGuess: Boolean,
        val startAlong: Double,
    ) {
        val vehicle: VehicleProfile get() = options.vehicle
        val capacity: Double get() = options.vehicle.capacityKwh
        val total: Double get() = profile.totalM
    }

    private data class Attempt(
        val reserveStop: Double,
        val reserveDest: Double,
        val widthKm: Double,
        val sparseKm: Double,
        val includeAc: Boolean,
        val tight: Boolean,
        /** Highest SOC a stop may charge to in this attempt. */
        val maxCharge: Double,
        /** Highest SOC of the last stop before the destination (at least [maxCharge]). */
        val finalCharge: Double = maxCharge,
    )

    private class Solution(val nodes: List<Node>, val destArrivalSoc: Double)

    /** One stop of a solution. */
    private class Node(val cand: CorridorCharger, val arrivalSoc: Double, val targetSoc: Double, val batC: Double)

    private fun invalid(msg: String) = PlanResult(
        PlanStatus.INVALID_INPUT, emptyList(), emptyList(), PlanTotals.EMPTY, emptyList(),
        PlanFailure(msg, 0.0, 0.0, emptyList()),
    )

    private fun isDc(c: Charger) = c.maxDcKw >= config.minDcKw

    private fun candidates(ctx: Context, source: ChargerSource, a: Attempt, hooks: PlanHooks): List<CorridorCharger> {
        val prefs = ctx.options.prefs
        val accept = { c: Charger ->
            c.status != ChargerStatus.OUT_OF_ORDER &&
                (c.access == ChargerAccess.PUBLIC || c.access == ChargerAccess.UNKNOWN) &&
                prefs.effectiveMode(c.operator) != OperatorMode.EXCLUDE &&
                (isDc(c) || (a.includeAc && c.maxAcKw > 0.0))
        }
        val raw = corridor.extract(ctx.index, source, accept, a.widthKm, a.sparseKm, hooks.cancel)
            .filter {
                it.alongM > ctx.startAlong + config.minStopDistanceM && it.alongM <= ctx.total &&
                    charging.ratedKw(it.charger, isDc(it.charger)) > 0.0
            }
        // A preferred operator must not be thinned away by a stronger site next to it
        return corridor.thin(raw) { c -> if (prefs.planningMode(c.operator) == OperatorMode.PREFER) config.preferKeepBonusKw * 1000.0 else 0.0 }
    }

    /** Label-setting DP over [cands] sorted by along-route position; node n is the destination. */
    private inner class Solver(val ctx: Context, val at: Attempt, val cands: List<CorridorCharger>, val mode: PlanMode, val hooks: PlanHooks) {
        val n = cands.size
        val step = config.socBucketFrac
        val buckets = (1.0 / step).toInt() + 1
        val cap = ctx.capacity
        val unc = 1.0 + config.z * ctx.profile.sigmaRel
        val vot = ctx.options.valueOfTimeEurPerHour ?: config.valueOfTimeEurPerHour
        val maxCharge = at.maxCharge
        val finalCharge = max(at.maxCharge, at.finalCharge)
        val minReserve = min(at.reserveStop, at.reserveDest)

        val s = DoubleArray(n + 1) { if (it < n) cands[it].alongM else ctx.total }
        val cw = DoubleArray(n + 1) { ctx.profile.cumulativeWh(s[it]) }
        val cs = DoubleArray(n + 1) { ctx.profile.cumulativeSeconds(s[it]) }
        val startCw = ctx.profile.cumulativeWh(ctx.startAlong)
        val startCs = ctx.profile.cumulativeSeconds(ctx.startAlong)
        val dc = BooleanArray(n) { isDc(cands[it].charger) }
        val kw = DoubleArray(n) { charging.ratedKw(cands[it].charger, dc[it]) }
        /** Planned kWh for half of the detour (one way). */
        val halfDetour = DoubleArray(n) {
            ctx.energy.flatKwh(cands[it].detourDistanceM, config.detourSpeedKmh, ctx.tempC, ctx.batteryTempC) * unc / 2.0
        }
        val detourMin = DoubleArray(n) { cands[it].detourSeconds / 60.0 }
        val opMode = Array(n) { ctx.options.prefs.planningMode(cands[it].charger.operator) }

        val size = (n + 1) * buckets
        val obj = DoubleArray(size) { Double.POSITIVE_INFINITY }
        val soc = DoubleArray(size)
        val batC = DoubleArray(size)
        val pNode = IntArray(size) { -2 }
        val pBucket = IntArray(size)
        val pTarget = DoubleArray(size)

        fun planned(cwA: Double, sA: Double, cwB: Double, sB: Double): Double =
            (cwB - cwA) / 1000.0 * unc + ctx.profile.elevationMarginKwh(sB - sA)

        fun bucket(x: Double) = (x / step).toInt().coerceIn(0, buckets - 1)

        fun driveObj(minutes: Double): Double =
            if (mode == PlanMode.CHEAPEST) vot * minutes / 60.0 + 1e-6 * minutes else minutes

        // The operator bonus follows the minutes spent charging (not the number of stops), so it can never pay for an extra stop:
        // splitting a charge in two stops earns no more bonus and costs one more overhead.
        fun stopObj(minutes: Double, chargeMin: Double, cost: Double, om: OperatorMode): Double = when (mode) {
            PlanMode.FASTEST -> minutes + 1e-3 + adjMin(om, chargeMin)
            PlanMode.FEWEST_STOPS -> config.fewestStopsWeight + minutes + adjMin(om, chargeMin)
            PlanMode.CHEAPEST -> cost + vot * minutes / 60.0 + adjEur(om, chargeMin, cost) + 1e-3 + 1e-6 * minutes
        }

        // Minutes: a stop at a preferred operator counts [EvConfig.preferShareOfCharge] of its charging time shorter, at most
        // [EvConfig.preferBonusMin] (N) minutes, so it wins unless it costs more than that many extra minutes; an avoided one counts longer
        fun adjMin(om: OperatorMode, chargeMin: Double) = when (om) {
            OperatorMode.PREFER -> -min(config.preferBonusMin, config.preferShareOfCharge * chargeMin)
            OperatorMode.AVOID -> config.avoidPenaltyMin
            else -> 0.0
        }

        // Euro: the same bonus time at the value of time (at most [EvConfig.preferBonusEur]) and a share of the stop cost
        fun adjEur(om: OperatorMode, chargeMin: Double, cost: Double) = when (om) {
            OperatorMode.PREFER -> -(min(config.preferBonusEur, config.preferShareOfCharge * chargeMin * vot / 60.0) + config.preferDiscountFrac * cost)
            OperatorMode.AVOID -> config.avoidPenaltyEur
            else -> 0.0
        }
        fun reserveOf(j: Int) = if (j == n) at.reserveDest else at.reserveStop
        fun halfOf(j: Int) = if (j == n) 0.0 else halfDetour[j]

        fun relax(j: Int, arr: Double, bc: Double, o: Double, from: Int, fromBucket: Int, target: Double) {
            val idx = j * buckets + bucket(arr)
            val better = o < obj[idx] - 1e-9 || (abs(o - obj[idx]) <= 1e-9 && arr > soc[idx])
            if (!better) return
            obj[idx] = o
            soc[idx] = arr
            batC[idx] = bc
            pNode[idx] = from
            pBucket[idx] = fromBucket
            pTarget[idx] = target
        }

        fun solve(): Solution? {
            // From the start.
            for (j in 0..n) {
                val pl = planned(startCw, ctx.startAlong, cw[j], s[j]) / cap
                if (ctx.options.startSocFrac - pl < minReserve) break
                val arr = ctx.options.startSocFrac - pl - halfOf(j) / cap
                if (arr < reserveOf(j) - 1e-9) continue
                val minutes = (cs[j] - startCs) / 60.0
                relax(j, arr, charging.arrivalBatteryTempC(ctx.batteryTempC, minutes), driveObj(minutes), -1, 0, Double.NaN)
            }
            for (i in 0 until n) {
                for (b in 0 until buckets) {
                    val idx = i * buckets + b
                    if (obj[idx].isInfinite()) continue
                    expand(i, b, idx)
                }
            }
            var best = -1
            for (b in 0 until buckets) {
                val idx = n * buckets + b
                if (obj[idx].isInfinite()) continue
                if (best < 0 || obj[idx] < obj[n * buckets + best] - 1e-9 ||
                    (abs(obj[idx] - obj[n * buckets + best]) <= 1e-9 && soc[idx] > soc[n * buckets + best])
                ) best = b
            }
            if (best < 0) return null
            // Walk back.
            val nodes = ArrayList<Node>()
            var node = n
            var bk = best
            val destSoc = soc[n * buckets + best]
            while (true) {
                val idx = node * buckets + bk
                val pn = pNode[idx]
                if (pn < 0) break
                val pb = pBucket[idx]
                val pidx = pn * buckets + pb
                nodes.add(Node(cands[pn], soc[pidx], pTarget[idx], batC[pidx]))
                node = pn
                bk = pb
            }
            nodes.reverse()
            return Solution(nodes, destSoc)
        }

        // The charge targets tried at a stop (the same for every label)
        val baseTargets: List<Double> = (config.chargeTargetsFrac + maxCharge + finalCharge)
            .filter { it <= finalCharge + 1e-9 }
            .map { Math.round(it * 1e6) / 1e6 }
            .distinct()

        fun expand(i: Int, b: Int, idx: Int) {
            val arr = soc[idx]
            val base = obj[idx]
            val bc = batC[idx]
            val ch = cands[i].charger
            // Targets above [maxCharge] (up to [finalCharge]) may only lead straight to the destination
            val tMax = finalCharge
            hooks.cancel()
            if (arr + config.minChargeStepFrac > tMax + 1e-9) return
            val targets = baseTargets.filter { it >= arr + config.minChargeStepFrac - 1e-9 }
            // One integration from this arrival SOC serves every target below
            val prof = charging.profile(ctx.vehicle, dc[i], kw[i], arr, tMax, bc)
            for (t in targets) {
                val cr = prof.at(t)
                if (cr.minutes.isInfinite()) continue
                val minutes = cr.minutes + config.stopOverheadMin + detourMin[i]
                val cost = costFn.stopCost(ch, dc[i], cr.gridKwh, cr.minutes, ctx.options.prefs).amount
                val stopO = stopObj(minutes, cr.minutes, cost, opMode[i])
                val dep = t - halfDetour[i] / cap
                val next = if (t > maxCharge + 1e-9) n..n else i + 1..n
                for (j in next) {
                    val pl = planned(cw[i], s[i], cw[j], s[j]) / cap
                    if (dep - pl < minReserve) break
                    val arrJ = dep - pl - halfOf(j) / cap
                    if (arrJ < reserveOf(j) - 1e-9) continue
                    val legMin = (cs[j] - cs[i]) / 60.0
                    relax(
                        j, arrJ, charging.arrivalBatteryTempC(ctx.batteryTempC, legMin),
                        base + stopO + driveObj(legMin), i, b, t,
                    )
                }
            }
            // Charge just enough for one specific next node.
            for (j in i + 1..n) {
                val pl = planned(cw[i], s[i], cw[j], s[j]) / cap
                val need = reserveOf(j) + pl + halfOf(j) / cap + halfDetour[i] / cap
                val capJ = if (j == n) finalCharge else maxCharge
                if (need > capJ + 1e-9 || arr + config.minChargeStepFrac > capJ + 1e-9) continue
                var t = ceil(need * 100.0 - 1e-9) / 100.0
                t = min(capJ, max(t, arr + config.minChargeStepFrac))
                val cr = prof.at(t)
                if (cr.minutes.isInfinite()) continue
                val minutes = cr.minutes + config.stopOverheadMin + detourMin[i]
                val cost = costFn.stopCost(ch, dc[i], cr.gridKwh, cr.minutes, ctx.options.prefs).amount
                val dep = t - halfDetour[i] / cap
                val arrJ = dep - pl - halfOf(j) / cap
                if (arrJ < reserveOf(j) - 1e-9) continue
                val legMin = (cs[j] - cs[i]) / 60.0
                relax(
                    j, arrJ, charging.arrivalBatteryTempC(ctx.batteryTempC, legMin),
                    base + stopObj(minutes, cr.minutes, cost, opMode[i]) + driveObj(legMin), i, b, t,
                )
            }
        }
    }

    private fun buildResult(ctx: Context, a: Attempt, sol: Solution, userCap: Double): PlanResult {
        val prefs = ctx.options.prefs
        val cap = ctx.capacity
        val profile = ctx.profile
        val stops = ArrayList<PlanStop>()
        for ((k, node) in sol.nodes.withIndex()) {
            val ch = node.cand.charger
            val dc = isDc(ch)
            val kw = charging.ratedKw(ch, dc)
            // The time follows the car's charge curve, so a charge above 80 percent counts its slow bands (ID.3: 15-20 kW at 90-100 percent);
            // the cost uses the same minutes (per-minute tariffs)
            val cr = charging.charge(ctx.vehicle, dc, kw, node.arrivalSoc, node.targetSoc, node.batC)
            val cost = costFn.stopCost(ch, dc, cr.gridKwh, cr.minutes, prefs)
            val above = if (node.targetSoc > userCap + 1e-6) {
                val belowMin = charging.charge(ctx.vehicle, dc, kw, node.arrivalSoc, max(node.arrivalSoc, userCap), node.batC).minutes
                (cr.minutes - belowMin).coerceAtLeast(0.0)
            } else {
                0.0
            }
            stops.add(
                PlanStop(
                    charger = ch,
                    alongM = node.cand.alongM,
                    arrivalSocFrac = node.arrivalSoc,
                    departureSocFrac = node.targetSoc,
                    chargeMinutes = cr.minutes,
                    stopMinutes = cr.minutes + config.stopOverheadMin + node.cand.detourSeconds / 60.0,
                    gridKwh = cr.gridKwh,
                    ratedKw = kw,
                    dc = dc,
                    cost = cost,
                    operatorMode = prefs.effectiveMode(ch.operator),
                    batteryTempOnArrivalC = node.batC,
                    userLimitFrac = userCap,
                    minutesAboveLimit = above,
                    lastStop = k == sol.nodes.lastIndex,
                ),
            )
        }
        val legs = ArrayList<PlanLeg>()
        var fromAlong = ctx.startAlong
        var dep = ctx.options.startSocFrac
        for (k in 0..stops.size) {
            val toAlong = if (k < stops.size) stops[k].alongM else ctx.total
            val arrival = if (k < stops.size) stops[k].arrivalSocFrac else sol.destArrivalSoc
            legs.add(
                PlanLeg(
                    fromAlongM = fromAlong,
                    toAlongM = toAlong,
                    distanceM = toAlong - fromAlong,
                    driveMinutes = profile.seconds(fromAlong, toAlong) / 60.0,
                    energyKwh = profile.meanKwh(fromAlong, toAlong),
                    plannedKwh = profile.plannedKwh(fromAlong, toAlong),
                    startSocFrac = dep,
                    arrivalSocFrac = arrival,
                    toStopIndex = if (k < stops.size) k else null,
                ),
            )
            if (k < stops.size) {
                fromAlong = toAlong
                dep = stops[k].departureSocFrac
            }
        }
        val estimated = stops.count { it.priceEstimated }
        // Price of the battery energy used (charged before the trip, at home): the home electricity price, else the user's
        // default AC tariff, else the built-in AC fallback
        val home = ctx.options.homePriceEurPerKwh?.takeIf { it.isFinite() && it >= 0.0 }
        val userAc = prefs.defaultTariff?.acPerKwh?.takeIf { it.isFinite() && it >= 0.0 }
        val priceSource = when {
            home != null -> EnergyPriceSource.HOME
            userAc != null -> EnergyPriceSource.DEFAULT_TARIFF
            else -> EnergyPriceSource.BUILTIN
        }
        val totals = PlanTotals(
            distanceM = ctx.total - ctx.startAlong,
            driveMinutes = legs.sumOf { it.driveMinutes },
            stopMinutes = stops.sumOf { it.stopMinutes },
            totalMinutes = legs.sumOf { it.driveMinutes } + stops.sumOf { it.stopMinutes },
            energyKwh = legs.sumOf { it.energyKwh },
            cost = stops.sumOf { it.cost.amount },
            stopsWithEstimatedPrice = estimated,
            batteryDeltaKwh = (ctx.options.startSocFrac - sol.destArrivalSoc) * cap,
            energyPriceEurPerKwh = home ?: userAc ?: config.fallbackAcEurPerKwh,
            energyPriceEstimated = priceSource == EnergyPriceSource.BUILTIN,
            energyPriceSource = priceSource,
        )
        val warnings = ArrayList<PlanWarning>()
        if (!profile.elevationKnown) {
            warnings.add(PlanWarning(WarningCode.ELEVATION_MISSING, "No elevation data, extra margin applied."))
        }
        if (ctx.tempGuess) warnings.add(PlanWarning(WarningCode.TEMPERATURE_GUESSED, "Temperature unknown, wider margin applied."))
        if (ctx.options.socIsManual) warnings.add(PlanWarning(WarningCode.SOC_MANUAL, "SOC entered by hand, wider margin applied."))
        if (a.tight) {
            warnings.add(
                PlanWarning(
                    WarningCode.TIGHT_PLAN,
                    "Tight plan: reserves lowered to ${(a.reserveStop * 100).toInt()} percent at stops and " +
                        "${(a.reserveDest * 100).toInt()} percent at the destination.",
                ),
            )
        }
        if (estimated > 0) {
            warnings.add(
                PlanWarning(
                    WarningCode.PRICE_ESTIMATED,
                    "Price estimated for $estimated of ${stops.size} stops (cheapest by your tariffs).",
                ),
            )
        }
        if (stops.any { it.aboveLimit }) {
            val limit = (userCap * 100).roundToInt()
            val onlyLast = stops.dropLast(1).none { it.aboveLimit }
            val needed = kotlin.math.ceil(stops.maxOf { it.departureSocFrac } * 100 - 1e-6).toInt().coerceAtMost(100)
            warnings.add(
                PlanWarning(
                    WarningCode.HIGH_CHARGE_TARGET,
                    if (onlyLast) {
                        "The last stop charges above your limit of $limit percent, up to $needed percent; charging above $limit percent is slow."
                    } else {
                        "A stop charges above your limit of $limit percent, up to $needed percent: no plan works without it."
                    },
                ),
            )
        }
        if (stops.any { !it.dc }) warnings.add(PlanWarning(WarningCode.AC_STOP, "The plan uses a slow AC charger."))
        if (stops.any { it.batteryTempOnArrivalC < 15.0 }) {
            warnings.add(
                PlanWarning(
                    WarningCode.PRECONDITION_HINT,
                    "Set the charger in the car's navigation for battery preheating.",
                ),
            )
        }
        if (stops.any { it.operatorMode == OperatorMode.AVOID }) {
            warnings.add(PlanWarning(WarningCode.AVOIDED_OPERATOR_USED, "A stop is at an operator you chose to avoid."))
        }
        return PlanResult(if (a.tight) PlanStatus.TIGHT else PlanStatus.OK, legs, stops, totals, warnings)
    }

    /** No plan: report the farthest reachable point, what departure SOC would be needed and nearby chargers. */
    private fun failure(ctx: Context, source: ChargerSource, hooks: PlanHooks, prep: Prepared): PlanResult {
        val floor = config.hardFloorFrac
        val cap = ctx.capacity
        // The last attempt of the plan charges to a full battery, so the failure report counts that too
        val tMax = 1.0
        val all = synchronized(prep) { prep.failureAll } ?: corridor.thin(
            corridor.extract(ctx.index, source, { true }, config.fallbackWidthKm, config.fallbackWidthKm, hooks.cancel)
                .filter { it.alongM > ctx.startAlong }
                .filter { charging.ratedKw(it.charger, isDc(it.charger)) > 0.0 || it.charger.maxAcKw > 0.0 },
        ).also { synchronized(prep) { prep.failureAll = it } }
        val usable = all.filter {
            ctx.options.prefs.effectiveMode(it.charger.operator) != OperatorMode.EXCLUDE &&
                it.charger.status != ChargerStatus.OUT_OF_ORDER
        }
        fun reach(dep: Double, from: Double): Double {
            var lo = from
            var hi = ctx.total
            if (dep - ctx.profile.plannedKwh(from, hi) / cap >= floor) return hi
            repeat(40) {
                val mid = (lo + hi) / 2.0
                if (dep - ctx.profile.plannedKwh(from, mid) / cap >= floor) lo = mid else hi = mid
            }
            return lo
        }
        var farthest = reach(ctx.options.startSocFrac, ctx.startAlong)
        var origin = ctx.startAlong
        for (c in usable) {
            if (c.alongM <= farthest) {
                val r = reach(tMax, c.alongM)
                if (r > farthest) {
                    farthest = r
                    origin = c.alongM
                }
            }
        }
        val nextAlong = usable.firstOrNull { it.alongM > farthest }?.alongM ?: ctx.total
        val needed = floor + ctx.profile.plannedKwh(origin, nextAlong) / cap
        val nearest = all.sortedBy { abs(it.alongM - farthest) }.take(3).map { it.charger }
        val msg = "No charging stop makes the trip possible: the farthest reachable point is " +
            "${(farthest / 1000.0).toInt()} km along the route; the next gap needs " +
            "${ceil(needed * 100.0).toInt()} percent battery on leaving ${(origin / 1000.0).toInt()} km" +
            if (needed > 1.0) " (more than a full battery)." else "."
        return PlanResult(
            PlanStatus.NO_CHARGER_REACHABLE, emptyList(), emptyList(), PlanTotals.EMPTY, emptyList(),
            PlanFailure(msg, farthest, needed, nearest),
        )
    }
}
