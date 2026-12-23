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
data class SpeedLimitSegment(
    val startMeters: Double,
    val endMeters: Double,
    val limitKmh: Int?,
    /** The speed the routing engine drives on this stretch without traffic (Valhalla `edge.speed`), null when unknown. */
    val freeFlowKmh: Int? = null,
    /** The map says "unlimited" here (motorway without a limit): a null [limitKmh] that is meant, not a gap. */
    val unlimited: Boolean = false,
    /** The limit is not tagged in the map: it is the usual limit inside a built-up area (see [SpeedLimits.builtUpDefault]). */
    val inferred: Boolean = false,
)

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
                        "edge.speed_limit", "edge.speed", "edge.begin_shape_index", "edge.end_shape_index",
                        "edge.length", "edge.names", "edge.road_class", "edge.density", "edge.use",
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
            var limit = limitOf(edge["speed_limit"], miles)
            val freeFlow = limitOf(edge["speed"], miles)
            val unlimited = limit == null && (edge["speed_limit"] as? JsonPrimitive)?.let { it.isString && it.content.equals("unlimited", true) } == true
            var inferred = false
            if (limit == null && !unlimited) {
                val d = builtUpDefault((edge["road_class"] as? JsonPrimitive)?.contentOrNull, (edge["density"] as? JsonPrimitive)?.doubleOrNull?.toInt(), (edge["use"] as? JsonPrimitive)?.contentOrNull)
                if (d != null) { limit = d; inferred = true }
            }
            val end = at + length * lengthUnit
            val last = out.lastOrNull()
            if (last != null && last.limitKmh == limit && last.freeFlowKmh == freeFlow && last.unlimited == unlimited && last.inferred == inferred) out[out.size - 1] = last.copy(endMeters = end)
            else out += SpeedLimitSegment(at, end, limit, freeFlow, unlimited, inferred)
            at = end
        }
        return out
    }

    /** Built-up density (Valhalla edge.density, 0..15) from which a through road counts as inside a town. */
    const val BUILT_UP_DENSITY = 8

    /** Limit inside a built-up area in all ten countries of the maps (DE, AT, PL, IT, HR, SI, HU, RS, BA, ME). */
    const val BUILT_UP_KMH = 50

    /**
     * The usual 50 km/h for an edge without a tagged limit that lies in a built-up area: a through road ([roadClass]
     * primary, secondary, tertiary, unclassified) in dense built-up ([density] >= [BUILT_UP_DENSITY]) that is a plain
     * road ([use] null or "road"). Residential streets stay unknown: they are often 30/20 zones or living streets (5..10)
     * that are not tagged, and a too high limit is worse than none. Motorways, trunks, service roads, living streets
     * and open-country roads: null. Tagged limits (30, 20, 10 zones included) always win, this is only for gaps.
     */
    fun builtUpDefault(roadClass: String?, density: Int?, use: String? = null): Int? {
        if (use != null && use != "road") return null
        return when (roadClass) {
            "primary", "secondary", "tertiary", "unclassified" -> if (density != null && density >= BUILT_UP_DENSITY) BUILT_UP_KMH else null
            else -> null
        }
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
        return segments.map { it.copy(startMeters = it.startMeters * k, endMeters = it.endMeters * k) }
    }

    /** The limit in km/h at [progressMeters] along the route, null when unknown there. */
    fun limitAt(segments: List<SpeedLimitSegment>, progressMeters: Double, tailMeters: Double = 0.0): Int? {
        if (segments.isEmpty() || progressMeters < 0.0) return null
        // The matched path can end a little before the route line does: the last limit holds for [tailMeters] more
        val last = segments.last()
        if (progressMeters > last.endMeters && progressMeters <= last.endMeters + tailMeters) return last.limitKmh
        var lo = 0
        var hi = segments.size - 1
        while (lo < hi) {
            val mid = (lo + hi + 1) ushr 1
            if (segments[mid].startMeters <= progressMeters) lo = mid else hi = mid - 1
        }
        val s = segments[lo]
        return if (progressMeters >= s.startMeters && progressMeters <= s.endMeters) s.limitKmh else null
    }

    /** True where the map says "unlimited" at [progressMeters]: a meant "no limit", which a held limit must not cover. */
    fun unlimitedAt(segments: List<SpeedLimitSegment>, progressMeters: Double): Boolean =
        segments.any { it.unlimited && progressMeters >= it.startMeters && progressMeters <= it.endMeters }

    /**
     * [segments] with the limit of active roadworks laid over their stretch ("Max. 80 km/h" of the description, which
     * no map has): inside the stretch the lower of the map limit and the roadworks limit counts, the free-flow speed is
     * capped by it too. Roadworks of ramps and events without a stated limit are ignored.
     */
    fun overlay(segments: List<SpeedLimitSegment>, events: List<com.smsoft.carnavigationhelper.nav.events.RouteEvent>, nowMs: Long): List<SpeedLimitSegment> {
        val works = events.filter {
            val e = it.event
            e.kind == com.smsoft.carnavigationhelper.nav.events.EventKind.MAINLINE && e.maxSpeedKmh != null &&
                e.type == com.smsoft.carnavigationhelper.nav.events.RoadEventType.ROADWORKS &&
                com.smsoft.carnavigationhelper.nav.events.EventSchedule.activeAt(e, nowMs) && it.endAlongMeters > it.distanceAlongMeters
        }
        if (works.isEmpty() || segments.isEmpty()) return segments
        val cuts = java.util.TreeSet<Double>()
        for (w in works) { cuts += w.distanceAlongMeters; cuts += w.endAlongMeters }
        val out = ArrayList<SpeedLimitSegment>()
        for (s in segments) {
            var from = s.startMeters
            for (c in cuts.subSet(s.startMeters, false, s.endMeters, false)) {
                out += capped(s, from, c, works)
                from = c
            }
            out += capped(s, from, s.endMeters, works)
        }
        return out
    }

    private fun capped(s: SpeedLimitSegment, from: Double, to: Double, works: List<com.smsoft.carnavigationhelper.nav.events.RouteEvent>): SpeedLimitSegment {
        val mid = (from + to) / 2
        var n: Int? = null
        for (w in works) if (mid >= w.distanceAlongMeters && mid <= w.endAlongMeters) {
            val v = w.event.maxSpeedKmh!!
            n = if (n == null) v else minOf(n, v)
        }
        if (n == null) return s.copy(startMeters = from, endMeters = to)
        return SpeedLimitSegment(from, to, s.limitKmh?.let { minOf(it, n) } ?: n, s.freeFlowKmh?.let { minOf(it, n) } ?: n)
    }
}

/**
 * Keeps the limit sign steady: a posted limit stays for [holdMeters] or [holdMs] (whichever ends first) after the
 * data has none (short untagged edge, junction, a gap while the limits of a new route load), and an off-route flag
 * blanks the sign only after [offRouteMs]. Never invents a limit. Not thread safe, one instance per navigation.
 */
class SpeedLimitHold(
    private val holdMeters: Double = HOLD_METERS,
    private val holdMs: Long = HOLD_MS,
    private val offRouteMs: Long = OFF_ROUTE_MS,
) {
    private var last: Int? = null
    private var lastProgress = 0.0
    private var lastMs = 0L
    private var anchorPending = false

    /** [limit] is what the data says at [progressMeters] (null: nothing). Returns what the sign shows. */
    fun update(limit: Int?, progressMeters: Double, nowMs: Long, offRoute: Boolean = false, noLimitMeant: Boolean = false): Int? {
        val held = last
        if (offRoute) return if (held != null && nowMs - lastMs <= offRouteMs) held else null.also { last = null }
        if (limit != null) {
            last = limit
            lastProgress = progressMeters
            lastMs = nowMs
            anchorPending = false
            return limit
        }
        if (noLimitMeant) { last = null; return null }
        if (held == null) return null
        if (anchorPending) {
            lastProgress = progressMeters
            anchorPending = false
        }
        val gone = progressMeters - lastProgress
        if (gone in 0.0..holdMeters && nowMs - lastMs <= holdMs) return held
        last = null
        return null
    }

    /** The route was replaced (progress starts again on the new line): the hold starts from the next position. */
    fun routeChanged() {
        anchorPending = true
    }

    fun reset() {
        last = null
        anchorPending = false
    }

    companion object {
        const val HOLD_METERS = 300.0
        const val HOLD_MS = 20_000L
        const val OFF_ROUTE_MS = 5_000L

        /** The last limit also holds this far past the end of the matched path. */
        const val TAIL_METERS = 300.0
    }
}
