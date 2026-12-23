package com.smsoft.carnavigationhelper.nav.events

import com.smsoft.carnavigationhelper.nav.DistancePhrases
import com.smsoft.carnavigationhelper.nav.NavLanguage

/** The spoken warning text of a road event. Pure function. */
object RoadEventPhrases {
    /** Closer than this the text says "ahead" instead of a distance. */
    const val AHEAD_METERS = 100.0

    /** "Roadworks in 5 kilometers", "Closure ahead", "Baustelle in 5 Kilometern". */
    fun text(type: RoadEventType, distanceMeters: Double, language: NavLanguage): String {
        val near = distanceMeters < AHEAD_METERS
        val amount = DistancePhrases.amount(distanceMeters, language, dative = true)
        return when (language) {
            NavLanguage.ENGLISH -> {
                val noun = when (type) {
                    RoadEventType.ROADWORKS -> "Roadworks"
                    RoadEventType.WARNING -> "Traffic warning"
                    RoadEventType.CLOSURE -> "Road closure"
                }
                if (near) "$noun ahead" else "$noun in $amount"
            }
            NavLanguage.GERMAN -> {
                val noun = when (type) {
                    RoadEventType.ROADWORKS -> "Baustelle"
                    RoadEventType.WARNING -> "Verkehrswarnung"
                    RoadEventType.CLOSURE -> "Sperrung"
                }
                if (near) "$noun voraus" else "$noun in $amount"
            }
        }
    }
}

/** Says each event once, when it comes within [announceMeters]. Not thread safe, one instance per navigation. */
class RoadEventAnnouncer(private val announceMeters: Double = ANNOUNCE_METERS) {
    private val announced = HashSet<String>()

    /** A warning to speak: [id] is committed with [commit] once it was really spoken. */
    class Warning(val id: String, val text: String, val distanceMeters: Double = Double.MAX_VALUE)

    /** The warning for the nearest event that is ahead, within range and not yet spoken, or null. Does not mark it as spoken. */
    fun peek(
        events: List<RouteEvent>,
        progressMeters: Double,
        language: NavLanguage,
        /** The clock of the check; with it an event is spoken only when it is still there when the car arrives. */
        nowMs: Long? = null,
        speedMps: Float? = null,
        /** Extra veto, e.g. data that is too old to speak from. */
        canSpeak: (RouteEvent) -> Boolean = { true },
    ): Warning? {
        for (e in events) {
            // A crew that moves along the road (or whose permit covers many kilometres) is no fixed site: map only, no voice
            if (e.event.moving) continue
            // Inside a long roadwork its start is behind the car, but the works are still ahead until the end of the stretch
            val d = (e.distanceAlongMeters - progressMeters).let { if (it < 0 && e.endAlongMeters >= progressMeters) 0.0 else it }
            if (d < 0 || d > announceMeters) continue
            if (e.event.identifier in announced) continue
            if (nowMs != null) {
                // The list is up to a minute old: check the time window again, for the moment the car gets there
                val arrivalMs = nowMs + (d / maxOf((speedMps ?: 0f).toDouble(), MIN_SPEED_MPS) * 1000.0).toLong()
                if (!EventSchedule.activeAt(e.event, arrivalMs) || !EventSchedule.activeAt(e.event, nowMs) ||
                    EventSchedule.isStale(e.event, nowMs)
                ) continue
            }
            if (!canSpeak(e)) continue
            return Warning(e.event.identifier, RoadEventPhrases.text(e.event.type, d, language), d)
        }
        return null
    }

    /**
     * The warnings that will most likely be spoken soon (pure, for the prefetch): for every fixed event not spoken yet
     * that is still up to [aheadMeters] outside the announce range, its text at the edge of the range ("Roadworks in 5
     * kilometers": the distance is rounded when it is said). An event that first shows up inside the range is not
     * known ahead; a miss only costs render time.
     */
    fun upcomingTexts(events: List<RouteEvent>, progressMeters: Double, language: NavLanguage, aheadMeters: Double = PREFETCH_AHEAD_METERS): List<String> {
        val out = ArrayList<String>()
        for (e in events) {
            if (e.event.moving || e.event.identifier in announced) continue
            val d = e.distanceAlongMeters - progressMeters
            if (d <= announceMeters || d > announceMeters + aheadMeters) continue
            out.add(RoadEventPhrases.text(e.event.type, announceMeters, language))
        }
        return out.distinct()
    }

    /** Marks the event as spoken: it is not announced again. */
    fun commit(id: String) {
        announced.add(id)
    }

    /** [peek] and [commit] in one step, for callers that always speak the text. */
    fun next(events: List<RouteEvent>, progressMeters: Double, language: NavLanguage): String? =
        peek(events, progressMeters, language)?.also { commit(it.id) }?.text

    fun notYetSpoken(id: String): Boolean = id !in announced

    fun reset() = announced.clear()

    companion object {
        const val ANNOUNCE_METERS = 5_000.0

        /** A warning is rendered ahead when its event is at most this far outside the announce range. */
        const val PREFETCH_AHEAD_METERS = 3_000.0

        /** The speed assumed for the arrival time when the car is slower or the speed is unknown (54 km/h). */
        const val MIN_SPEED_MPS = 15.0
    }
}
