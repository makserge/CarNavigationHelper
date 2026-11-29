package com.smsoft.carnavigationhelper.nav

import com.smsoft.carnavigationhelper.nav.events.EventKind
import com.smsoft.carnavigationhelper.nav.events.EventSchedule
import com.smsoft.carnavigationhelper.nav.events.ImpactHint
import com.smsoft.carnavigationhelper.nav.events.RoadEventType
import com.smsoft.carnavigationhelper.nav.events.RouteEvent

/**
 * The remaining driving time, corrected for what the routing engine does not know (pure, no Android classes).
 *
 * The routing engine has no traffic: motorways run at a fixed free-flow speed and nothing slows the car down. The
 * estimate starts from the engine's own remaining time ([baseSeconds], with its turn costs) and adds
 *  - where the posted limit is lower than the free-flow speed: the time lost to keep the limit (95 % of it),
 *  - roadworks with a stated "Max. N km/h" on the mainline of the route (a moving crew counts half),
 *  - jams ahead (the delay of the warning, weighted down for jams far ahead because they dissolve),
 *  - the driver's own recent speed against the expected one (shrunk toward 1, decaying with the distance ahead).
 *  - events of any source without a delay or speed figure but with an [ImpactHint] (city sources): a modest fixed
 *    estimate by type ([LANE_ESTIMATE_SECONDS], [PARTIAL_CLOSURE_ESTIMATE_SECONDS]), all together capped at
 *    [ESTIMATE_CAP_SECONDS]; reported by [Estimate.estimated] so the UI marks the time as an estimate.
 * Data older than [FRESH_DATA_MS] counts less (jam delays and estimates; down to [OLD_DATA_WEIGHT] at [STALE_DATA_MS]).
 * A full closure on the mainline gives no number, it is reported by [Estimate.routeBlocked].
 */
class EtaEstimator(
    private val totalMeters: Double,
    private val routeSeconds: Double,
    segments: List<SpeedLimitSegment> = emptyList(),
) {
    /** The limit and free-flow profile of the route; comes later than the route itself. */
    var segments: List<SpeedLimitSegment> = segments

    /**
     * The profile with the roadworks limits laid over it: what the car is expected to drive right now, for the driver's
     * speed samples only. The roadworks delay is computed from [segments] (without the works): the overlay lowers the
     * free-flow speed to the works limit, so no loss would be left to add.
     */
    var observedSegments: List<SpeedLimitSegment>? = null
    companion object {
        /** The car keeps this part of a posted limit. */
        const val LIMIT_FRACTION = 0.95
        const val CLOSED_LANE_KMH = 80.0
        const val MOVING_FACTOR = 0.5
        const val MOVING_STRETCH_METERS = 3_000.0
        const val JAM_NEAR_SECONDS = 20 * 60.0
        const val JAM_MID_SECONDS = 60 * 60.0
        const val JAM_CAP_SECONDS = 3_600.0

        /** Estimates by type for events without figures. */
        const val LANE_ESTIMATE_SECONDS = 45.0
        const val PARTIAL_CLOSURE_ESTIMATE_SECONDS = 120.0
        const val ESTIMATE_CAP_SECONDS = 300.0

        /** Data confirmed within this age counts fully; at [STALE_DATA_MS] and beyond only [OLD_DATA_WEIGHT]. */
        const val FRESH_DATA_MS = 15 * 60_000L
        const val STALE_DATA_MS = 60 * 60_000L
        const val OLD_DATA_WEIGHT = 0.5

        fun ageWeight(ageMs: Long): Double = when {
            ageMs <= FRESH_DATA_MS -> 1.0
            ageMs >= STALE_DATA_MS -> OLD_DATA_WEIGHT
            else -> 1.0 - (1.0 - OLD_DATA_WEIGHT) * (ageMs - FRESH_DATA_MS).toDouble() / (STALE_DATA_MS - FRESH_DATA_MS)
        }

        /** The recent speed window, the data needed for full weight, the weight at full data, the clamp of the factor. */
        const val SPEED_WINDOW_MS = 15 * 60_000L
        const val FULL_DATA_MINUTES = 15.0
        const val MAX_WEIGHT = 0.7
        const val K_MIN = 0.75
        const val K_MAX = 1.15
        const val MIN_SPEED_MPS = 30.0 / 3.6

        /** The factor holds for this much driving time ahead and decays linearly to 1 at [DECAY_END_SECONDS]. */
        const val FULL_HORIZON_SECONDS = 90 * 60.0
        const val DECAY_END_SECONDS = 3 * 3600.0
    }

    /** [estimated]: the time includes [estimateSeconds] guessed by event type, not taken from a figure. */
    class Estimate(val seconds: Double, val routeBlocked: Boolean, val factor: Double, val estimated: Boolean = false, val estimateSeconds: Double = 0.0)

    private class Sample(val timeMs: Long, val actualMps: Double, val expectedMps: Double)

    private val samples = ArrayDeque<Sample>()

    /** The average speed of the whole route in m/s, the fallback where no free-flow speed is known. */
    private val averageMps: Double
        get() = if (routeSeconds > 0.0 && totalMeters > 0.0) totalMeters / routeSeconds else 25.0

    /** The speed the car is expected to keep at [meters] along the route: free flow capped by the posted limit. */
    fun expectedMps(meters: Double, list: List<SpeedLimitSegment> = segments): Double {
        val s = segmentAt(meters, list) ?: return averageMps
        val free = s.freeFlowKmh?.let { it / 3.6 } ?: averageMps
        val cap = s.limitKmh?.let { it * LIMIT_FRACTION / 3.6 }
        return if (cap != null) minOf(free, cap) else free
    }

    private fun segmentAt(meters: Double, segments: List<SpeedLimitSegment>): SpeedLimitSegment? {
        if (segments.isEmpty()) return null
        return segments.firstOrNull { meters >= it.startMeters && meters <= it.endMeters }
    }

    /** A GPS fix on the route: [speedMps] at [progressMeters]. Stops and slow driving (under 30 km/h) are not counted. */
    fun onFix(timeMs: Long, progressMeters: Double, speedMps: Double?) {
        while (samples.isNotEmpty() && timeMs - samples.first().timeMs > SPEED_WINDOW_MS) samples.removeFirst()
        if (samples.isNotEmpty() && timeMs < samples.last().timeMs) samples.clear() // the clock went back
        if (speedMps == null || speedMps < MIN_SPEED_MPS) return
        samples.addLast(Sample(timeMs, speedMps, expectedMps(progressMeters, observedSegments ?: segments)))
    }

    /** The factor on the driving time from the recent speed: 1 without enough data, clamped to [K_MIN]..[K_MAX]. */
    fun speedFactor(): Double {
        if (samples.size < 2) return 1.0
        val minutes = (samples.last().timeMs - samples.first().timeMs) / 60_000.0
        val actual = samples.map { it.actualMps }.average()
        val expected = samples.map { it.expectedMps }.average()
        if (actual <= 0.0 || expected <= 0.0) return 1.0
        val timeRatio = expected / actual
        val weight = minOf(1.0, minutes / FULL_DATA_MINUTES) * MAX_WEIGHT
        return (1.0 + weight * (timeRatio - 1.0)).coerceIn(K_MIN, K_MAX)
    }

    /**
     * The remaining seconds at [progressMeters]. [baseSeconds] is the engine's remaining time there, [events] the
     * events placed on this route (the caller keeps only active ones in the list or passes [nowMs] to filter them).
     */
    fun estimate(progressMeters: Double, baseSeconds: Double, events: List<RouteEvent>, nowMs: Long): Estimate {
        if (baseSeconds <= 0.0) return Estimate(baseSeconds.coerceAtLeast(0.0), false, 1.0)
        val k = speedFactor()
        var base = baseSeconds + limitCapSeconds(progressMeters)
        var blocked = false
        var extra = 0.0
        var guess = 0.0
        val avg = averageMps
        for (re in events) {
            val e = re.event
            if (e.kind != EventKind.MAINLINE || !EventSchedule.activeAt(e, nowMs) || EventSchedule.isStale(e, nowMs)) continue
            if (re.endAlongMeters < progressMeters) continue
            val a = maxOf(re.distanceAlongMeters, progressMeters)
            val b = re.endAlongMeters
            val toReach = if (re.distanceAlongMeters > progressMeters) (re.distanceAlongMeters - progressMeters) / avg else 0.0
            val hint = e.impact
            if (hint != null && e.delayMinutes == null && e.maxSpeedKmh == null && !com.smsoft.carnavigationhelper.nav.events.ClosureAvoidance.isFull(re)) {
                val seconds = if (hint == ImpactHint.PARTIAL_CLOSURE) PARTIAL_CLOSURE_ESTIMATE_SECONDS else LANE_ESTIMATE_SECONDS
                guess += seconds * ageWeight(re.dataAgeMs)
                continue
            }
            when (e.type) {
                RoadEventType.CLOSURE -> if (com.smsoft.carnavigationhelper.nav.events.ClosureAvoidance.isFull(re)) blocked = true
                RoadEventType.ROADWORKS -> {
                    if (b <= a) continue
                    val limit = e.maxSpeedKmh?.toDouble() ?: if (e.closedLanes) CLOSED_LANE_KMH else continue
                    val v1 = expectedMps((a + b) / 2)
                    val vEv = minOf(v1, limit / 3.6)
                    if (vEv >= v1) continue
                    var t = (b - a) * (1.0 / vEv - 1.0 / v1)
                    if (e.moving || (e.displayType.equals("SHORT_TERM_ROADWORKS", ignoreCase = true) && (re.endAlongMeters - re.distanceAlongMeters) > MOVING_STRETCH_METERS)) {
                        t *= MOVING_FACTOR
                    }
                    extra += t
                }
                RoadEventType.WARNING -> {
                    val w = when {
                        toReach <= JAM_NEAR_SECONDS -> 1.0
                        toReach <= JAM_MID_SECONDS -> 0.5
                        else -> 0.25
                    }
                    val length = re.endAlongMeters - re.distanceAlongMeters
                    // A jam the car is inside of is already in its own speed
                    val inside = re.distanceAlongMeters < progressMeters
                    val share = if (length > 0.0) ((b - a) / length).coerceIn(0.0, 1.0) else 1.0
                    val delay = e.delayMinutes
                    val avgSpeed = e.averageSpeedKmh
                    val t = ageWeight(re.dataAgeMs) * when {
                        delay != null -> delay * 60.0 * w * share
                        avgSpeed != null && b > a -> {
                            val v = avgSpeed / 3.6
                            val v1 = expectedMps((a + b) / 2)
                            if (v < v1) (b - a) * (1.0 / v - 1.0 / v1) * w else 0.0
                        }
                        else -> 0.0
                    }
                    if (!(inside && samples.size >= 2)) extra += minOf(t, JAM_CAP_SECONDS)
                }
            }
        }
        base *= timeFactorIntegral(base, k)
        val cappedGuess = minOf(guess, ESTIMATE_CAP_SECONDS)
        return Estimate(base + extra + cappedGuess, blocked, k, cappedGuess > 0.0, cappedGuess)
    }

    /** Time lost where a posted limit is lower than the free-flow speed of the routing engine, along the rest of the route. */
    private fun limitCapSeconds(progressMeters: Double): Double {
        var sum = 0.0
        for (s in segments) {
            val free = s.freeFlowKmh ?: continue
            val limit = s.limitKmh ?: continue
            val cap = limit * LIMIT_FRACTION
            if (cap >= free) continue
            val from = maxOf(s.startMeters, progressMeters)
            if (s.endMeters <= from) continue
            sum += (s.endMeters - from) * (3.6 / cap - 3.6 / free)
        }
        return sum
    }

    /** The mean of the factor k over [seconds] of driving: k for 90 min, falling to 1 at 3 h, 1 beyond. */
    private fun timeFactorIntegral(seconds: Double, k: Double): Double {
        if (k == 1.0 || seconds <= 0.0) return 1.0
        val full = minOf(seconds, FULL_HORIZON_SECONDS)
        var total = full * k
        if (seconds > FULL_HORIZON_SECONDS) {
            val to = minOf(seconds, DECAY_END_SECONDS)
            val span = DECAY_END_SECONDS - FULL_HORIZON_SECONDS
            val d = to - FULL_HORIZON_SECONDS
            // integral of k + (1 - k) * x / span over x in 0..d
            total += k * d + (1.0 - k) * d * d / (2.0 * span)
            if (seconds > DECAY_END_SECONDS) total += seconds - DECAY_END_SECONDS
        }
        return total / seconds
    }
}
