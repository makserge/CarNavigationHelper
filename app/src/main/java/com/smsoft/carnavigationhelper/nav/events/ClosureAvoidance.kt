package com.smsoft.carnavigationhelper.nav.events

import com.smsoft.carnavigationhelper.nav.RoutePoint
import kotlin.math.cos

/** The part of the road a re-route must not use: thin polygons around the closed stretch, or points along it for long closures. */
class Avoid(val polygons: List<List<RoutePoint>>, val locations: List<RoutePoint>) {
    val isEmpty: Boolean get() = polygons.isEmpty() && locations.isEmpty()
}

/**
 * Full closure on the route: finds it and builds what the routing engine must avoid (Valhalla `exclude_polygons` /
 * `exclude_locations`). Pure logic, no Android.
 */
object ClosureAvoidance {
    /** A closure that begins closer than this (or already surrounds the car) is only warned about: a re-route cannot start inside the excluded area. */
    const val MIN_AHEAD_METERS = 150.0

    /** The excluded strip lies this much beyond the closure at both ends and this far to each side of the route line. */
    const val MARGIN_METERS = 60.0
    const val HALF_WIDTH_METERS = 25.0

    /** Valhalla limits the perimeter of the excluded polygons (10 km by default): longer closures use points instead. */
    const val MAX_POLYGON_STRETCH_METERS = 4_000.0
    const val LOCATION_SPACING_METERS = 500.0
    const val MAX_LOCATIONS = 40

    /** A point closure of a city source (no geometry) only blocks the route when it lies on the line: a side street 40 m away does not. */
    const val POINT_CLOSURE_MAX_OFFSET_METERS = 15.0

    fun isFull(re: RouteEvent): Boolean {
        val e = re.event
        if (!(e.type == RoadEventType.CLOSURE && e.kind == EventKind.MAINLINE &&
                (e.blocked || e.displayType.equals("CLOSURE", ignoreCase = true)))) return false
        val cityPoint = e.sourceId != AutobahnSource.ID && e.geometry.isEmpty()
        return !cityPoint || re.offsetMeters <= POINT_CLOSURE_MAX_OFFSET_METERS
    }

    /** The nearest full closure on the route that is not behind the car, active now; null when none. */
    fun nextFull(events: List<RouteEvent>, progressMeters: Double, nowMs: Long): RouteEvent? =
        events.filter { re ->
            isFull(re) && re.endAlongMeters >= progressMeters &&
                EventSchedule.activeAt(re.event, nowMs) && !EventSchedule.isStale(re.event, nowMs)
        }.minByOrNull { it.distanceAlongMeters }

    /** A re-route around [closure] can be tried: it starts far enough ahead. */
    fun canAvoid(closure: RouteEvent, progressMeters: Double): Boolean =
        closure.distanceAlongMeters - progressMeters >= MIN_AHEAD_METERS

    /** What to avoid for [closure] on the route line [shape]. */
    fun avoidFor(shape: List<RoutePoint>, closure: RouteEvent): Avoid {
        val from = closure.distanceAlongMeters - MARGIN_METERS
        val to = closure.endAlongMeters + MARGIN_METERS
        val part = between(shape, from, to)
        if (part.size < 2) return Avoid(emptyList(), emptyList())
        return if (to - from <= MAX_POLYGON_STRETCH_METERS) {
            Avoid(listOf(strip(part)), emptyList())
        } else {
            val step = maxOf(LOCATION_SPACING_METERS, (to - from) / MAX_LOCATIONS)
            val points = ArrayList<RoutePoint>()
            var d = from
            while (d <= to) {
                points += between(shape, d, d).firstOrNull() ?: break
                d += step
            }
            Avoid(emptyList(), points)
        }
    }

    /** Only points on the closed stretch itself: for a request that has no room for another polygon. */
    fun pointsFor(shape: List<RoutePoint>, closure: RouteEvent): Avoid {
        val length = (closure.endAlongMeters - closure.distanceAlongMeters).coerceAtLeast(0.0)
        val count = (length / LOCATION_SPACING_METERS).toInt().coerceIn(1, MAX_LOCATIONS - 1)
        return Avoid(emptyList(), (0..count).mapNotNull { i ->
            val d = closure.distanceAlongMeters + length * i / count
            between(shape, d, d).firstOrNull()
        }.distinct())
    }

    /** The line between two distances along [shape] (ends interpolated), vertices thinned to about every 100 m. */
    private fun between(shape: List<RoutePoint>, fromM: Double, toM: Double): List<RoutePoint> {
        if (shape.size < 2) return emptyList()
        val out = ArrayList<RoutePoint>()
        var cum = 0.0
        var lastAdded = Double.NEGATIVE_INFINITY
        val lo = fromM.coerceAtLeast(0.0)
        for (i in 1 until shape.size) {
            val a = shape[i - 1]
            val b = shape[i]
            val len = a.distanceTo(b)
            val segStart = cum
            val segEnd = cum + len
            cum = segEnd
            if (segEnd < lo || len <= 0.0) continue
            if (segStart > toM) break
            if (out.isEmpty()) {
                out += lerp(a, b, ((lo - segStart) / len).coerceIn(0.0, 1.0))
                lastAdded = lo
            }
            if (toM <= segEnd) {
                val end = lerp(a, b, ((toM - segStart) / len).coerceIn(0.0, 1.0))
                if (end != out.last()) out += end
                return out
            }
            if (segEnd - lastAdded >= 100.0) {
                out += b
                lastAdded = segEnd
            }
        }
        if (out.isNotEmpty() && out.last() != shape.last()) out += shape.last()
        return out
    }

    private fun lerp(a: RoutePoint, b: RoutePoint, f: Double) = RoutePoint(a.lat + (b.lat - a.lat) * f, a.lon + (b.lon - a.lon) * f)

    /** A closed ring around the polyline, [HALF_WIDTH_METERS] to each side. */
    private fun strip(line: List<RoutePoint>): List<RoutePoint> {
        val left = ArrayList<RoutePoint>()
        val right = ArrayList<RoutePoint>()
        for (i in line.indices) {
            val p = line[i]
            val a = line[maxOf(0, i - 1)]
            val b = line[minOf(line.size - 1, i + 1)]
            val dx = (b.lon - a.lon) * cos(Math.toRadians(p.lat))
            val dy = b.lat - a.lat
            val n = Math.hypot(dx, dy).takeIf { it > 0.0 } ?: 1.0
            // unit normal in degrees-lat/lon units
            val nx = -dy / n
            val ny = dx / n
            val dLat = HALF_WIDTH_METERS / 111_195.0
            val dLon = dLat / cos(Math.toRadians(p.lat)).coerceAtLeast(0.05)
            left += RoutePoint(p.lat + ny * dLat, p.lon + nx * dLon)
            right += RoutePoint(p.lat - ny * dLat, p.lon - nx * dLon)
        }
        val ring = ArrayList<RoutePoint>(left)
        ring.addAll(right.asReversed())
        ring += ring.first()
        return ring
    }
}
