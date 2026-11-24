package com.smsoft.carnavigationhelper.nav.events

import com.smsoft.carnavigationhelper.nav.RoutePoint

/** The three kinds of road events of the Autobahn API. [path] is the service name in the URL and the key of the array. */
enum class RoadEventType(val path: String) {
    ROADWORKS("roadworks"),
    WARNING("warning"),
    CLOSURE("closure"),
}

/** One road event as published by the Autobahn API. Only items with a usable position become a [RoadEvent]. */
data class RoadEvent(
    val identifier: String,
    val type: RoadEventType,
    val title: String,
    val subtitle: String,
    val description: List<String>,
    val lat: Double,
    val lon: Double,
    val blocked: Boolean,
    /** Planned for later, not active now. */
    val future: Boolean,
    /** The stretch of road the event covers, in driving direction. Long roadworks are kilometres long; [lat]/[lon] is only its start. */
    val geometry: List<RoutePoint> = emptyList(),
)

/** A [RoadEvent] placed on the current route: [distanceAlongMeters] from the route start, [offsetMeters] from the line. */
data class RouteEvent(
    val event: RoadEvent,
    val distanceAlongMeters: Double,
    val offsetMeters: Double,
    /** Where the event stretch ends along the route; equal to [distanceAlongMeters] for a point event. */
    val endAlongMeters: Double = distanceAlongMeters,
) {
    // Equality by identifier and distances only, so the StateFlow does not compare whole geometry lists on every tick
    override fun equals(other: Any?): Boolean = other is RouteEvent &&
        other.event.identifier == event.identifier && other.event.type == event.type &&
        other.event.title == event.title && other.event.blocked == event.blocked && other.event.description == event.description &&
        other.distanceAlongMeters == distanceAlongMeters && other.endAlongMeters == endAlongMeters &&
        other.offsetMeters == offsetMeters

    override fun hashCode(): Int = event.identifier.hashCode() * 31 + distanceAlongMeters.hashCode()
}
