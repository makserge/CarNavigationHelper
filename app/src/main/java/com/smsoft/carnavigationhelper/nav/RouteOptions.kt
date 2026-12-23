package com.smsoft.carnavigationhelper.nav

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** What the route looks for: the three choices of the setting "Route type". */
enum class RouteType(val stored: String) {
    FASTEST("fastest"),
    BALANCED("balanced"),
    SHORTEST("shortest");

    companion object {
        fun fromStored(value: String?): RouteType? = entries.firstOrNull { it.stored == value }

        /**
         * The route type from the stored values: the new key wins; else the old boolean key ("nav_route_shortest", an
         * explicit past choice) maps true to Shortest and false to Fastest; nothing stored gives Balanced.
         */
        fun migrate(storedType: String?, legacyShortest: Boolean?): RouteType =
            fromStored(storedType) ?: when (legacyShortest) {
                true -> SHORTEST
                false -> FASTEST
                null -> BALANCED
            }
    }
}

/**
 * The route settings as sent to Valhalla in `costing_options.auto`. Read from the preferences for every request
 * (first route, re-route, EV legs). Valhalla ignores options it does not know.
 */
data class RouteOptions(
    val type: RouteType = RouteType.BALANCED,
    val avoidTolls: Boolean = false,
    /** Field roads and unpaved roads. */
    val avoidUnpaved: Boolean = true,
    val avoidFerries: Boolean = false,
    val avoidMotorways: Boolean = false,
    /**
     * Roads with a road number are preferred over small roads without one. Not a Valhalla option: the answer is checked
     * and asked for again without the stretch ([NumberedRoadRefiner]). Not used for the route type Shortest.
     */
    val preferNumbered: Boolean = true,
) {
    /** True when the answer of the engine is checked for roads without a number. */
    val refinesNumbered: Boolean get() = preferNumbered && type != RouteType.SHORTEST

    /**
     * The members of `costing_options.auto`. Each option produces exactly its own keys. [relaxUnpaved] is the retry
     * after "no route": unpaved roads are allowed again (tracks stay strongly discouraged), for places that can only be
     * reached over one.
     */
    fun autoCosting(relaxUnpaved: Boolean): JsonObject =
        if (relaxUnpaved && avoidUnpaved) JsonObject(autoCosting() - "exclude_unpaved") else autoCosting()

    /** The members of `costing_options.auto`. Each option produces exactly its own keys. */
    fun autoCosting(): JsonObject = buildJsonObject {
        when (type) {
            RouteType.FASTEST -> put("use_distance", 0.0)
            RouteType.BALANCED -> put("use_distance", BALANCED_USE_DISTANCE)
            RouteType.SHORTEST -> put("shortest", true)
        }
        if (avoidTolls) {
            put("use_tolls", 0.0)
            put("exclude_cash_only_tolls", true)
        }
        if (avoidUnpaved) {
            put("exclude_unpaved", true)
            put("use_tracks", 0.0)
        } else {
            put("use_tracks", 0.5)
        }
        if (avoidFerries) put("use_ferry", 0.0)
        if (avoidMotorways) put("use_highways", 0.0)
        // Service and private roads: always strongly discouraged, not a setting
        put("service_penalty", SERVICE_PENALTY)
    }

    /** What worked before the new options existed: only `shortest`, or nothing. Used for the one retry. */
    fun knownGoodCosting(): JsonObject = buildJsonObject {
        if (type == RouteType.SHORTEST) put("shortest", true)
    }

    companion object {
        const val BALANCED_USE_DISTANCE = 0.3
        const val SERVICE_PENALTY = 30
        val DEFAULT = RouteOptions()
    }
}

/** What the engine tells about a route request, for the debug log and the toll notice. */
object RouteRequestLog {
    /** One line per request: the options sent and the summary of the answer. */
    fun line(options: RouteOptions, route: Route): String =
        "route request options=${options.autoCosting()} distance_m=${route.distanceMeters.toLong()} time_s=${route.durationSeconds.toLong()} " +
            "has_toll=${route.hasToll} has_highway=${route.hasHighway} has_ferry=${route.hasFerry}"

    fun failure(options: RouteOptions, request: String, message: String): String =
        "route request failed options=${options.autoCosting()} message=$message request=$request"

    /** True when the route has toll roads although the user chose to avoid them (Valhalla cannot forbid tolls absolutely). */
    fun tollNotice(avoidTolls: Boolean, route: Route): Boolean = avoidTolls && route.hasToll
}

/**
 * Coroutine context marker for an off-route re-route: numbered-roads refinement is capped (one extra request, skipped when the first answer was slow). Used for
 * the off-route re-route, where every second of waiting is distance driven without guidance.
 */
object SingleRequestRoute : kotlin.coroutines.AbstractCoroutineContextElement(Key) {
    object Key : kotlin.coroutines.CoroutineContext.Key<SingleRequestRoute>
}
