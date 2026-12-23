package com.smsoft.carnavigationhelper.nav

import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min

/**
 * The car counts as off the route (and a reroute may start) only when it is farther than this from the route line.
 * Owner request: wait until the car is more than 100 m from the route, then ding, say "rerouting" and reroute.
 * The car arrow is put on the route separately and for a smaller distance ([RouteArrow.SNAP_MAX_DISTANCE_M]).
 */
const val REROUTE_DISTANCE_M = 100.0

/** What the driver needs to know after one position update. */
data class NavState(
    /** Distance driven along the route line in meters. */
    val progressMeters: Double,
    val distanceRemainingMeters: Double,
    val timeRemainingSeconds: Double,
    /** Index in [Route.maneuvers] of the next maneuver the driver has to do, -1 if the route has none. */
    val maneuverIndex: Int,
    val distanceToManeuverMeters: Double,
    /** Distance of the position from the route line in meters. */
    val distanceFromRouteMeters: Double,
    val offRoute: Boolean,
    val needsReroute: Boolean,
    val arrived: Boolean,
    /** The time remaining includes a guess by event type (see EtaEstimator.Estimate.estimated): the UI marks it. */
    val etaEstimated: Boolean = false,
)

/**
 * Tracks the position of the car along a route. Pure logic, no Android classes. Not thread safe: call from one thread.
 */
class NavigationSession(route: Route, private val config: Config = Config()) {

    data class Config(
        /** Farther than this from the route line means off route. */
        val offRouteDistanceMeters: Double = REROUTE_DISTANCE_M,
        /** needsReroute needs this many off-route updates in a row ... */
        val rerouteMinUpdates: Int = 3,
        /** ... and the off-route state lasting at least this long. Both must hold. */
        val rerouteMinDurationMs: Long = 8_000L,
        /** Arrived when this close to the end of the route (point distance or progress). */
        val arrivalDistanceMeters: Double = 30.0,
        /** Matching may go back along the route by at most this much (GPS noise). */
        val backwardToleranceMeters: Double = 30.0,
        /**
         * Near window ahead of the last progress tried first: a match inside it within [nearAcceptMeters] is taken, so
         * a later stretch of the route that passes close by (a loop, a hairpin or a ramp at a complex junction) can not
         * pull the progress forward and cut the route line away ahead of the car.
         */
        val nearForwardMeters: Double = 150.0,
        val nearAcceptMeters: Double = 25.0,
        /** First search window ahead of the last progress, used when the near window has no close match. */
        val searchForwardMeters: Double = 1_000.0,
        /** The window grows by this factor while no segment is close, up to the whole route. */
        val searchWidenFactor: Double = 10.0,
        /** Below this speed the car counts as stopped. */
        val stoppedSpeedMps: Float = 0.5f,
        /** A stopped car does not change progress when the new match differs by less than this. */
        val stoppedHoldMeters: Double = 30.0,
        /**
         * 17a: while the car is still near the route where it was (within [offRouteDistanceMeters] of the near window), a match
         * farther ahead is taken only when the car can have driven there since the last match: its speed (at least
         * [jumpMinSpeedMps]) times [jumpSpeedFactor] times the time, beyond the near window. At a motorway interchange a later
         * stretch of the route (the loop ramp, the carriageway that crosses over) passes within a few dozen meters; one poor
         * fix let it win, the progress jumped hundreds of meters ahead for good (it never goes back), the arrow with it, and
         * the maneuvers in between counted as passed without their prompts.
         */
        val jumpSpeedFactor: Double = 1.5,
        val jumpMinSpeedMps: Double = 15.0,
    )

    private var route: Route = route
    private var shape: List<RoutePoint> = emptyList()
    private var cum = DoubleArray(0)
    private var total = 0.0
    private var maneuverStart = DoubleArray(0)
    private var timeSuffix = DoubleArray(1)

    private var lastProgress = 0.0
    private var hasMatch = false
    private var offCount = 0
    private var offSinceMs = 0L
    private var arrivedState: NavState? = null
    // Time of the fix of the last match on the route (the clock of the fixes), for the reach of the next one
    private var lastMatchMs = Long.MIN_VALUE

    /** Matches further ahead that were refused because the car could not have driven there (for the diagnostics and the tests). */
    var refusedJumps = 0
        private set

    // result of the last segment search
    private var bestDist = Double.MAX_VALUE
    private var bestAlong = 0.0

    init {
        install(route)
    }

    /** Switch to a new route after a reroute. Progress and off-route counters start from zero. */
    fun replaceRoute(newRoute: Route) {
        install(newRoute)
    }

    private fun install(r: Route) {
        route = r
        shape = r.shape
        val n = shape.size
        cum = DoubleArray(n)
        for (i in 1 until n) cum[i] = cum[i - 1] + shape[i - 1].distanceTo(shape[i])
        total = if (n > 0) cum[n - 1] else 0.0

        val m = r.maneuvers.size
        maneuverStart = DoubleArray(m)
        var prev = 0.0
        for (k in 0 until m) {
            val idx = r.maneuvers[k].beginShapeIndex.coerceIn(0, max(0, n - 1))
            val s = if (n > 0) max(prev, cum[idx]) else 0.0
            maneuverStart[k] = s
            prev = s
        }
        timeSuffix = DoubleArray(m + 1)
        for (k in m - 1 downTo 0) timeSuffix[k] = timeSuffix[k + 1] + max(0.0, r.maneuvers[k].timeSeconds)

        lastProgress = 0.0
        hasMatch = false
        offCount = 0
        offSinceMs = 0L
        arrivedState = null
        lastMatchMs = Long.MIN_VALUE
    }

    fun update(position: RoutePoint, speedMps: Float?, timeMs: Long): NavState {
        arrivedState?.let { return it }
        if (shape.isEmpty()) {
            return NavState(0.0, 0.0, 0.0, -1, 0.0, 0.0, offRoute = false, needsReroute = false, arrived = false)
        }

        val close: Boolean
        val distFromRoute: Double
        if (shape.size == 1) {
            distFromRoute = position.distanceTo(shape[0])
            close = distFromRoute <= config.offRouteDistanceMeters
        } else {
            match(position, speedMps, timeMs)
            distFromRoute = bestDist
            close = bestDist <= config.offRouteDistanceMeters
            if (close) {
                lastMatchMs = timeMs
                val stopped = speedMps != null && speedMps < config.stoppedSpeedMps
                lastProgress = if (stopped && hasMatch && abs(bestAlong - lastProgress) < config.stoppedHoldMeters) {
                    lastProgress
                } else {
                    max(lastProgress, bestAlong)
                }
                hasMatch = true
            }
        }
        val progress = min(lastProgress, total)

        val off = !close
        var needsReroute = false
        if (off) {
            if (offCount == 0) offSinceMs = timeMs
            offCount++
            needsReroute = offCount >= config.rerouteMinUpdates && timeMs - offSinceMs >= config.rerouteMinDurationMs
        } else {
            offCount = 0
        }

        val end = shape[shape.size - 1]
        // The half-route guard keeps a round trip (start == end) from arriving at the first update.
        val byPoint = position.distanceTo(end) <= config.arrivalDistanceMeters &&
            (progress >= total / 2 || total <= 2 * config.arrivalDistanceMeters)
        val byProgress = !off && progress >= total - config.arrivalDistanceMeters
        if (byPoint || byProgress) {
            val s = NavState(
                progressMeters = total,
                distanceRemainingMeters = 0.0,
                timeRemainingSeconds = 0.0,
                maneuverIndex = route.maneuvers.size - 1,
                distanceToManeuverMeters = 0.0,
                distanceFromRouteMeters = distFromRoute,
                offRoute = false,
                needsReroute = false,
                arrived = true,
            )
            arrivedState = s
            return s
        }

        return stateAt(progress, distFromRoute, off, needsReroute)
    }

    private fun stateAt(progress: Double, distFromRoute: Double, off: Boolean, needsReroute: Boolean): NavState {
        val maneuverCount = route.maneuvers.size
        // First maneuver that is not yet reached (start > progress)
        val reached = upperBound(maneuverStart, progress)
        val idx = if (maneuverCount == 0) -1 else min(reached, maneuverCount - 1)
        val remaining = max(0.0, total - progress)
        val toManeuver = if (idx < 0) remaining else max(0.0, maneuverStart[idx] - progress)
        return NavState(
            progressMeters = progress,
            distanceRemainingMeters = remaining,
            timeRemainingSeconds = timeRemaining(progress, reached),
            maneuverIndex = idx,
            distanceToManeuverMeters = toManeuver,
            distanceFromRouteMeters = distFromRoute,
            offRoute = off,
            needsReroute = needsReroute,
            arrived = false,
        )
    }

    /**
     * No position fix (tunnel): the car is assumed [progressMeters] along the route. Never off route, never a reroute;
     * the progress only grows, and the arrival is left to a real fix.
     */
    fun assume(progressMeters: Double): NavState {
        arrivedState?.let { return it }
        if (shape.isEmpty()) {
            return NavState(0.0, 0.0, 0.0, -1, 0.0, 0.0, offRoute = false, needsReroute = false, arrived = false)
        }
        lastProgress = max(lastProgress, min(progressMeters, max(0.0, total - config.arrivalDistanceMeters - 1.0)))
        hasMatch = true
        offCount = 0
        return stateAt(min(lastProgress, total), 0.0, off = false, needsReroute = false)
    }

    /** The fix is back after a tunnel: matching restarts from the last place that was really seen. */
    fun rewindTo(progressMeters: Double) {
        lastProgress = progressMeters.coerceIn(0.0, total)
        hasMatch = true
        offCount = 0
        // The car drove on unseen (tunnel): how far is not known, any match ahead is possible
        lastMatchMs = Long.MIN_VALUE
    }

    private fun timeRemaining(progress: Double, reached: Int): Double {
        val m = route.maneuvers.size
        if (m == 0) return if (total > 0) route.durationSeconds * (total - progress) / total else 0.0
        if (reached == 0) return timeSuffix[0]
        val k = reached - 1 // maneuver we are inside of
        val start = maneuverStart[k]
        val end = if (k + 1 < m) maneuverStart[k + 1] else total
        val fraction = if (end > start) ((end - progress) / (end - start)).coerceIn(0.0, 1.0) else 0.0
        return fraction * max(0.0, route.maneuvers[k].timeSeconds) + timeSuffix[k + 1]
    }

    /** Finds the closest segment to [pos] near the last progress, widening the window while nothing is close. */
    private fun match(pos: RoutePoint, speedMps: Float?, timeMs: Long) {
        val n = shape.size - 1 // segment count
        var nearDist = Double.MAX_VALUE
        var nearAlong = 0.0
        if (hasMatch) {
            searchSegments(
                pos,
                segmentAt(lastProgress - config.backwardToleranceMeters, n),
                segmentAt(lastProgress + config.nearForwardMeters, n),
            )
            if (bestDist <= config.nearAcceptMeters) return
            nearDist = bestDist
            nearAlong = bestAlong
        }
        var forward = config.searchForwardMeters
        while (true) {
            val lo = segmentAt(lastProgress - config.backwardToleranceMeters, n)
            val hi = segmentAt(lastProgress + forward, n)
            searchSegments(pos, lo, hi)
            if (bestDist <= config.offRouteDistanceMeters || hi == n - 1) break
            forward *= config.searchWidenFactor.coerceAtLeast(2.0)
        }
        // The car is still on the route near where it was: a stretch farther ahead that it cannot have reached does not win
        if (nearDist <= config.offRouteDistanceMeters && bestAlong - lastProgress > reachMeters(speedMps, timeMs)) {
            refusedJumps++
            bestDist = nearDist
            bestAlong = nearAlong
        }
    }

    /** How far ahead of the last progress the car can be at the fix of [timeMs]: the near window plus what it drove since the last match. */
    private fun reachMeters(speedMps: Float?, timeMs: Long): Double {
        if (lastMatchMs == Long.MIN_VALUE) return Double.MAX_VALUE
        val seconds = ((timeMs - lastMatchMs) / 1000.0).let { if (it.isNaN() || it < 1.0) 1.0 else it }
        val v = max(speedMps?.toDouble()?.takeIf { it.isFinite() } ?: 0.0, config.jumpMinSpeedMps)
        return config.nearForwardMeters + v * config.jumpSpeedFactor * seconds
    }

    /** Index of the segment that contains the cumulative distance [d], clamped to 0 until n-1. */
    private fun segmentAt(d: Double, n: Int): Int = (upperBound(cum, d) - 1).coerceIn(0, n - 1)

    private fun searchSegments(pos: RoutePoint, lo: Int, hi: Int) {
        val mLat = METERS_PER_DEGREE
        val mLon = METERS_PER_DEGREE * cos(Math.toRadians(pos.lat))
        bestDist = Double.MAX_VALUE
        bestAlong = cum[lo]
        for (i in lo..hi) {
            val a = shape[i]
            val b = shape[i + 1]
            val ax = (a.lon - pos.lon) * mLon
            val ay = (a.lat - pos.lat) * mLat
            val dx = (b.lon - pos.lon) * mLon - ax
            val dy = (b.lat - pos.lat) * mLat - ay
            val len2 = dx * dx + dy * dy
            val t = if (len2 > 0.0) (-(ax * dx + ay * dy) / len2).coerceIn(0.0, 1.0) else 0.0
            val d = hypot(ax + t * dx, ay + t * dy)
            if (d < bestDist) {
                bestDist = d
                bestAlong = cum[i] + t * (cum[i + 1] - cum[i])
            }
        }
    }

    /** First index whose value is greater than [x] (arr.size if none). The array must be sorted. */
    private fun upperBound(arr: DoubleArray, x: Double): Int {
        var lo = 0
        var hi = arr.size
        while (lo < hi) {
            val mid = (lo + hi) ushr 1
            if (arr[mid] <= x) lo = mid + 1 else hi = mid
        }
        return lo
    }

    private companion object {
        /** Meters per degree of latitude on the sphere used by [RoutePoint.distanceTo]. */
        const val METERS_PER_DEGREE = 6_371_000.0 * Math.PI / 180.0
    }
}
