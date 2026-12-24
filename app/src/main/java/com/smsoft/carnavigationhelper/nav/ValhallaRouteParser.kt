package com.smsoft.carnavigationhelper.nav

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put

/** Builds Valhalla route requests and turns its answers into our own [Route]. No Android classes. */
object ValhallaRouteParser {
    // Valhalla error codes that mean "there is no route here": no road near a place (171), no path (442, 443)
    private val noRouteCodes = setOf(171, 442, 443)
    private const val METERS_PER_MILE = 1609.344

    /** How far the road at the start may point away from the car's heading (degrees) to be taken as the start road. */
    const val HEADING_TOLERANCE_DEG = 45

    /**
     * [avoid] adds Valhalla's `exclude_polygons` (rings of [lon, lat]) or `exclude_locations`. Whether the engine of the
     * app honours them is only known from a real route; the request itself is checked by unit tests.
     * [heading] makes the route start in the driving direction (with its own tolerance and search radius); [fromHeading]
     * (degrees only) is the simpler form. Both are put on the start location only, so the route starts on the road and in
     * the direction the car is driving instead of turning it back onto the road it left.
     */
    fun requestJson(from: RoutePoint, to: RoutePoint, language: NavLanguage, avoid: com.smsoft.carnavigationhelper.nav.events.Avoid? = null, options: RouteOptions = RouteOptions.DEFAULT, knownGoodOnly: Boolean = false, relaxUnpaved: Boolean = false, fromHeading: Float? = null, heading: StartHeading? = null): String =
        buildJsonObject {
            put("locations", buildJsonArray {
                add(buildJsonObject {
                    put("lat", from.lat); put("lon", from.lon)
                    if (heading != null) {
                        put("heading", heading.degrees)
                        put("heading_tolerance", heading.toleranceDegrees)
                        put("radius", heading.radiusM)
                    } else if (fromHeading != null && fromHeading.isFinite()) {
                        put("heading", ((Math.round(fromHeading.toDouble()) % 360 + 360) % 360).toInt())
                        put("heading_tolerance", HEADING_TOLERANCE_DEG)
                    }
                })
                add(buildJsonObject { put("lat", to.lat); put("lon", to.lon) })
            })
            put("costing", "auto")
            // Lane guidance per maneuver (top level option; inside directions_options it is ignored)
            put("turn_lanes", true)
            // Route type and the avoid settings; [knownGoodOnly] is the retry after Valhalla rejected an option
            // [relaxUnpaved] is the retry after "no route" with unpaved roads allowed again
            put("costing_options", buildJsonObject { put("auto", if (knownGoodOnly) options.knownGoodCosting() else options.autoCosting(relaxUnpaved)) })
            if (avoid != null && avoid.polygons.isNotEmpty()) {
                put("exclude_polygons", buildJsonArray {
                    for (ring in avoid.polygons) add(buildJsonArray { for (p in ring) add(buildJsonArray { add(JsonPrimitive(p.lon)); add(JsonPrimitive(p.lat)) }) })
                })
            }
            if (avoid != null && avoid.locations.isNotEmpty()) {
                put("exclude_locations", buildJsonArray {
                    for (p in avoid.locations) add(buildJsonObject { put("lat", p.lat); put("lon", p.lon) })
                })
            }
            put("directions_options", buildJsonObject {
                put("language", language.valhallaCode)
                put("units", "kilometers")
            })
        }.toString()

    /** Maps an engine error (its code and message) to a result. */
    fun errorResult(code: Int?, message: String): RouteResult =
        if (code in noRouteCodes) RouteResult.NoRoute else RouteResult.Failed(message)

    /** The code in a message like "ValhallaError(code=171, No suitable edges near location)". */
    fun codeFromMessage(message: String?): Int? =
        message?.let { Regex("code=(\\d+)").find(it)?.groupValues?.get(1)?.toIntOrNull() }

    fun parse(json: String): RouteResult {
        val root = try {
            Json.parseToJsonElement(json).jsonObject
        } catch (e: Exception) {
            return RouteResult.Failed("The routing answer could not be read")
        }

        // The native wrapper reports failures as {"code": n, "message": "..."}, Valhalla itself as
        // {"error_code": n, "error": "..."}
        val errorCode = root.int("error_code") ?: root.int("code").takeIf { root["message"] != null }
        val errorMessage = root.string("error") ?: root.string("message")
        if (errorMessage != null && root["trip"] == null) return errorResult(errorCode, errorMessage)

        val trip = root["trip"] as? JsonObject ?: return RouteResult.Failed("The routing answer has no route")
        val legs = trip["legs"] as? JsonArray ?: return RouteResult.Failed("The routing answer has no route")
        if (legs.isEmpty()) return RouteResult.NoRoute

        val unitMeters = if (trip.string("units") == "miles") METERS_PER_MILE else 1000.0
        val shape = ArrayList<RoutePoint>()
        val maneuvers = ArrayList<Maneuver>()
        var distance = 0.0
        var duration = 0.0

        for (leg in legs) {
            val legObject = leg as? JsonObject ?: continue
            val legShape = Polyline.decode(legObject.string("shape").orEmpty())
            // The last point of a leg is the first point of the next one
            val offset = if (shape.isEmpty()) 0 else shape.size - 1
            if (shape.isEmpty()) shape += legShape else shape += legShape.drop(1)
            val legManeuvers = legObject["maneuvers"] as? JsonArray ?: JsonArray(emptyList())
            for (m in legManeuvers) {
                val o = m as? JsonObject ?: continue
                val length = (o.double("length") ?: 0.0) * unitMeters
                val time = o.double("time") ?: 0.0
                distance += length
                duration += time
                maneuvers += Maneuver(
                    type = o.int("type") ?: 0,
                    instruction = o.string("instruction").orEmpty(),
                    verbalPre = o.string("verbal_pre_transition_instruction"),
                    verbalPost = o.string("verbal_post_transition_instruction"),
                    streetNames = (o["street_names"] as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }
                        ?: emptyList(),
                    lengthMeters = length,
                    timeSeconds = time,
                    beginShapeIndex = offset + (o.int("begin_shape_index") ?: 0),
                    endShapeIndex = offset + (o.int("end_shape_index") ?: 0),
                    roundaboutExitCount = o.int("roundabout_exit_count") ?: 0,
                    towardNames = signTexts(o, "exit_toward_elements"),
                    exitNumber = signTexts(o, "exit_number_elements").firstOrNull(),
                    exitBranch = signTexts(o, "exit_branch_elements").firstOrNull(),
                    exitName = signTexts(o, "exit_name_elements").firstOrNull(),
                    verbalAlert = o.string("verbal_transition_alert_instruction")?.takeIf { it.isNotBlank() },
                    verbalSuccinct = o.string("verbal_succinct_transition_instruction")?.takeIf { it.isNotBlank() },
                    verbalMultiCue = o.bool("verbal_multi_cue"),
                    lanes = LaneGuidance.parse(o["lanes"]),
                )
            }
        }
        if (shape.size < 2 || maneuvers.isEmpty()) return RouteResult.NoRoute
        val summary = trip["summary"] as? JsonObject
        return RouteResult.Ok(Route(
            shape, maneuvers, distance, duration,
            hasToll = summary.bool("has_toll"), hasHighway = summary.bool("has_highway"), hasFerry = summary.bool("has_ferry"),
        ))
    }

    // Texts of one list of the sign of an exit or ramp: sign.<key>[].text
    private fun signTexts(o: JsonObject, key: String): List<String> {
        val sign = o["sign"] as? JsonObject ?: return emptyList()
        val list = sign[key] as? JsonArray ?: return emptyList()
        return list.mapNotNull { ((it as? JsonObject)?.get("text") as? JsonPrimitive)?.contentOrNull }
            .filter { it.isNotBlank() }
    }

    private fun JsonObject?.bool(key: String): Boolean = (this?.get(key) as? JsonPrimitive)?.booleanOrNull ?: false
    private fun JsonObject.int(key: String): Int? = (this[key] as? JsonPrimitive)?.intOrNull
    private fun JsonObject.double(key: String): Double? = (this[key] as? JsonPrimitive)?.doubleOrNull
    private fun JsonObject.string(key: String): String? =
        (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull
}
