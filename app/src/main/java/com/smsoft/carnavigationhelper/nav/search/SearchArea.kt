package com.smsoft.carnavigationhelper.nav.search

import com.smsoft.carnavigationhelper.nav.RoutePoint
import kotlin.math.cos

/** The surroundings of the car searched first, and merging of the rows found there with those of the whole region. */
object SearchArea {
    /** Half height of the box in degrees of latitude (about 55 km). */
    const val HALF_LAT = 0.5

    data class Box(val minLat: Double, val maxLat: Double, val minLon: Double, val maxLon: Double)

    fun around(near: RoutePoint, half: Double = HALF_LAT): Box {
        // A degree of longitude is shorter away from the equator; the box keeps about the same size in km
        val halfLon = half / cos(Math.toRadians(near.lat.coerceIn(-80.0, 80.0)))
        return Box(near.lat - half, near.lat + half, near.lon - halfLon, near.lon + halfLon)
    }
}

object ResultMerge {
    /** [first] followed by the rows of [second] that are not in [first] (same id, position). */
    fun rows(first: List<PlaceRow>, second: List<PlaceRow>): List<PlaceRow> {
        val seen = HashSet<Triple<Long, Double, Double>>()
        first.forEach { seen += Triple(it.id, it.lat, it.lon) }
        return first + second.filter { seen.add(Triple(it.id, it.lat, it.lon)) }
    }

    /** About 11 m: the same place from two sources. */
    private fun key(r: PlaceResult) =
        Triple(QueryBuilder.normalize(r.title), Math.round(r.point.lat * 10_000), Math.round(r.point.lon * 10_000))

    /** [first] followed by the results of [second] that are the same place (name, position) as none of [first]. */
    fun results(first: List<PlaceResult>, second: List<PlaceResult>): List<PlaceResult> {
        val seen = first.map { key(it) }.toHashSet()
        return first + second.filter { seen.add(key(it)) }
    }
}
