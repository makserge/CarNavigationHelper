package com.smsoft.carnavigationhelper.nav.events

import com.smsoft.carnavigationhelper.nav.RoutePoint

/**
 * The full closures the current trip was already led around. Every later route request of the trip must avoid them
 * too, otherwise a re-route goes straight back into the closed road. Pure logic, not thread safe.
 */
class DetourMemory {
    private class Entry(val event: RoadEvent, val polygons: Avoid, val points: Avoid)

    private val entries = LinkedHashMap<String, Entry>()

    val ids: Set<String> get() = entries.keys.toSet()
    val isEmpty: Boolean get() = entries.isEmpty()

    /** Remembers [closure], which lies on the route line [shape] (the line BEFORE the detour). */
    fun add(shape: List<RoutePoint>, closure: RouteEvent) {
        val id = closure.event.identifier
        entries.remove(id)
        entries[id] = entry(shape, closure)
    }

    fun clear() = entries.clear()

    /** Forgets closures that are over by now. */
    fun prune(nowMs: Long) {
        entries.values.removeAll { !EventSchedule.activeAt(it.event, nowMs) || EventSchedule.isStale(it.event, nowMs) }
    }

    /** Everything to avoid, null when there is nothing. */
    fun avoid(): Avoid? = union(entries.values.toList())

    /** Like [avoid], together with a closure that is not remembered yet. */
    fun avoidWith(shape: List<RoutePoint>, closure: RouteEvent): Avoid? = union(entries.values + entry(shape, closure))

    /** The remembered closures the line [shape] runs through. */
    fun crossedBy(shape: List<RoutePoint>, nowMs: Long): List<String> =
        EventFilter.project(entries.values.map { it.event }, shape, nowMs = nowMs)
            .filter { ClosureAvoidance.isFull(it) }.map { it.event.identifier }

    private fun entry(shape: List<RoutePoint>, closure: RouteEvent) =
        Entry(closure.event, ClosureAvoidance.avoidFor(shape, closure), ClosureAvoidance.pointsFor(shape, closure))

    // The engine refuses a request over its limits, so the newest closures get polygons while they fit, the others points
    private fun union(list: List<Entry>): Avoid? {
        val polygons = ArrayList<List<RoutePoint>>()
        val locations = ArrayList<RoutePoint>()
        var meters = 0.0
        var vertices = 0
        for (e in list.asReversed()) {
            val length = e.polygons.polygons.sumOf { ring -> ring.zipWithNext { a, b -> a.distanceTo(b) }.sum() }
            val count = e.polygons.polygons.sumOf { it.size }
            if (count > 0 && meters + length <= MAX_POLYGON_METERS && vertices + count <= MAX_POLYGON_VERTICES) {
                polygons += e.polygons.polygons
                meters += length
                vertices += count
            } else {
                locations += e.points.locations
            }
        }
        val picked = if (locations.size <= MAX_LOCATIONS) locations
        else List(MAX_LOCATIONS) { i -> locations[i * (locations.size - 1) / (MAX_LOCATIONS - 1)] }
        return Avoid(polygons, picked).takeUnless { it.isEmpty }
    }

    companion object {
        // Valhalla's service limits are 10 km, 100 vertices and 50 locations for one request
        const val MAX_POLYGON_METERS = 9_500.0
        const val MAX_POLYGON_VERTICES = 95
        const val MAX_LOCATIONS = 45
    }
}
