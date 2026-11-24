package com.smsoft.carnavigationhelper.nav

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import kotlin.math.roundToInt

/**
 * The posted speed limit on a stretch of the route: from [startMeters] up to [endMeters] along the route line.
 * [limitKmh] is null where the map data has no limit (or "unlimited").
 */
data class SpeedLimitSegment(val startMeters: Double, val endMeters: Double, val limitKmh: Int?)

/** Where the speed limit profile of a route comes from. */
interface SpeedLimitProvider {
    /** The limit profile along [route] in meters along its shape. Empty when unknown. Does not throw except for cancellation. */
    suspend fun speedLimits(route: Route): List<SpeedLimitSegment>
}

/** No limit data: the speed bubble shows no limit sign. */
object NoSpeedLimits : SpeedLimitProvider {
    override suspend fun speedLimits(route: Route): List<SpeedLimitSegment> = emptyList()
}

/** Pure helpers: the Valhalla trace_attributes request and answer, and the lookup along the route (unit-tested). */
object SpeedLimits {
    private const val KM_PER_MILE = 1.609344
    private const val METERS_PER_MILE = 1609.344

    /** Valhalla accepts at most 16000 shape points for trace_attributes by default; stay below. */
    const val MAX_SHAPE_POINTS = 15_000

    /** Points closer than this to the last kept point are dropped before the request. */
    const val THIN_GAP_METERS = 25.0

    /** The shape for the request: points closer than [gapMeters] to the last kept one are dropped, the ends stay. */
    fun thin(shape: List<RoutePoint>, gapMeters: Double = THIN_GAP_METERS): List<RoutePoint> {
        if (shape.size < 3) return shape
        val out = ArrayList<RoutePoint>()
        out += shape.first()
        for (i in 1 until shape.size - 1) {
            if (out.last().distanceTo(shape[i]) >= gapMeters) out += shape[i]
        }
        out += shape.last()
        return out
    }

    /** trace_attributes request that snaps [shape] to the roads and returns the limit of each edge. Null when the shape is unusable. */
    fun requestJson(shape: List<RoutePoint>): String? {
        val points = if (shape.size > MAX_SHAPE_POINTS) thin(shape) else shape
        if (points.size < 2 || points.size > MAX_SHAPE_POINTS) return null
        return buildJsonObject {
            put("shape", buildJsonArray {
                for (p in points) add(buildJsonObject { put("lat", p.lat); put("lon", p.lon) })
            })
            put("costing", "auto")
            put("shape_match", "map_snap")
            put("filters", buildJsonObject {
                put("attributes", buildJsonArray {
                    for (a in listOf(
                        "edge.speed_limit", "edge.begin_shape_index", "edge.end_shape_index",
                        "edge.length", "edge.names", "edge.road_class",
                    )) add(JsonPrimitive(a))
                })
                put("action", "include")
            })
        }.toString()
    }

    /**
     * The profile from a trace_attributes answer: one segment per edge, in meters from the start of the matched path
     * (edge lengths added up), neighbours with the same limit merged. Empty for an error or an unreadable answer.
     */
    fun parse(json: String): List<SpeedLimitSegment> {
        val root = try {
            Json.parseToJsonElement(json).jsonObject
        } catch (e: Exception) {
            return emptyList()
        }
        val edges = root["edges"] as? JsonArray ?: return emptyList()
        val miles = (root["units"] as? JsonPrimitive)?.contentOrNull == "miles"
        val lengthUnit = if (miles) METERS_PER_MILE else 1000.0
        val out = ArrayList<SpeedLimitSegment>()
        var at = 0.0
        for (e in edges) {
            val edge = e as? JsonObject ?: continue
            val length = (edge["length"] as? JsonPrimitive)?.doubleOrNull ?: continue
            if (length <= 0.0) continue
            val limit = limitOf(edge["speed_limit"], miles)
            val end = at + length * lengthUnit
            val last = out.lastOrNull()
            if (last != null && last.limitKmh == limit) out[out.size - 1] = last.copy(endMeters = end)
            else out += SpeedLimitSegment(at, end, limit)
            at = end
        }
        return out
    }

    // A number is the limit in the answer's units. "unlimited" (a word) and 0 or less: no limit to show
    private fun limitOf(v: JsonElement?, miles: Boolean): Int? {
        val d = (v as? JsonPrimitive)?.takeIf { !it.isString }?.doubleOrNull ?: return null
        if (d <= 0.0) return null
        return (if (miles) d * KM_PER_MILE else d).roundToInt().takeIf { it > 0 }
    }

    /** Stretches [segments] so that they end at [totalMeters] (the matched path is a little longer or shorter than the route line). */
    fun scaleTo(segments: List<SpeedLimitSegment>, totalMeters: Double): List<SpeedLimitSegment> {
        val end = segments.lastOrNull()?.endMeters ?: return segments
        if (end <= 0.0 || totalMeters <= 0.0) return segments
        val k = totalMeters / end
        if (k < 0.8 || k > 1.25) return segments
        return segments.map { SpeedLimitSegment(it.startMeters * k, it.endMeters * k, it.limitKmh) }
    }

    /** The limit in km/h at [progressMeters] along the route, null when unknown there. */
    fun limitAt(segments: List<SpeedLimitSegment>, progressMeters: Double): Int? {
        if (segments.isEmpty() || progressMeters < 0.0) return null
        var lo = 0
        var hi = segments.size - 1
        while (lo < hi) {
            val mid = (lo + hi + 1) ushr 1
            if (segments[mid].startMeters <= progressMeters) lo = mid else hi = mid - 1
        }
        val s = segments[lo]
        return if (progressMeters >= s.startMeters && progressMeters <= s.endMeters) s.limitKmh else null
    }
}
