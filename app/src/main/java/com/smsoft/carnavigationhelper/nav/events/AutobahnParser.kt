package com.smsoft.carnavigationhelper.nav.events

import com.smsoft.carnavigationhelper.nav.RoutePoint
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

/**
 * Pure request building and response parsing of the Autobahn GmbH open API (https://verkehr.autobahn.de/o/autobahn).
 * The schema is taken from the documentation, so every field is read defensively: numbers may be strings, booleans
 * may be "true"/"false" texts, fields may be missing. Items without a usable position are skipped.
 */
object AutobahnParser {
    const val BASE_URL = "https://verkehr.autobahn.de/o/autobahn"
    private val json = Json { ignoreUnknownKeys = true; isLenient = true }

    /** The URL of one service of one road, for example `.../A93/services/roadworks`. [road] is like "A93". */
    fun requestUrl(road: String, type: RoadEventType, baseUrl: String = BASE_URL): String =
        baseUrl.trim().trimEnd('/') + "/" + road + "/services/" + type.path

    /** The events of [body], or null when it is not a JSON object. A missing or odd array gives an empty list. */
    fun parse(body: String, type: RoadEventType): List<RoadEvent>? {
        val root = try {
            json.parseToJsonElement(body)
        } catch (e: Exception) {
            return null
        } as? JsonObject ?: return null
        val items = root[type.path] as? JsonArray ?: return emptyList()
        val result = ArrayList<RoadEvent>()
        for (item in items) {
            val event = try {
                toEvent(item, type)
            } catch (e: Exception) {
                null
            }
            if (event != null) result += event
        }
        return result
    }

    private fun toEvent(item: JsonElement, type: RoadEventType): RoadEvent? {
        val obj = item as? JsonObject ?: return null
        val geometry = geometry(obj["geometry"])
        val coordinate = obj["coordinate"] as? JsonObject
        var lat = coordinate?.let { number(it["lat"] ?: it["latitude"]) }
        var lon = coordinate?.let { number(it["long"] ?: it["lon"] ?: it["lng"] ?: it["longitude"]) }
        if (lat == null || lon == null) {
            // No coordinate: the start of the geometry, or the "point" text "lat,lon"
            val fallback = geometry.firstOrNull()
                ?: text(obj["point"]).split(',').mapNotNull { number(JsonPrimitive(it)) }.takeIf { it.size >= 2 }
                    ?.let { RoutePoint(it[0], it[1]) }
                ?: return null
            lat = fallback.lat
            lon = fallback.lon
        }
        if (lat !in -90.0..90.0 || lon !in -180.0..180.0) return null
        val title = text(obj["title"])
        val subtitle = text(obj["subtitle"])
        val identifier = text(obj["identifier"]).ifEmpty { "${type.path}:$lat,$lon:$title" }
        return RoadEvent(
            identifier = identifier,
            type = type,
            title = title,
            subtitle = subtitle,
            description = lines(obj["description"]),
            lat = lat,
            lon = lon,
            blocked = flag(obj["isBlocked"]),
            future = flag(obj["future"]),
            geometry = geometry,
        )
    }

    /** GeoJSON LineString [[lon, lat], ...] of the stretch; bad points are skipped. */
    private fun geometry(e: JsonElement?): List<RoutePoint> {
        val coords = ((e as? JsonObject)?.get("coordinates") as? JsonArray) ?: return emptyList()
        return coords.mapNotNull { c ->
            val pair = c as? JsonArray ?: return@mapNotNull null
            val lon = number(pair.getOrNull(0)) ?: return@mapNotNull null
            val lat = number(pair.getOrNull(1)) ?: return@mapNotNull null
            if (lat in -90.0..90.0 && lon in -180.0..180.0) RoutePoint(lat, lon) else null
        }
    }

    private fun primitive(e: JsonElement?): JsonPrimitive? = (e as? JsonPrimitive)?.takeIf { it !is JsonNull }

    private fun number(e: JsonElement?): Double? {
        val p = primitive(e) ?: return null
        val d = p.contentOrNull?.trim()?.replace(',', '.')?.toDoubleOrNull() ?: return null
        return d.takeIf { it.isFinite() }
    }

    private fun text(e: JsonElement?): String = primitive(e)?.contentOrNull?.trim().orEmpty()

    private fun flag(e: JsonElement?): Boolean = primitive(e)?.contentOrNull?.trim().equals("true", ignoreCase = true)

    private fun lines(e: JsonElement?): List<String> = when (e) {
        is JsonArray -> e.mapNotNull { text(it).takeIf { s -> s.isNotEmpty() } }
        is JsonPrimitive -> listOfNotNull(text(e).takeIf { it.isNotEmpty() })
        else -> emptyList()
    }
}
