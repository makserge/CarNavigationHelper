package com.smsoft.carnavigationhelper.nav

import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.roundToInt

/** Pure formatting and camera rules of the navigation display (unit-tested). */
object NavUiLogic {
    /** Where the car is relative to a road event stretch: before it ([Ahead]) or inside it ([Inside], with the length still to go). */
    sealed interface RoadEventStatus {
        data class Ahead(val meters: Double) : RoadEventStatus
        data class Inside(val leftMeters: Double) : RoadEventStatus
    }

    /** A stretch the car is already inside shows what is left of it, not "in 0 m". Point events and later ones are [RoadEventStatus.Ahead]. */
    fun roadEventStatus(startAlongMeters: Double, endAlongMeters: Double, progressMeters: Double): RoadEventStatus =
        if (endAlongMeters > startAlongMeters && progressMeters >= startAlongMeters && progressMeters <= endAlongMeters) {
            RoadEventStatus.Inside(endAlongMeters - progressMeters)
        } else {
            RoadEventStatus.Ahead((startAlongMeters - progressMeters).coerceAtLeast(0.0))
        }

    /** The mute button shows "muted" for the mute switch and also for a voice volume of 0, which is silent too. */
    fun voiceMuted(muteSwitch: Boolean, volumePercent: Int): Boolean = muteSwitch || volumePercent <= 0

    /** Time left as "42 min" or "1 h 05 min". Rounds up to a whole minute, at least 1 min while time is left. */
    fun remainingTimeText(seconds: Double): String {
        val totalMin = if (seconds <= 0.0) 0 else maxOf(1, ceil(seconds / 60.0 - 1e-9).toInt())
        val h = totalMin / 60
        val m = totalMin % 60
        return if (h == 0) "$m min" else String.format(java.util.Locale.US, "%d h %02d min", h, m)
    }

    /** Arrival as a clock text in [format]. */
    fun arrivalClock(nowMs: Long, secondsLeft: Double, format: java.text.DateFormat): String =
        format.format(java.util.Date(nowMs + (secondsLeft * 1000).toLong()))

    /** The speed for the badge in whole km/h. Null when unknown. Standing still and noise (below 1 km/h) show 0. */
    fun speedKmh(mps: Float?): Int? {
        if (mps == null || mps.isNaN() || mps < 0f) return null
        val kmh = mps * 3.6
        return if (kmh < 1.0) 0 else kmh.roundToInt()
    }

    enum class SpeedState { NORMAL, WARN, OVER }

    /** Only with a known posted [limitKmh] the badge changes colour. Amber up to 5 km/h over, red above. */
    fun speedState(kmh: Int?, limitKmh: Int?): SpeedState {
        if (kmh == null || limitKmh == null || limitKmh <= 0) return SpeedState.NORMAL
        return when {
            kmh <= limitKmh -> SpeedState.NORMAL
            kmh <= limitKmh + 5 -> SpeedState.WARN
            else -> SpeedState.OVER
        }
    }

    /** Camera zoom for the speed: close when slow (17.5 at standstill), further when fast (15.0 at 130 km/h). */
    fun zoomForSpeed(kmh: Int?): Double {
        val v = (kmh ?: 0).coerceIn(0, 130)
        return ZOOM_SLOW + (ZOOM_FAST - ZOOM_SLOW) * v / 130.0
    }

    /** True when a new zoom differs enough from the last applied one to start a new animation. */
    fun zoomChangeWorthIt(applied: Double?, target: Double): Boolean =
        applied == null || abs(applied - target) >= ZOOM_STEP

    /** The route line is redrawn at most every 2 seconds (the GeoJSON of a long route is costly), and when the progress moved by 15 m or more. */
    fun routeRedrawDue(lastProgress: Double?, progress: Double, lastMs: Long, nowMs: Long): Boolean =
        lastProgress == null || (nowMs - lastMs >= 2_000L && abs(progress - lastProgress) >= 15.0)

    const val ZOOM_SLOW = 17.5
    const val ZOOM_FAST = 15.0
    const val ZOOM_STEP = 0.2
    const val TILT_DEGREES = 45.0

    /** After the user panned away the camera follows again after this time. */
    const val RECENTER_DELAY_MS = 8_000L

    const val MAP_ZOOM_MIN = 2.0
    const val MAP_ZOOM_MAX = 19.0
    /** Zoom of the map at app start, when the own position is known: the closest zoom the map offers, the position in the middle of the screen. */
    const val IDLE_ZOOM = MAP_ZOOM_MAX

    /** After a zoom button press a tracking dismissal within this time is not a pan by the user. */
    const val PROGRAMMATIC_WINDOW_MS = 2_000L

    /** The zoom after pressing + (delta 1) or - (delta -1) once, kept inside the map's zoom range. */
    fun steppedZoom(current: Double, delta: Int): Double = (current + delta).coerceIn(MAP_ZOOM_MIN, MAP_ZOOM_MAX)

    /** Zoom of the follow camera: the speed based zoom plus what the zoom buttons added, kept inside the map's range. */
    fun followZoom(kmh: Int?, manualOffset: Double): Double =
        (zoomForSpeed(kmh) + manualOffset).coerceIn(MAP_ZOOM_MIN, MAP_ZOOM_MAX)

    /** The offset the zoom buttons add, after one step from the camera's [currentZoom] while the speed zoom is [speedZoom]. */
    fun manualOffsetAfterStep(currentZoom: Double, delta: Int, speedZoom: Double): Double =
        steppedZoom(currentZoom, delta) - speedZoom

    /** True while a camera change started by the app (a zoom button) may still dismiss the tracking mode. */
    fun isProgrammaticChange(nowMs: Long, programmaticUntilMs: Long): Boolean = nowMs < programmaticUntilMs

    /** A tracking dismissal means "the user panned away" only while navigating and not for an app-made camera change. */
    fun dismissIsUserPan(navigating: Boolean, nowMs: Long, programmaticUntilMs: Long): Boolean =
        navigating && !isProgrammaticChange(nowMs, programmaticUntilMs)
}

/** The route shape with cumulative distances: cuts the part that was already driven away. */
class RouteProgressShape(val shape: List<RoutePoint>) {
    private val cum = DoubleArray(shape.size).also {
        for (i in 1 until shape.size) it[i] = it[i - 1] + shape[i - 1].distanceTo(shape[i])
    }
    val totalMeters: Double get() = if (cum.isEmpty()) 0.0 else cum[cum.size - 1]

    /** The points ahead of [progressMeters]: starts with the interpolated point at the progress. */
    fun ahead(progressMeters: Double): List<RoutePoint> {
        if (shape.size < 2 || progressMeters <= 0.0) return shape
        if (progressMeters >= totalMeters) return listOf(shape.last())
        val i = segment(progressMeters)
        return listOf(interpolate(i, progressMeters)) + shape.subList(i + 1, shape.size)
    }

    /** The driven part: from the first point up to the interpolated point at the progress. */
    fun driven(progressMeters: Double): List<RoutePoint> {
        if (shape.size < 2 || progressMeters <= 0.0) return emptyList()
        if (progressMeters >= totalMeters) return shape
        val i = segment(progressMeters)
        return shape.subList(0, i + 1) + interpolate(i, progressMeters)
    }

    /** The part of the line from [fromMeters] to [toMeters] (clamped to the line), with interpolated ends. */
    fun between(fromMeters: Double, toMeters: Double): List<RoutePoint> {
        if (shape.size < 2) return shape
        val from = fromMeters.coerceIn(0.0, totalMeters)
        val to = toMeters.coerceIn(from, totalMeters)
        if (to <= from) return emptyList()
        val i = segment(from)
        val j = segment(to)
        val result = ArrayList<RoutePoint>(j - i + 2)
        result += interpolate(i, from)
        for (k in i + 1..j) result += shape[k]
        if (to > cum[j]) result += interpolate(minOf(j, shape.size - 2), to)
        return result
    }

    /** The point at [progressMeters] along the shape (clamped to its ends). Null for an empty shape. */
    fun pointAt(progressMeters: Double): RoutePoint? {
        if (shape.isEmpty()) return null
        if (shape.size < 2 || progressMeters <= 0.0) return shape.first()
        if (progressMeters >= totalMeters) return shape.last()
        return interpolate(segment(progressMeters), progressMeters)
    }

    /**
     * Direction of the route at [progressMeters]: from the point there to the point [lookAheadMeters] further.
     * At the very end the last segment is used. Null when the shape has no length.
     */
    fun bearingAt(progressMeters: Double, lookAheadMeters: Double): Double? {
        if (shape.size < 2 || totalMeters <= 0.0) return null
        val from = progressMeters.coerceIn(0.0, totalMeters)
        var to = from + lookAheadMeters
        var start = from
        if (to > totalMeters) {
            to = totalMeters
            start = maxOf(0.0, totalMeters - lookAheadMeters)
        }
        val a = pointAt(start) ?: return null
        val b = pointAt(to) ?: return null
        if (a == b) return null
        return FollowCamera.bearingBetween(a, b)
    }

    // index i with cum[i] <= d < cum[i+1]
    private fun segment(d: Double): Int {
        var lo = 0
        var hi = cum.size - 1
        while (hi - lo > 1) {
            val mid = (lo + hi) ushr 1
            if (cum[mid] <= d) lo = mid else hi = mid
        }
        return lo
    }

    private fun interpolate(i: Int, d: Double): RoutePoint {
        val len = cum[i + 1] - cum[i]
        val t = if (len > 0) ((d - cum[i]) / len).coerceIn(0.0, 1.0) else 0.0
        val a = shape[i]
        val b = shape[i + 1]
        return RoutePoint(a.lat + (b.lat - a.lat) * t, a.lon + (b.lon - a.lon) * t)
    }
}
