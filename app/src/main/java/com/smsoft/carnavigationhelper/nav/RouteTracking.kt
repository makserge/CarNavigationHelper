package com.smsoft.carnavigationhelper.nav

import kotlin.math.max
import kotlin.math.min

/** Cumulative distances of a route line: the point and the direction at a distance driven along it (pure, unit-tested). */
class RouteGeometry(private val shape: List<RoutePoint>) {
    private val cum = DoubleArray(shape.size)

    init {
        for (i in 1 until shape.size) cum[i] = cum[i - 1] + shape[i - 1].distanceTo(shape[i])
    }

    val totalMeters: Double get() = if (shape.isEmpty()) 0.0 else cum[shape.size - 1]

    /** Segment i (from shape[i] to shape[i+1]) that holds the distance [s]. */
    private fun segmentAt(s: Double): Int {
        var lo = 0
        var hi = shape.size - 2
        while (lo < hi) {
            val mid = (lo + hi + 1) ushr 1
            if (cum[mid] <= s) lo = mid else hi = mid - 1
        }
        return lo
    }

    /** The point of the line [s] meters from its start (clamped to the line). Null for a line of fewer than 1 point. */
    fun pointAt(s: Double): RoutePoint? {
        if (shape.isEmpty()) return null
        if (shape.size == 1) return shape[0]
        val d = s.coerceIn(0.0, totalMeters)
        val i = segmentAt(d)
        val len = cum[i + 1] - cum[i]
        val t = if (len > 0.0) (d - cum[i]) / len else 0.0
        val a = shape[i]
        val b = shape[i + 1]
        return RoutePoint(a.lat + (b.lat - a.lat) * t, a.lon + (b.lon - a.lon) * t)
    }

    /** Direction of the line at [s] in degrees clockwise from north (the segment the distance is on); null for a point. */
    fun bearingAt(s: Double): Double? {
        if (shape.size < 2) return null
        var i = segmentAt(s.coerceIn(0.0, totalMeters))
        // A zero length segment has no direction: take the next one that has
        while (i < shape.size - 2 && cum[i + 1] - cum[i] <= 0.0) i++
        return FollowCamera.bearingBetween(shape[i], shape[i + 1])
    }
}

/**
 * The car arrow while navigating: a fix that is close to the route and exact enough is drawn ON the route line (the
 * progress of the [NavigationSession] only ever grows, so the arrow never jumps backwards along the road) and points
 * along the route segment. Otherwise (far from the route, poor accuracy, off route) the raw fix is shown.
 */
object RouteArrow {
    /** Farther than this from the route line: the raw fix is drawn (the car may really be beside the route). */
    const val SNAP_MAX_DISTANCE_M = 45.0

    /** A fix less exact than this is not put on the route. */
    const val SNAP_MAX_ACCURACY_M = 35f

    fun display(geometry: RouteGeometry, nav: NavState, fix: LocationFix): LocationFix {
        val exact = fix.accuracyM == null || fix.accuracyM <= SNAP_MAX_ACCURACY_M
        if (nav.offRoute || nav.arrived || !exact || nav.distanceFromRouteMeters > SNAP_MAX_DISTANCE_M) return fix
        val point = geometry.pointAt(nav.progressMeters) ?: return fix
        val bearing = geometry.bearingAt(nav.progressMeters)
        return fix.copy(point = point, bearingDeg = bearing?.toFloat() ?: fix.bearingDeg)
    }
}

/**
 * Tunnel and signal loss while navigating (pure, unit-tested). The fix is "reliable" when it is exact enough. After the
 * last reliable fix on the route, a silence longer than [Config.staleMs] (no fix, or only poor ones) is a tunnel: the
 * position is dead-reckoned along the route with the last speed, capped by [Config.maxDeadReckonM] and
 * [Config.maxOutageMs], and neither off-route detection nor a reroute may happen meanwhile. When a reliable fix comes
 * back the matching restarts from where the last reliable fix was ([resumeProgress]) so the trip is resumed.
 */
class TunnelGuard(private val config: Config = Config()) {
    data class Config(
        /** Position error above this is no fix (a tunnel mouth, a canyon). */
        val maxAccuracyM: Float = 50f,
        /** Silence after the last reliable fix that counts as lost. */
        val staleMs: Long = 4_000L,
        /** The hard cap: after this long without a reliable fix the dead reckoning stops and the trip may be rerouted. */
        val maxOutageMs: Long = 600_000L,
        /** Longest stretch driven by dead reckoning. */
        val maxDeadReckonM: Double = 20_000.0,
        /** The estimate never comes closer than this to the destination: arriving needs a real fix. */
        val endMarginM: Double = 60.0,
    )

    private var lastGoodAtMs = -1L
    private var lastGoodProgress = 0.0
    private var lastSpeedMps = 0.0
    private var lastGoodTimeMs = 0L
    private var onRoute = false
    private var lost = false

    /** True after the hard cap ran out: the next fix far from the route reroutes without debounce. */
    var gaveUp = false
        private set

    val inTunnel: Boolean get() = lost

    fun isReliable(fix: LocationFix): Boolean = fix.accuracyM == null || fix.accuracyM <= config.maxAccuracyM

    /** The progress of the last reliable fix, when the silence before the fix at [nowMs] was a tunnel; else null. */
    fun resumeProgress(nowMs: Long): Double? =
        if (lastGoodAtMs >= 0 && onRoute && (lost || nowMs - lastGoodAtMs > config.staleMs)) lastGoodProgress else null

    /** True when the silence up to [nowMs] was longer than the hard cap. */
    fun outageOverCap(nowMs: Long): Boolean = lastGoodAtMs >= 0 && nowMs - lastGoodAtMs > config.maxOutageMs

    /** A reliable fix was matched: [nav] is the state after it. */
    fun onReliableFix(fix: LocationFix, nowMs: Long, nav: NavState) {
        lost = false
        gaveUp = false
        lastGoodAtMs = nowMs
        lastGoodTimeMs = fix.timeMs
        lastGoodProgress = nav.progressMeters
        onRoute = !nav.offRoute && !nav.arrived
        val s = fix.speedMps
        if (s != null && s >= 0f) lastSpeedMps = s.toDouble()
    }

    /** Result of a dead reckoning step. */
    data class Estimate(val progressMeters: Double, val speedMps: Double, val timeMs: Long)

    /** At [nowMs] without a usable fix: the estimated place along the route, or null when it is not (yet) a tunnel. */
    fun deadReckon(nowMs: Long, routeLengthM: Double): Estimate? {
        if (lastGoodAtMs < 0 || !onRoute) return null
        val silent = nowMs - lastGoodAtMs
        if (silent <= config.staleMs) return null
        lost = true
        if (silent > config.maxOutageMs) gaveUp = true
        val seconds = min(silent, config.maxOutageMs) / 1000.0
        val driven = min(lastSpeedMps * seconds, config.maxDeadReckonM)
        val limit = max(lastGoodProgress, routeLengthM - config.endMarginM)
        val progress = min(lastGoodProgress + driven, limit)
        return Estimate(progress, lastSpeedMps, lastGoodTimeMs + (nowMs - lastGoodAtMs))
    }
}
