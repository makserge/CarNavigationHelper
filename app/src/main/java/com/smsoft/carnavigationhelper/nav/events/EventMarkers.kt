package com.smsoft.carnavigationhelper.nav.events

import com.smsoft.carnavigationhelper.nav.RouteProgressShape
import com.smsoft.carnavigationhelper.nav.RoutePoint

/** The icon of a road event marker on the map. */
enum class EventMarkerIcon(val key: String) {
    ROADWORKS("roadworks"),
    CLOSURE("closure"),
    /** Warnings and everything else (accident, jam, object on the road). */
    HAZARD("hazard");

    /** More severe icons win when events are merged into one marker. */
    val severity: Int get() = when (this) {
        CLOSURE -> 3
        ROADWORKS -> 2
        HAZARD -> 1
    }
}

/**
 * One marker on the map: [lat]/[lon] is the point on the route line where the event starts. [id] is the identifier of
 * the event shown in the card (the nearest of a merged group), [count] how many events it stands for.
 */
data class EventMarker(
    val id: String,
    val lat: Double,
    val lon: Double,
    val icon: EventMarkerIcon,
    val alongMeters: Double,
    val aheadMeters: Double,
    val count: Int,
    /** Drawing order: 0 for the nearest; nearer markers are drawn on top. */
    val rank: Int,
)

/** The part of the route an event with a length covers (ahead of the car), for tinting the route line. */
data class EventStretch(val id: String, val icon: EventMarkerIcon, val points: List<RoutePoint>)

/**
 * Which road events get a marker on the map and where (pure, unit-tested).
 *
 * Only events that start ahead of the car get a marker (a stretch the car is already inside is shown by the notice
 * pill and the tinted line). The marker sits on the route line at the event's start, not at the published point,
 * which may lie on the other carriageway. Events that start within [MERGE_METERS] of each other become one marker with
 * the most severe icon (the same roadworks are often published twice, as roadworks and as a warning). At most
 * [MAX_MARKERS], nearest first.
 */
object EventMarkers {
    const val MAX_MARKERS = 12
    const val MERGE_METERS = 150.0

    /** A start this close behind the car still counts as ahead (GPS jitter at the very start of a stretch). */
    const val BEHIND_TOLERANCE_METERS = 30.0

    /** Only stretches at least this long are tinted. */
    const val MIN_STRETCH_METERS = 100.0

    fun iconFor(event: RoadEvent): EventMarkerIcon = when {
        event.type == RoadEventType.CLOSURE || event.blocked -> EventMarkerIcon.CLOSURE
        event.type == RoadEventType.ROADWORKS -> EventMarkerIcon.ROADWORKS
        else -> EventMarkerIcon.HAZARD
    }

    /**
     * The markers for [events] (as published by the tracker, nearest first) with the car at [progressMeters] on
     * [shape]. Without a shape the published point of the event is used.
     */
    fun select(
        events: List<RouteEvent>,
        progressMeters: Double,
        shape: RouteProgressShape?,
        maxMarkers: Int = MAX_MARKERS,
        mergeMeters: Double = MERGE_METERS,
    ): List<EventMarker> {
        val ahead = events
            .distinctBy { it.event.identifier }
            .filter { it.distanceAlongMeters >= progressMeters - BEHIND_TOLERANCE_METERS }
            .sortedBy { it.distanceAlongMeters }
        val groups = ArrayList<MutableList<RouteEvent>>()
        for (e in ahead) {
            val last = groups.lastOrNull()
            if (last != null && e.distanceAlongMeters - last.first().distanceAlongMeters <= mergeMeters) last += e
            else groups += mutableListOf(e)
        }
        return groups.take(maxMarkers.coerceAtLeast(0)).mapIndexed { rank, group ->
            val first = group.first()
            val icon = group.map { iconFor(it.event) }.maxBy { it.severity }
            val point = shape?.takeIf { it.shape.size >= 2 }?.pointAt(first.distanceAlongMeters)
            EventMarker(
                id = first.event.identifier,
                lat = point?.lat ?: first.event.lat,
                lon = point?.lon ?: first.event.lon,
                icon = icon,
                alongMeters = first.distanceAlongMeters,
                aheadMeters = (first.distanceAlongMeters - progressMeters).coerceAtLeast(0.0),
                count = group.size,
                rank = rank,
            )
        }
    }

    /** The stretches of the events with a length, cut to the part ahead of the car, along the route [shape]. */
    fun stretches(events: List<RouteEvent>, progressMeters: Double, shape: RouteProgressShape?): List<EventStretch> {
        if (shape == null || shape.shape.size < 2) return emptyList()
        // A moving crew has a marker but no tinted stretch: it is only in a small part of the published stretch
        return events.distinctBy { it.event.identifier }.filter { !it.event.moving }.mapNotNull { e ->
            val from = maxOf(e.distanceAlongMeters, progressMeters)
            val to = e.endAlongMeters
            if (to - e.distanceAlongMeters < MIN_STRETCH_METERS || to <= from) return@mapNotNull null
            val points = shape.between(from, to)
            if (points.size < 2) null else EventStretch(e.event.identifier, iconFor(e.event), points)
        }
    }

    /** The event a tapped marker [id] stands for, null when it is gone (passed or no longer published). */
    fun find(events: List<RouteEvent>, id: String?): RouteEvent? =
        if (id == null) null else events.firstOrNull { it.event.identifier == id }
}
