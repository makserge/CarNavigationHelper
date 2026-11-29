package com.smsoft.carnavigationhelper.nav.events

import com.smsoft.carnavigationhelper.nav.Route
import com.smsoft.carnavigationhelper.nav.RoutePoint
import kotlin.math.cos

/** What a source can deliver. Only events for now (speed limits stay on the OSM routing tiles). */
enum class SourceCapability { EVENTS }

/** The area of the route: points along it every [SAMPLE_METERS] at most, widened by [bufferMeters] when tested against a coverage. */
class Corridor(val route: Route, val samples: List<RoutePoint>, val bufferMeters: Double = DEFAULT_BUFFER_METERS) {
    companion object {
        const val DEFAULT_BUFFER_METERS = 1_000.0
        const val SAMPLE_METERS = 400.0
        private const val METERS_PER_DEGREE = 111_195.0

        fun of(route: Route, bufferMeters: Double = DEFAULT_BUFFER_METERS): Corridor {
            val out = ArrayList<RoutePoint>()
            val shape = route.shape
            if (shape.isNotEmpty()) out += shape[0]
            for (i in 1 until shape.size) {
                val a = shape[i - 1]
                val b = shape[i]
                val steps = (a.distanceTo(b) / SAMPLE_METERS).toInt()
                for (k in 1..steps) {
                    val f = k.toDouble() / (steps + 1)
                    out += RoutePoint(a.lat + (b.lat - a.lat) * f, a.lon + (b.lon - a.lon) * f)
                }
                out += b
            }
            return Corridor(route, out, bufferMeters)
        }

        internal fun degreesLat(meters: Double) = meters / METERS_PER_DEGREE
        internal fun degreesLon(meters: Double, lat: Double) = meters / (METERS_PER_DEGREE * cos(Math.toRadians(lat)).coerceAtLeast(0.05))
    }
}

/** The area in which a source has data. */
sealed interface Coverage {
    /** True when the corridor (route plus buffer) touches the area. */
    fun intersects(corridor: Corridor): Boolean

    data class BBox(val minLat: Double, val minLon: Double, val maxLat: Double, val maxLon: Double) : Coverage {
        override fun intersects(corridor: Corridor): Boolean {
            val dLat = Corridor.degreesLat(corridor.bufferMeters)
            return corridor.samples.any { p ->
                val dLon = Corridor.degreesLon(corridor.bufferMeters, p.lat)
                p.lat in (minLat - dLat)..(maxLat + dLat) && p.lon in (minLon - dLon)..(maxLon + dLon)
            }
        }
    }

    /** A polygon of (lat, lon) vertices; the corridor buffer is not applied. */
    data class Polygon(val points: List<RoutePoint>) : Coverage {
        override fun intersects(corridor: Corridor): Boolean = corridor.samples.any { contains(it) }

        fun contains(p: RoutePoint): Boolean {
            var inside = false
            var j = points.size - 1
            for (i in points.indices) {
                val a = points[i]
                val b = points[j]
                if ((a.lat > p.lat) != (b.lat > p.lat) &&
                    p.lon < (b.lon - a.lon) * (p.lat - a.lat) / (b.lat - a.lat) + a.lon
                ) inside = !inside
                j = i
            }
            return inside
        }
    }

    data class Union(val parts: List<Coverage>) : Coverage {
        override fun intersects(corridor: Corridor): Boolean = parts.any { it.intersects(corridor) }
    }
}

/**
 * The answer of one fetch. [ok] false means the source could not be asked (the hub keeps the old events and retries soon);
 * "no data for this area" is ok with an empty list. [staleIds] are events that were NOT confirmed by this fetch (kept from
 * an earlier one because part of the request failed): their data age is not renewed.
 */
class FetchResult(val events: List<RoadEvent>, val ok: Boolean, val staleIds: Set<String> = emptySet())

/**
 * A provider of road events for some region. Register it in [RoadSources]; [SourceSelector] picks the ones whose
 * [coverage] meets the route corridor. A source never throws except for cancellation (the tracker also guards against it).
 */
interface RoadDataSource {
    /** Stable id, also the key of the per-source setting and the [RoadEvent.sourceId]. */
    val id: String
    val name: String

    /** The attribution / licence text to show where the licence requires it. */
    val attribution: String
    val capabilities: Set<SourceCapability> get() = setOf(SourceCapability.EVENTS)
    val coverage: Coverage

    /** Time between two refreshes while navigating, and the wait after a failed one. */
    val pollIntervalMs: Long
    val retryMs: Long get() = 30_000L

    /** Cached events older than this (since the last successful fetch they were part of) are no longer shown. */
    val maxAgeMs: Long

    /** Ask again before an event of this source is announced when its data is older than a minute. */
    val earlyRefresh: Boolean get() = false

    /** The source takes part for this corridor: coverage touched (a source may add conditions, such as roads named on the route). */
    fun applies(corridor: Corridor): Boolean = coverage.intersects(corridor)

    /** What the source asks for on this corridor (roads, cities). When it changes after a reroute the cache of the source is dropped and refreshed at once. */
    fun requestKey(corridor: Corridor): String = ""

    suspend fun fetch(corridor: Corridor, nowMs: Long): FetchResult

    /** A navigation ended: drop internal state. */
    fun reset() {}
}

/** Chooses the sources of a route. */
object SourceSelector {
    /** The sources (registry order = priority) whose coverage meets the corridor of the route. Nothing is requested from the others. */
    fun select(sources: List<RoadDataSource>, corridor: Corridor): List<RoadDataSource> =
        sources.filter { source ->
            try {
                SourceCapability.EVENTS in source.capabilities && source.applies(corridor)
            } catch (e: Exception) {
                false
            }
        }
}
