package com.smsoft.carnavigationhelper.nav

import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.sin

/** Follow state of the navigation camera. */
sealed interface FollowState {
    /** The camera is driven to the car at each position update. */
    data object Following : FollowState

    /** The user moved the map: following is paused since [sinceMs], the recenter button shows. */
    data class UserPanned(val sinceMs: Long) : FollowState

    /** Back to the car: the next camera move is the return, then [Following]. */
    data object Returning : FollowState
}

/**
 * Decision logic of the follow camera (pure, unit-tested). Inputs: user gesture, zoom button, timer tick, recenter
 * button, navigation start and stop. The Compose layer only does what [state] and the return values say.
 */
class FollowStateMachine(private val returnDelayMs: Long = NavUiLogic.RECENTER_DELAY_MS) {
    var state: FollowState = FollowState.Following
        private set

    var navigating: Boolean = false
        private set

    /** The camera must be moved to the car now (position updates, return). */
    val drivesCamera: Boolean get() = navigating && state !is FollowState.UserPanned

    /** The recenter button shows only while following is paused. */
    val showRecenter: Boolean get() = navigating && state is FollowState.UserPanned

    /** Navigation starts: follow from the first position on. */
    fun navigationStarted() {
        navigating = true
        state = FollowState.Following
    }

    fun navigationStopped() {
        navigating = false
        state = FollowState.Following
    }

    /** The user panned, zoomed or rotated the map with a finger: following pauses. */
    fun userGesture(nowMs: Long) {
        if (navigating) state = FollowState.UserPanned(nowMs)
    }

    /** A zoom button keeps following: the camera stays on the car, a pause is not extended or ended. */
    fun zoomButton() {
        // nothing changes: the zoom is applied around the camera target
    }

    /** The recenter button: return to the car now. */
    fun recenterPressed() {
        if (navigating && state is FollowState.UserPanned) state = FollowState.Returning
    }

    /** Timer tick: after [returnDelayMs] of pause the camera returns by itself. */
    fun tick(nowMs: Long) {
        val s = state
        if (navigating && s is FollowState.UserPanned && nowMs - s.sinceMs >= returnDelayMs) state = FollowState.Returning
    }

    /** The camera was moved to the car: a return is finished. */
    fun cameraDriven() {
        if (state is FollowState.Returning) state = FollowState.Following
    }
}

/** Pure camera maths of the follow camera (unit-tested). */
object FollowCamera {
    /** The camera is moved at most once per second. */
    const val MIN_INTERVAL_MS = 1_000L

    /** Duration of one eased camera move (the first move, a return to the car, the overview). */
    const val EASE_MS = 800

    /**
     * A normal follow move runs without easing for as long as the fixes are apart, so position, bearing and zoom
     * glide from one fix to the next instead of starting and stopping every second. [FOLLOW_MOVE_MS] is used while
     * the interval is not known; a measured interval is kept inside [FOLLOW_MOVE_MIN_MS]..[FOLLOW_MOVE_MAX_MS] (a
     * late fix must not make the map crawl).
     */
    const val FOLLOW_MOVE_MS = 1_000
    const val FOLLOW_MOVE_MIN_MS = 300
    const val FOLLOW_MOVE_MAX_MS = 1_500

    /** Without a new fix for this long the camera is moved anyway (standing car: zoom and bearing still settle). */
    const val LATE_FIX_MS = 1_600L

    /**
     * Duration of the glide to a new fix: the time since the fix before it ([previousFixMs], [fixMs] are the times of
     * the fixes or of their arrival), so the move ends about when the next fix comes.
     */
    fun moveDurationMs(previousFixMs: Long?, fixMs: Long?): Int {
        if (previousFixMs == null || fixMs == null) return FOLLOW_MOVE_MS
        val interval = fixMs - previousFixMs
        if (interval <= 0L) return FOLLOW_MOVE_MS
        return interval.coerceIn(FOLLOW_MOVE_MIN_MS.toLong(), FOLLOW_MOVE_MAX_MS.toLong()).toInt()
    }

    /** True when no fix moved the camera for [LATE_FIX_MS]: the timer moves it then. */
    fun lateMoveDue(lastMoveMs: Long?, nowMs: Long): Boolean = lastMoveMs == null || nowMs - lastMoveMs >= LATE_FIX_MS

    /** Below this speed (m/s, about 3.6 km/h) a GPS bearing is noise. */
    const val MIN_BEARING_SPEED_MPS = 1.0f

    /** The route direction is taken from the road this many meters ahead. */
    const val LOOK_AHEAD_M = 30.0

    fun moveDue(lastMoveMs: Long?, nowMs: Long): Boolean = lastMoveMs == null || nowMs - lastMoveMs >= MIN_INTERVAL_MS

    /** The GPS bearing normalised to 0..360, or null when it is missing, not a number, or the car is (almost) standing. */
    fun validBearing(bearingDeg: Float?, speedMps: Float?): Double? {
        if (bearingDeg == null || bearingDeg.isNaN() || bearingDeg.isInfinite()) return null
        if (bearingDeg < 0f || bearingDeg > 360f) return null
        if (speedMps != null && speedMps < MIN_BEARING_SPEED_MPS) return null
        return bearingDeg.toDouble() % 360.0
    }

    /** GPS bearing when valid, else the direction of the route ahead, else null (keep the current bearing). */
    fun bearing(bearingDeg: Float?, speedMps: Float?, shape: RouteProgressShape?, progressMeters: Double): Double? =
        validBearing(bearingDeg, speedMps) ?: shape?.bearingAt(progressMeters, LOOK_AHEAD_M)

    /** Initial bearing from [a] to [b] in degrees 0..360 (north 0, east 90). */
    fun bearingBetween(a: RoutePoint, b: RoutePoint): Double {
        val lat1 = Math.toRadians(a.lat)
        val lat2 = Math.toRadians(b.lat)
        val dLon = Math.toRadians(b.lon - a.lon)
        val y = sin(dLon) * cos(lat2)
        val x = cos(lat1) * sin(lat2) - sin(lat1) * cos(lat2) * cos(dLon)
        return (Math.toDegrees(atan2(y, x)) + 360.0) % 360.0
    }
}

/**
 * Automatic zoom limits: [farZoom] is the furthest the camera zooms out (motorway), [nearZoom] the closest it zooms
 * in (at a junction). Between them the zoom comes from the road that should be visible ahead ([AutoZoom]). With
 * [enabled] false the camera keeps a fixed zoom in the middle of the range.
 */
data class AutoZoomConfig(
    val enabled: Boolean = true,
    val farZoom: Double = AutoZoom.DEFAULT_FAR,
    val nearZoom: Double = AutoZoom.DEFAULT_NEAR,
) {
    /** Both values inside [AutoZoom.FAR_RANGE] / [AutoZoom.NEAR_RANGE], at least [AutoZoom.MIN_SPAN] apart. */
    fun sanitized(): AutoZoomConfig {
        val near = nearZoom.takeIf { it.isFinite() }?.coerceIn(AutoZoom.NEAR_RANGE) ?: AutoZoom.DEFAULT_NEAR
        val far = farZoom.takeIf { it.isFinite() }?.coerceIn(AutoZoom.FAR_RANGE) ?: AutoZoom.DEFAULT_FAR
        return copy(farZoom = minOf(far, near - AutoZoom.MIN_SPAN), nearZoom = near)
    }
}

/**
 * What the follow camera sees ahead of the car, for the conversion between a distance on the road and a zoom: the
 * latitude, the height of the map view, how far the car is below the top of the free map area on the screen
 * ([aheadDp]) and the tilt. The defaults are the car box (910 x 448 dp) in Central Europe.
 */
data class ZoomView(
    val latDeg: Double = 49.0,
    val viewHeightDp: Double = 448.0,
    val aheadDp: Double = 268.0,
    val tiltDeg: Double = NavUiLogic.TILT_DEGREES,
)

/**
 * Pure zoom logic of the follow camera (unit-tested), like Waze: the zoom follows the length of road that should be
 * visible ahead of the car, not the speed directly.
 *
 * - Without a maneuver near: the road ahead is what the car drives in [lookAheadSeconds] (12 s in town, growing to
 *   50 s on the motorway), at least [MIN_AHEAD_M] and at most [MAX_AHEAD_M].
 * - A maneuver inside that range: the car and the maneuver point are framed together (the junction at
 *   1 / [FRAME_FACTOR] of the way up), so the view zooms in steadily while the car comes closer, down to
 *   [JUNCTION_AHEAD_M] at the turn. After the turn the next maneuver is far again and the view goes back out.
 * - The distance is turned into a zoom with the real geometry ([ZoomView]: latitude, view height, place of the car
 *   on the screen, tilt), inside the limits of the setting ([AutoZoomConfig]).
 * - The speed is low-pass filtered ([filteredKmh]) and [smooth] moves the applied zoom a part of the way per update,
 *   so the view changes over a few seconds when the car slows down or speeds up: it glides, without steps and
 *   without pumping with every change of the speed.
 *
 * All constants to tune after a drive are in the block below.
 */
object AutoZoom {
    // ---- Tuning ----------------------------------------------------------------------------------------------

    /** Limits of the setting and their defaults: the furthest out (motorway) and the closest in (junction). */
    const val DEFAULT_FAR = 14.0
    const val DEFAULT_NEAR = 18.0
    val FAR_RANGE = 12.0..16.5
    val NEAR_RANGE = 15.0..19.0
    const val MIN_SPAN = 0.5

    /**
     * Road visible ahead when slow or standing: on the wide, low car screen 200 m still shows the next cross streets. And the most on the motorway.
     */
    const val MIN_AHEAD_M = 200.0
    const val MAX_AHEAD_M = 1_900.0

    /** Seconds of driving visible ahead up to [TOWN_KMH], growing linearly to [FAST_SECONDS] at [FAST_KMH]. */
    const val TOWN_SECONDS = 12.0
    const val FAST_SECONDS = 50.0
    const val TOWN_KMH = 50
    const val FAST_KMH = 130

    /** The maneuver point is framed with this much room beyond it. */
    const val FRAME_FACTOR = 1.15

    /** Road visible ahead at the turn itself: the junction is shown close. */
    const val JUNCTION_AHEAD_M = 120.0

    /**
     * 17a: the framing of a maneuver never shows less road ahead than the car drives in this many seconds. At 130 km/h the
     * 120 m of the junction view were 3 s of road at zoom 18: the map tiles of that zoom (over-zoomed, each one a full
     * layout of its parent tile) could not be made as fast as the car crossed them, the map stood still or went blank at
     * exactly the motorway interchanges, and the load delayed everything else. In town (below about 54 km/h) nothing changes.
     */
    const val JUNCTION_MIN_SECONDS = 8.0

    /** Time constant of the low-pass filter of the speed, in seconds. */
    const val SPEED_FILTER_SECONDS = 2.0

    /** A change below this is ignored; else the zoom moves [SMOOTH_SHARE] of the way, at most [MAX_STEP] per update. */
    const val DEADBAND = 0.03
    const val SMOOTH_SHARE = 0.5
    const val MAX_STEP = 0.5

    /**
     * 18a: the camera zoom crosses a whole zoom level (where the map swaps its tiles for those of the next level and lays
     * out every street name again, and where label layers with a minzoom switch on or off) only when the wanted zoom is
     * this far beyond it. See [holdTileLevel].
     */
    const val TILE_LEVEL_HYSTERESIS = 0.2

    // ----------------------------------------------------------------------------------------------------------

    /**
     * The speed for the zoom: [kmh] low-pass filtered with [SPEED_FILTER_SECONDS], [dtSeconds] after [previous]
     * (null for the first value). Braking for a traffic light or a short burst does not move the zoom at once.
     */
    fun filteredKmh(previous: Double?, kmh: Number?, dtSeconds: Double): Double {
        val v = (kmh?.toDouble() ?: 0.0).coerceAtLeast(0.0)
        if (previous == null || !previous.isFinite()) return v
        val dt = dtSeconds.coerceIn(0.0, 10.0)
        val share = 1.0 - kotlin.math.exp(-dt / SPEED_FILTER_SECONDS)
        return previous + (v - previous) * share
    }

    /** Meters per dp at zoom 0 on the equator (512 dp tiles). */
    private const val METERS_PER_DP_Z0 = 40_075_016.686 / 512.0

    /** The camera is this many view heights away from the point it looks at (vertical field of view of 36.87 degrees). */
    private const val CAMERA_DISTANCE = 1.5

    fun lookAheadSeconds(kmh: Number?): Double {
        val v = (kmh?.toDouble() ?: 0.0).coerceIn(0.0, FAST_KMH.toDouble())
        if (v <= TOWN_KMH) return TOWN_SECONDS
        return TOWN_SECONDS + (FAST_SECONDS - TOWN_SECONDS) * (v - TOWN_KMH) / (FAST_KMH - TOWN_KMH).toDouble()
    }

    /** Road that should be visible ahead by the speed alone, in meters. */
    fun lookAheadM(kmh: Number?): Double {
        val v = (kmh?.toDouble() ?: 0.0).coerceAtLeast(0.0)
        return (v / 3.6 * lookAheadSeconds(v)).coerceIn(MIN_AHEAD_M, MAX_AHEAD_M)
    }

    /**
     * Road that should be visible ahead with the next maneuver [maneuverDistanceM] away: the speed range, or less
     * when the maneuver is inside it (car and junction framed), never less than [JUNCTION_AHEAD_M].
     */
    fun wantedAheadM(kmh: Number?, maneuverDistanceM: Double?): Double {
        val bySpeed = lookAheadM(kmh)
        val d = maneuverDistanceM
        if (d == null || d.isNaN() || d < 0.0) return bySpeed
        val bySeconds = (kmh?.toDouble() ?: 0.0).coerceAtLeast(0.0) / 3.6 * JUNCTION_MIN_SECONDS
        return minOf(bySpeed, maxOf(JUNCTION_AHEAD_M, bySeconds, d * FRAME_FACTOR))
    }

    /**
     * Length of ground, in dp at the scale of the car's position, between the car and the top of the free map area
     * on the tilted map: the camera looks at the car from [CAMERA_DISTANCE] view heights away.
     */
    fun groundAheadDp(view: ZoomView): Double {
        val distance = CAMERA_DISTANCE * view.viewHeightDp.coerceAtLeast(1.0)
        val tilt = Math.toRadians(view.tiltDeg.coerceIn(0.0, 60.0))
        val up = kotlin.math.atan(view.aheadDp.coerceAtLeast(1.0) / distance)
        // Never up to the horizon
        val angle = minOf(tilt + up, Math.toRadians(85.0))
        return distance * cos(tilt) * (kotlin.math.tan(angle) - kotlin.math.tan(tilt))
    }

    /** The zoom at which [aheadM] meters of road are visible between the car and the top of the free map area. */
    fun zoomForAhead(aheadM: Double, view: ZoomView): Double {
        val metersPerDp = aheadM.coerceAtLeast(1.0) / groundAheadDp(view)
        val atZoom0 = METERS_PER_DP_Z0 * cos(Math.toRadians(view.latDeg.coerceIn(-80.0, 80.0)))
        return kotlin.math.ln(atZoom0 / metersPerDp) / kotlin.math.ln(2.0)
    }

    /** Meters of road visible ahead of the car at [zoom] (the inverse of [zoomForAhead]). */
    fun aheadForZoom(zoom: Double, view: ZoomView): Double {
        val atZoom0 = METERS_PER_DP_Z0 * cos(Math.toRadians(view.latDeg.coerceIn(-80.0, 80.0)))
        return atZoom0 / Math.pow(2.0, zoom) * groundAheadDp(view)
    }

    /** The zoom the camera should have: from the road to show ahead, inside the limits of [config]. */
    fun target(kmh: Number?, maneuverDistanceM: Double?, config: AutoZoomConfig, view: ZoomView = ZoomView()): Double {
        val c = config.sanitized()
        if (!c.enabled) return (c.farZoom + c.nearZoom) / 2.0
        return zoomForAhead(wantedAheadM(kmh, maneuverDistanceM), view).coerceIn(c.farZoom, c.nearZoom)
    }

    /**
     * The zoom to apply now: [applied] stays when [target] is within the dead band, else it moves [SMOOTH_SHARE] of
     * the way and at most [MAX_STEP] (one update per second: a glide, no steps, no pumping with a jittering speed).
     */
    fun smooth(applied: Double?, target: Double): Double = smooth(applied, target, 1.0)

    /**
     * 17a: the same glide by the clock. [dtSeconds] is the time since the last update: [SMOOTH_SHARE] of the way and at most
     * [MAX_STEP] PER SECOND, however often the camera is moved. The dead reckoning moves the camera five times a second;
     * with a step per call the zoom ran five times as fast (up to 2.5 levels a second) in and out at every maneuver.
     */
    fun smooth(applied: Double?, target: Double, dtSeconds: Double): Double {
        if (applied == null) return target
        val diff = target - applied
        if (kotlin.math.abs(diff) < DEADBAND) return applied
        val dt = if (dtSeconds.isNaN()) 1.0 else dtSeconds.coerceIn(0.0, 2.0)
        val share = 1.0 - Math.pow(1.0 - SMOOTH_SHARE, dt)
        val cap = MAX_STEP * dt
        return applied + (diff * share).coerceIn(-cap, cap)
    }

    /**
     * 18a: the zoom to give the camera, [wanted] kept on the side of the last whole zoom level the camera was on ([previous],
     * the last value this function returned) until it is [TILE_LEVEL_HYSTERESIS] beyond the level. The automatic zoom glides
     * with the speed; a speed that holds the zoom near a whole level (16.0 and a little more or less) made the map swap
     * between the tiles of two levels again and again, and with every swap the street names along the roads went away and
     * came back at other places ("street names are flashing"). A real change of the zoom still crosses the level, once.
     */
    fun holdTileLevel(previous: Double?, wanted: Double): Double {
        if (previous == null || !previous.isFinite() || !wanted.isFinite()) return wanted
        val from = kotlin.math.floor(previous)
        val to = kotlin.math.floor(wanted)
        if (from == to) return wanted
        return if (to > from) {
            // zooming in over the level [to]: stay just below it until the wanted zoom is clearly above
            if (wanted - to < TILE_LEVEL_HYSTERESIS) to - TILE_LEVEL_EPSILON else wanted
        } else {
            // zooming out below the level [to] + 1: stay on it until the wanted zoom is clearly below
            if (to + 1.0 - wanted < TILE_LEVEL_HYSTERESIS) to + 1.0 else wanted
        }
    }

    private const val TILE_LEVEL_EPSILON = 0.001
}
