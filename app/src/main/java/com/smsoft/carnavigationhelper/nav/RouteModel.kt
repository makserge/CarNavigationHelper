package com.smsoft.carnavigationhelper.nav

import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

/** A position on the map, in degrees. */
data class RoutePoint(val lat: Double, val lon: Double) {
    /** Straight distance to [other] in meters (haversine, good enough for navigation). */
    fun distanceTo(other: RoutePoint): Double {
        val r = 6_371_000.0
        val dLat = Math.toRadians(other.lat - lat)
        val dLon = Math.toRadians(other.lon - lon)
        val a = sin(dLat / 2) * sin(dLat / 2) +
            cos(Math.toRadians(lat)) * cos(Math.toRadians(other.lat)) * sin(dLon / 2) * sin(dLon / 2)
        return 2 * r * atan2(sqrt(a), sqrt(1 - a))
    }
}

/** Language of the spoken and written instructions. */
enum class NavLanguage(val tag: String, val valhallaCode: String) {
    ENGLISH("en", "en-US"),
    GERMAN("de", "de-DE");

    companion object {
        fun fromTag(tag: String?): NavLanguage = entries.firstOrNull { it.tag == tag } ?: ENGLISH
    }
}

/**
 * One step of the route: a turn or another maneuver and the way up to the next one.
 *
 * [beginShapeIndex] is the index in [Route.shape] where the maneuver happens. The texts come from the routing
 * engine in the requested language: [instruction] is the written text, [verbalPre] is said before the
 * maneuver, [verbalPost] right after it.
 */
data class Maneuver(
    val type: Int,
    val instruction: String,
    val verbalPre: String?,
    val verbalPost: String?,
    val streetNames: List<String>,
    val lengthMeters: Double,
    val timeSeconds: Double,
    val beginShapeIndex: Int,
    val endShapeIndex: Int,
    /** Roundabout: the exit to take (1 = first), 0 when unknown or no roundabout. */
    val roundaboutExitCount: Int = 0,
    /** Sign texts toward which an exit or ramp leads, may be empty. */
    val towardNames: List<String> = emptyList(),
    /** Exit number of the sign of an exit or ramp ("32"), null when the sign has none. */
    val exitNumber: String? = null,
    /** Road the exit branches to on the sign ("A 93"), null when unknown. */
    val exitBranch: String? = null,
    /** Name on the exit sign, null when unknown. */
    val exitName: String? = null,
    /** Valhalla's short alert ("verbal_transition_alert_instruction", "Turn left."), null when the engine gave none. */
    val verbalAlert: String? = null,
    /** Valhalla's succinct text ("verbal_succinct_transition_instruction", "Turn left."), null when the engine gave none. */
    val verbalSuccinct: String? = null,
    /** The text of this maneuver already says the next one ("then turn right", "verbal_multi_cue"). */
    val verbalMultiCue: Boolean = false,
    /** Lanes of the road before this maneuver (Valhalla `turn_lanes`), left to right; empty when the engine gave none. */
    val lanes: List<Lane> = emptyList(),
)

/** A route from a start to a destination. Length and time are totals for all maneuvers. */
data class Route(
    val shape: List<RoutePoint>,
    val maneuvers: List<Maneuver>,
    val distanceMeters: Double,
    val durationSeconds: Double,
    /** Posted speed limits along [shape] in meters, empty when unknown. */
    val speedLimits: List<SpeedLimitSegment> = emptyList(),
    /** From the Valhalla summary: the route uses toll roads, motorways, ferries. */
    val hasToll: Boolean = false,
    val hasHighway: Boolean = false,
    val hasFerry: Boolean = false,
)

sealed interface RouteResult {
    data class Ok(val route: Route) : RouteResult

    /** The engine has no route between the two places, for example outside the installed regions. */
    data object NoRoute : RouteResult

    /** There are no routing tiles installed. */
    data object NoTiles : RouteResult

    data class Failed(val message: String) : RouteResult
}

/** Calculates routes. The first implementation is Valhalla, offline on the phone. */
interface RoutingEngine {
    suspend fun route(from: RoutePoint, to: RoutePoint, language: NavLanguage): RouteResult

    /**
     * A route that starts in the direction [heading] (degrees clockwise from north) the car is driving; null = no heading.
     * Engines that cannot use a heading ignore it.
     */
    suspend fun route(from: RoutePoint, to: RoutePoint, language: NavLanguage, heading: Float?): RouteResult =
        route(from, to, language)

    /**
     * A route that avoids [avoid] (a closed stretch). Engines that cannot do it answer Failed, never the unchanged route.
     */
    suspend fun route(from: RoutePoint, to: RoutePoint, language: NavLanguage, avoid: com.smsoft.carnavigationhelper.nav.events.Avoid): RouteResult =
        RouteResult.Failed("This routing engine cannot avoid a road stretch")

    /** Like the others, and the route starts in the direction [heading]. Engines that cannot do it ignore the heading. */
    suspend fun route(
        from: RoutePoint, to: RoutePoint, language: NavLanguage,
        avoid: com.smsoft.carnavigationhelper.nav.events.Avoid?, heading: StartHeading?,
    ): RouteResult = if (avoid == null) route(from, to, language, heading?.degrees?.toFloat()) else route(from, to, language, avoid)
}

/**
 * The direction the car drives in at the start of a route: without it a route may begin backwards or on the opposite
 * carriageway. Roads within [radiusM] of the position are considered, not only the nearest one.
 */
data class StartHeading(val degrees: Int, val toleranceDegrees: Int, val radiusM: Int) {
    companion object {
        /** Slower than this the bearing of a position is noise. */
        const val MIN_SPEED_MPS = 3f
        const val TOLERANCE_DEGREES = 60
        const val MIN_RADIUS_M = 15
        const val MAX_RADIUS_M = 60

        /** Null when the car stands or the direction is unknown. */
        fun of(fix: LocationFix): StartHeading? {
            val bearing = fix.bearingDeg?.takeIf { it.isFinite() } ?: return null
            val speed = fix.speedMps ?: return null
            if (!(speed > MIN_SPEED_MPS)) return null
            val degrees = Math.floorMod(Math.round(bearing), 360)
            val radius = fix.accuracyM?.takeIf { it.isFinite() }?.toInt() ?: MIN_RADIUS_M
            return StartHeading(degrees, TOLERANCE_DEGREES, radius.coerceIn(MIN_RADIUS_M, MAX_RADIUS_M))
        }
    }
}

/** A route from the position and direction of [fix]; asked again without the direction when there is none with it. */
suspend fun RoutingEngine.routeFrom(
    fix: LocationFix, to: RoutePoint, language: NavLanguage, avoid: com.smsoft.carnavigationhelper.nav.events.Avoid? = null,
): RouteResult {
    val heading = StartHeading.of(fix)
    val result = route(fix.point, to, language, avoid, heading)
    if (heading == null || result is RouteResult.Ok || result is RouteResult.NoTiles) return result
    return route(fix.point, to, language, avoid, null)
}
