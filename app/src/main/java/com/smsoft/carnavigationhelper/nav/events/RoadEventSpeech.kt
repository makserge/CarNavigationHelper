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
    class Warning(val id: String, val text: String)

    /** The warning for the nearest event that is ahead, within range and not yet spoken, or null. Does not mark it as spoken. */
    fun peek(events: List<RouteEvent>, progressMeters: Double, language: NavLanguage): Warning? {
        for (e in events) {
            // Inside a long roadwork its start is behind the car, but the works are still ahead until the end of the stretch
            val d = (e.distanceAlongMeters - progressMeters).let { if (it < 0 && e.endAlongMeters >= progressMeters) 0.0 else it }
            if (d < 0 || d > announceMeters) continue
            if (e.event.identifier in announced) continue
            return Warning(e.event.identifier, RoadEventPhrases.text(e.event.type, d, language))
        }
        return null
    }

    /** Marks the event as spoken: it is not announced again. */
    fun commit(id: String) {
        announced.add(id)
    }

    /** [peek] and [commit] in one step, for callers that always speak the text. */
    fun next(events: List<RouteEvent>, progressMeters: Double, language: NavLanguage): String? =
        peek(events, progressMeters, language)?.also { commit(it.id) }?.text

    fun reset() = announced.clear()

    companion object {
        const val ANNOUNCE_METERS = 5_000.0
    }
}
