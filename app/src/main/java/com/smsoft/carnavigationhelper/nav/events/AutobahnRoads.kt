package com.smsoft.carnavigationhelper.nav.events

import com.smsoft.carnavigationhelper.nav.Maneuver

/** Finds the autobahn names on a route. Only the names, never the position, are sent to the Autobahn API. */
object AutobahnRoads {
    private val autobahn = Regex("^A\\s*(\\d{1,3})$", RegexOption.IGNORE_CASE)

    /** "A 93", "A93" -> "A93"; "A 6/E 50" gives "A6" (the "E 50" part is ignored); other names give nothing. */
    fun normalize(name: String): List<String> =
        name.split('/', ';', ',').mapNotNull { part ->
            autobahn.matchEntire(part.trim())?.groupValues?.get(1)?.toIntOrNull()?.let { "A$it" }
        }

    /** The distinct autobahn names of all [maneuvers] in route order. */
    fun of(maneuvers: List<Maneuver>): List<String> {
        val result = LinkedHashSet<String>()
        for (m in maneuvers) for (name in m.streetNames) result += normalize(name)
        return result.toList()
    }
}
