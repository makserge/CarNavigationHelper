package com.smsoft.carnavigationhelper.nav.events

import com.smsoft.carnavigationhelper.nav.Maneuver

/** Finds the autobahn names on a route. Only the names, never the position, are sent to the Autobahn API. */
object AutobahnRoads {
    // "A 64a" and "A99a" are roads of the API too
    private val autobahn = Regex("^A\\s*(\\d{1,3})\\s*([a-z])?$", RegexOption.IGNORE_CASE)

    /** "A 93", "A93" -> "A93"; "A 64a" -> "A64a"; "A 6/E 50" gives "A6" (the "E 50" part is ignored); other names give nothing. */
    fun normalize(name: String): List<String> =
        name.split('/', ';', ',').mapNotNull { part ->
            val m = autobahn.matchEntire(part.trim()) ?: return@mapNotNull null
            val n = m.groupValues[1].toIntOrNull() ?: return@mapNotNull null
            "A$n" + m.groupValues[2].lowercase()
        }

    /** The distinct autobahn names of all [maneuvers] in route order: street names and the road an exit branches to. */
    fun of(maneuvers: List<Maneuver>): List<String> {
        val result = LinkedHashSet<String>()
        for (m in maneuvers) {
            for (name in m.streetNames) result += normalize(name)
            m.exitBranch?.let { result += normalize(it) }
        }
        return result.toList()
    }
}
