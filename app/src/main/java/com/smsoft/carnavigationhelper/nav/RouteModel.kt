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
)

/** A route from a start to a destination. Length and time are totals for all maneuvers. */
data class Route(
    val shape: List<RoutePoint>,
    val maneuvers: List<Maneuver>,
    val distanceMeters: Double,
    val durationSeconds: Double,
    /** Posted speed limits along [shape] in meters, empty when unknown. */
    val speedLimits: List<SpeedLimitSegment> = emptyList(),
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
     * A route that avoids [avoid] (a closed stretch). Engines that cannot do it answer Failed, never the unchanged route.
     */
    suspend fun route(from: RoutePoint, to: RoutePoint, language: NavLanguage, avoid: com.smsoft.carnavigationhelper.nav.events.Avoid): RouteResult =
        RouteResult.Failed("This routing engine cannot avoid a road stretch")
}
