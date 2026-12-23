package com.smsoft.carnavigationhelper.nav

import com.smsoft.carnavigationhelper.nav.events.Avoid
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.jsonObject
import kotlin.math.ceil

/**
 * "Prefer numbered roads": the engine (Valhalla `auto`) has no option for the road number, so the answer is checked
 * after it came. A stretch of the route on roads WITHOUT a road number (field roads, farm tracks, small connecting
 * roads) in the middle of the route is excluded and the route is asked for again; the new route is taken only when it
 * has clearly less of such roads and costs little more time and distance. The first and the last part of a route are
 * never touched, so a start or a destination on a small road works as before. Pure logic, no Android.
 */
object RoadRefs {
    // "A 93", "B85", "St 2165", "Rs 4", "SAD 12", "E 50", "D1", "SP 12", "A-7": capital letters, at most one small letter, digits
    private val lettered = Regex("^[A-ZÄÖÜ]{1,4}[a-z]?[ -]?\\d{1,5}[a-zA-Z]?$")
    // "38", "301", "7a": a number alone
    private val plain = Regex("^\\d{1,5}[a-zA-Z]?$")
    // Short words in front of a number that are street names, not road numbers ("Am 3")
    private val words = setOf("Am", "Im", "An", "Zu", "Nr", "No")

    /** True when [name] is (or contains, split at "/", ";" and ",") a road number. */
    fun isRef(name: String): Boolean = name.split('/', ';', ',').any { part ->
        val p = part.trim()
        plain.matches(p) || (lettered.matches(p) && p.takeWhile { it.isLetter() } !in words)
    }

    /** True when one of the street names of [m] is a road number. */
    fun isNumbered(m: Maneuver): Boolean = m.streetNames.any { isRef(it) }
}

/** A part of a route on roads without a road number, as distances along the route in meters. */
data class MinorStretch(val fromMeters: Double, val toMeters: Double) {
    val lengthMeters: Double get() = toMeters - fromMeters
}

/** The stretches of a route on roads without a number, outside its first and last part. */
data class MinorProfile(val stretches: List<MinorStretch>) {
    val minorMeters: Double get() = stretches.sumOf { it.lengthMeters }
}

object MinorRoads {
    /** The first and the last part of a route are never counted: at most this long, and at most [END_ZONE_SHARE] of the route each. */
    const val END_ZONE_METERS = 1_500.0
    const val END_ZONE_SHARE = 0.2

    /** A shorter piece without a number (a link between two numbered roads, a crossing) is not counted. */
    const val MIN_STRETCH_METERS = 400.0

    // Valhalla types that say nothing about the road: ramps and exits (17-21), the roundabout itself (26), the ferry (28)
    private val neutralTypes = setOf(17, 18, 19, 20, 21, 26, 28)

    fun endZone(totalMeters: Double): Double = minOf(END_ZONE_METERS, totalMeters * END_ZONE_SHARE)

    /**
     * Maneuvers in a row without a road number are one stretch; it is cut at the end zones and dropped when short.
     * [builtUp] (meters along the route) are parts that are never minor (city streets, tertiary and larger roads): they
     * are cut out of the stretches and what is left shorter than [MIN_STRETCH_METERS] is dropped.
     */
    fun analyze(route: Route, builtUp: List<MinorStretch> = emptyList()): MinorProfile {
        val total = route.maneuvers.sumOf { it.lengthMeters }
        val zone = endZone(total)
        val lo = zone
        val hi = total - zone
        val out = ArrayList<MinorStretch>()
        var runFrom = -1.0
        var at = 0.0
        fun close(end: Double) {
            if (runFrom >= 0.0) {
                val from = maxOf(runFrom, lo)
                val to = minOf(end, hi)
                if (to - from >= MIN_STRETCH_METERS) out += MinorStretch(from, to)
            }
            runFrom = -1.0
        }
        for (m in route.maneuvers) {
            val minor = m.type !in neutralTypes && m.lengthMeters > 0.0 && !RoadRefs.isNumbered(m)
            if (minor) {
                if (runFrom < 0.0) runFrom = at
            } else {
                close(at)
            }
            at += m.lengthMeters
        }
        close(at)
        if (builtUp.isEmpty()) return MinorProfile(out)
        return MinorProfile(out.flatMap { subtract(it, builtUp) })
    }

    /** [stretch] without the [cut] intervals; pieces shorter than [MIN_STRETCH_METERS] are dropped. */
    internal fun subtract(stretch: MinorStretch, cut: List<MinorStretch>): List<MinorStretch> {
        val out = ArrayList<MinorStretch>()
        var from = stretch.fromMeters
        for (c in cut.sortedBy { it.fromMeters }) {
            if (c.toMeters <= from) continue
            if (c.fromMeters >= stretch.toMeters) break
            if (c.fromMeters - from >= MIN_STRETCH_METERS) out += MinorStretch(from, c.fromMeters)
            from = maxOf(from, c.toMeters)
        }
        if (stretch.toMeters - from >= MIN_STRETCH_METERS) out += MinorStretch(from, stretch.toMeters)
        return out
    }
}

/**
 * Which parts of a route are never "field roads", from a trace_attributes answer (edge.road_class, edge.density,
 * edge.length). Only unclassified, residential and service_other edges in rural density can be minor; tertiary and
 * larger roads, and anything in built-up density, are city or main roads however they are signed.
 */
object BuiltUpRoads {
    /** Valhalla edge.density from which an edge counts as built-up (same value as the speed limit fallback). */
    const val BUILT_UP_DENSITY = SpeedLimits.BUILT_UP_DENSITY

    private val minorClasses = setOf("unclassified", "residential", "service_other")
    private const val METERS_PER_MILE = 1609.344

    fun isBuiltUp(roadClass: String?, density: Int?): Boolean {
        if (roadClass == null) return false
        if (roadClass !in minorClasses) return true
        return density != null && density >= BUILT_UP_DENSITY
    }

    /** The built-up parts in meters along the route (edge lengths scaled to [totalMeters]); empty for an unreadable answer. */
    fun parse(json: String, totalMeters: Double): List<MinorStretch> {
        val root = try { Json.parseToJsonElement(json).jsonObject } catch (e: Exception) { return emptyList() }
        val edges = root["edges"] as? JsonArray ?: return emptyList()
        val unit = if ((root["units"] as? JsonPrimitive)?.contentOrNull == "miles") METERS_PER_MILE else 1000.0
        val raw = ArrayList<MinorStretch>()
        var at = 0.0
        for (e in edges) {
            val edge = e as? JsonObject ?: continue
            val length = (edge["length"] as? JsonPrimitive)?.doubleOrNull ?: continue
            if (length <= 0.0) continue
            val end = at + length * unit
            val cls = (edge["road_class"] as? JsonPrimitive)?.contentOrNull
            val dens = (edge["density"] as? JsonPrimitive)?.doubleOrNull?.toInt()
            if (isBuiltUp(cls, dens)) {
                val last = raw.lastOrNull()
                if (last != null && last.toMeters == at) raw[raw.size - 1] = MinorStretch(last.fromMeters, end) else raw += MinorStretch(at, end)
            }
            at = end
        }
        if (at <= 0.0 || totalMeters <= 0.0) return emptyList()
        val k = totalMeters / at
        return raw.map { MinorStretch(it.fromMeters * k, it.toMeters * k) }
    }
}

object NumberedRoadRefiner {
    /** At most this many more route requests for one route. */
    const val MAX_EXTRA_REQUESTS = 2

    /** A re-route (the car is off the route, every second counts) asks at most this many more. */
    const val MAX_REROUTE_EXTRA_REQUESTS = 1

    /** A re-route is refined only when its first answer came within this time; a slower engine keeps the first route. */
    const val REROUTE_REFINE_BUDGET_MS = 1_500L

    /** A second of driving on a road without a number counts this much more: 0.15 s/m, 1 km is worth a detour of 2.5 minutes. */
    const val PENALTY_SECONDS_PER_METER = 0.15

    /** The new route must have at least this much less road without a number. */
    const val MIN_GAIN_METERS = 300.0

    /** More time than the first route: at most 15 %, but 3 minutes are always allowed and never more than 15 minutes. */
    const val EXTRA_TIME_SHARE = 0.15
    const val EXTRA_TIME_MIN_SECONDS = 180.0
    const val EXTRA_TIME_MAX_SECONDS = 900.0

    /** More distance than the first route: at most 20 %, but 3 km are always allowed and never more than 20 km. */
    const val EXTRA_DISTANCE_SHARE = 0.20
    const val EXTRA_DISTANCE_MIN_METERS = 3_000.0
    const val EXTRA_DISTANCE_MAX_METERS = 20_000.0

    /** Excluded points: about one per [POINT_SPACING_METERS] of a stretch, at most [MAX_POINTS_PER_STRETCH]; Valhalla allows 50 in all. */
    const val POINT_SPACING_METERS = 500.0
    const val MAX_POINTS_PER_STRETCH = 4
    const val MAX_POINTS = 20
    const val ENGINE_MAX_EXCLUDE_LOCATIONS = 50

    /** What [refine] did, for the log. */
    data class Outcome(
        val route: Route,
        val extraRequests: Int,
        val firstMinorMeters: Double,
        val minorMeters: Double,
        /** Stretches without a number in the first route. */
        val stretches: Int = 0,
        /** Points excluded in all requests. */
        val excludedPoints: Int = 0,
        /** Why the last candidate was not taken: gain, score, time, distance, no_route, or "" (taken / nothing asked). */
        val rejectReason: String = "",
    ) {
        val changed: Boolean get() = extraRequests > 0 && minorMeters < firstMinorMeters
    }

    /** The time of [route] with the roads without a number counted more. */
    fun score(route: Route, profile: MinorProfile = MinorRoads.analyze(route)): Double =
        route.durationSeconds + PENALTY_SECONDS_PER_METER * profile.minorMeters

    /** True when [candidate] may replace [best]: clearly less road without a number, a better score, within the limits of [first]. */
    fun accepts(first: Route, best: Route, candidate: Route): Boolean = rejectReason(first, best, candidate) == null

    /** Why [candidate] is not taken (gain, score, time, distance), null when it is. */
    fun rejectReason(first: Route, best: Route, candidate: Route, profileOf: (Route) -> MinorProfile = { MinorRoads.analyze(it) }): String? {
        val bestProfile = profileOf(best)
        val candProfile = profileOf(candidate)
        if (candProfile.minorMeters > bestProfile.minorMeters - MIN_GAIN_METERS) return "gain"
        if (score(candidate, candProfile) >= score(best, bestProfile)) return "score"
        val extraTime = (first.durationSeconds * EXTRA_TIME_SHARE).coerceIn(EXTRA_TIME_MIN_SECONDS, EXTRA_TIME_MAX_SECONDS)
        if (candidate.durationSeconds - first.durationSeconds > extraTime) return "time"
        val extraDistance = (first.distanceMeters * EXTRA_DISTANCE_SHARE).coerceIn(EXTRA_DISTANCE_MIN_METERS, EXTRA_DISTANCE_MAX_METERS)
        return if (candidate.distanceMeters - first.distanceMeters <= extraDistance) null else "distance"
    }

    /** The points to exclude for [stretches] of [route] (longest stretch first), at most [limit]. */
    fun excludePoints(route: Route, stretches: List<MinorStretch>, limit: Int = MAX_POINTS): List<RoutePoint> {
        val out = ArrayList<RoutePoint>()
        for (s in stretches.sortedByDescending { it.lengthMeters }) {
            val n = ceil(s.lengthMeters / POINT_SPACING_METERS).toInt().coerceIn(1, MAX_POINTS_PER_STRETCH)
            for (i in 0 until n) {
                if (out.size >= limit) return out
                // inside the stretch, never at its ends (a crossing with a numbered road)
                pointAt(route.shape, s.fromMeters + s.lengthMeters * (i + 0.5) / n)?.let { out += it }
            }
        }
        return out
    }

    /**
     * The route to drive for the engine's answer [first]: [first] itself, or a route asked for again by [request] with
     * the stretches without a number excluded. [base] is what the caller excludes anyway (a closure) and is always kept.
     * A request that fails or gives no better route ends the search; [first] is never lost.
     */
    fun refine(
        first: Route,
        base: Avoid?,
        /** The built-up parts of a route (city streets, tertiary and larger roads), never counted as minor; empty when unknown. */
        builtUp: (Route) -> List<MinorStretch> = { emptyList() },
        /** At most this many requests (a re-route asks at most [MAX_REROUTE_EXTRA_REQUESTS]). */
        maxExtraRequests: Int = MAX_EXTRA_REQUESTS,
        request: (Avoid) -> RouteResult,
    ): Outcome {
        val profiles = java.util.IdentityHashMap<Route, MinorProfile>()
        fun profileOf(r: Route): MinorProfile = profiles.getOrPut(r) {
            val plain = MinorRoads.analyze(r)
            // the extra call only when there is a stretch to judge; a failed call gives today's result
            if (plain.stretches.isEmpty()) plain
            else MinorRoads.analyze(r, try { builtUp(r) } catch (e: Exception) { emptyList() })
        }
        val firstProfile = profileOf(first)
        val firstMinor = firstProfile.minorMeters
        var reject = ""
        val baseLocations = base?.locations.orEmpty()
        val limit = minOf(MAX_POINTS, ENGINE_MAX_EXCLUDE_LOCATIONS - baseLocations.size)
        var best = first
        val excluded = ArrayList<RoutePoint>()
        var asked = 0
        while (asked < minOf(maxExtraRequests, MAX_EXTRA_REQUESTS)) {
            val profile = profileOf(best)
            if (profile.stretches.isEmpty()) break
            val more = excludePoints(best, profile.stretches, limit - excluded.size)
            if (more.isEmpty()) break
            excluded += more
            asked++
            val answer = request(Avoid(base?.polygons.orEmpty(), baseLocations + excluded))
            val candidate = (answer as? RouteResult.Ok)?.route
            if (candidate == null) { reject = "no_route"; break }
            val why = rejectReason(first, best, candidate, ::profileOf)
            if (why != null) { reject = why; break }
            reject = ""
            best = candidate
        }
        return Outcome(best, asked, firstMinor, profileOf(best).minorMeters, firstProfile.stretches.size, excluded.size, reject)
    }

    /** The point [meters] along [shape], null for an empty shape. */
    internal fun pointAt(shape: List<RoutePoint>, meters: Double): RoutePoint? {
        if (shape.isEmpty()) return null
        var cum = 0.0
        for (i in 1 until shape.size) {
            val a = shape[i - 1]
            val b = shape[i]
            val len = a.distanceTo(b)
            if (len > 0.0 && cum + len >= meters) {
                val f = ((meters - cum) / len).coerceIn(0.0, 1.0)
                return RoutePoint(a.lat + (b.lat - a.lat) * f, a.lon + (b.lon - a.lon) * f)
            }
            cum += len
        }
        return shape.last()
    }
}
