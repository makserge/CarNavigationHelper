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
    /** `display_type` of the API (ROADWORKS, SHORT_TERM_ROADWORKS, CLOSURE, CLOSURE_ENTRY_EXIT, WARNING ...). */
    val displayType: String = "",
    /** Ramp events are only placed on a route that really drives the ramp. */
    val kind: EventKind = EventKind.MAINLINE,
    /** Times in which the works are present, from the description text; empty when it names none. */
    val windows: List<TimeWindow> = emptyList(),
    /** "Max. 80 km/h" of the description. */
    val maxSpeedKmh: Int? = null,
    val lengthMeters: Double = 0.0,
    /** When a warning began (`startTimestamp`). */
    val startedAtMs: Long? = null,
    /** Jam: delay in minutes and average speed in km/h. */
    val delayMinutes: Int? = null,
    val averageSpeedKmh: Int? = null,
    /** A crew that moves along the road: a marker, but the stretch is not tinted. */
    val moving: Boolean = false,
    val source: String? = null,
    /** A lane is closed (CLOSED in the lane symbols of the API). */
    val closedLanes: Boolean = false,
    /** The [RoadDataSource.id] that delivered the event. Identifiers are unique across sources (other sources prefix theirs). */
    val sourceId: String = AutobahnSource.ID,
    /** Licence attribution of the data of this event, shown where the licence requires it. */
    val attribution: String? = null,
    /** What the source says about the effect when it gives no delay figure; the ETA adds a capped estimate for it. */
    val impact: ImpactHint? = null,
)

/** The kind of effect of an event without figures: a lane less (small estimate) or a partial closure (larger estimate). */
enum class ImpactHint { LANE_REDUCED, PARTIAL_CLOSURE }

/** What the app did about a full closure on the route. */
enum class ClosureStatus { WARNING_ONLY, REROUTED, NO_ALTERNATIVE }

/** A [RoadEvent] placed on the current route: [distanceAlongMeters] from the route start, [offsetMeters] from the line. */
data class RouteEvent(
    val event: RoadEvent,
    val distanceAlongMeters: Double,
    val offsetMeters: Double,
    /** Where the event stretch ends along the route; equal to [distanceAlongMeters] for a point event. */
    val endAlongMeters: Double = distanceAlongMeters,
    /** How old the data was when placed (ms since a source last confirmed it); old data counts less in the ETA. Part of equality by whole minutes only, so the flow publishes the ageing. */
    val dataAgeMs: Long = 0L,
    val closureStatus: ClosureStatus? = null,
) {
    // Equality by identifier and distances only, so the StateFlow does not compare whole geometry lists on every tick
    override fun equals(other: Any?): Boolean = other is RouteEvent &&
        other.event.identifier == event.identifier && other.event.type == event.type &&
        other.event.title == event.title && other.event.blocked == event.blocked && other.event.description == event.description &&
        other.distanceAlongMeters == distanceAlongMeters && other.endAlongMeters == endAlongMeters &&
        other.offsetMeters == offsetMeters && other.closureStatus == closureStatus &&
        other.dataAgeMs / 60_000L == dataAgeMs / 60_000L

    override fun hashCode(): Int = event.identifier.hashCode() * 31 + distanceAlongMeters.hashCode()
}
