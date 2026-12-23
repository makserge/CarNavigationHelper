package com.smsoft.carnavigationhelper.nav

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * Diagnostic dump of an accepted route (10z2): the whole polyline and every maneuver with its point, distance from the start and lanes, so a mock GPS can be
 * moved to a maneuver with lanes. Pure; the engine writes the text to files/diag/route-dump.json. No behaviour change.
 */
object RouteDump {
    fun lanesJson(lanes: List<Lane>): JsonArray = buildJsonArray {
        for (l in lanes) add(buildJsonObject {
            put("directions", l.directions.fold(0) { a, d -> a or d.bit })
            put("names", buildJsonArray { l.directions.forEach { add(JsonPrimitive(it.name)) } })
            if (l.recommended) put("active", l.useDirection?.bit ?: 0)
            if (l.allowed) put("valid", l.useDirection?.bit ?: 0)
        })
    }

    fun json(route: Route, requestHadTurnLanes: Boolean, retried: Boolean): String = buildJsonObject {
        put("turn_lanes_sent", requestHadTurnLanes)
        put("retried_with_known_good_options", retried)
        put("points", route.shape.size)
        put("distance_m", route.distanceMeters)
        put("polyline", buildJsonArray {
            for (p in route.shape) add(buildJsonArray { add(JsonPrimitive(p.lat)); add(JsonPrimitive(p.lon)) })
        })
        var from = 0.0
        put("maneuvers", buildJsonArray {
            route.maneuvers.forEachIndexed { i, m ->
                val pt = route.shape.getOrNull(m.beginShapeIndex)
                add(buildJsonObject {
                    put("index", i)
                    put("type", m.type)
                    put("street", m.streetNames.firstOrNull { it.isNotBlank() }.orEmpty())
                    put("begin_shape_index", m.beginShapeIndex)
                    if (pt != null) { put("lat", pt.lat); put("lon", pt.lon) } else { put("lat", JsonNull); put("lon", JsonNull) }
                    put("distance_from_start_m", from)
                    put("lanes", if (m.lanes.isEmpty()) JsonNull else lanesJson(m.lanes))
                    put("lane_card_shown", LaneGuidance.hint(m) != null)
                })
                from += m.lengthMeters
            }
        })
    }.toString()

    fun summary(route: Route, requestHadTurnLanes: Boolean): String =
        "route dump: ${route.shape.size} points, ${route.maneuvers.size} maneuvers, ${route.maneuvers.count { it.lanes.isNotEmpty() }} with lanes, " +
            "turn_lanes=${if (requestHadTurnLanes) "sent" else "dropped"}"
}
