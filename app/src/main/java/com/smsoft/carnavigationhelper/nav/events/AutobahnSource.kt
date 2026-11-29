package com.smsoft.carnavigationhelper.nav.events

import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope

/**
 * Source #1: the Autobahn GmbH open API (the code that used to live inside the tracker, behaviour unchanged). It asks for
 * every autobahn named on the route and the three services of each; a road or service that fails keeps its last answer.
 * Only road names are sent, never a position.
 */
class AutobahnSource(
    private val client: AutobahnClient,
    override val pollIntervalMs: Long = DEFAULT_POLL_MS,
) : RoadDataSource {
    companion object {
        const val ID = "autobahn"
        const val NAME = "Autobahn GmbH"
        const val ATTRIBUTION = "Die Autobahn GmbH des Bundes (verkehr.autobahn.de)"
        const val DEFAULT_POLL_MS = 5 * 60_000L

        /** Germany, with a margin: the API knows German autobahns only. */
        val GERMANY = Coverage.BBox(47.2, 5.8, 55.1, 15.1)
    }

    override val id = ID
    override val name = NAME
    override val attribution = ATTRIBUTION
    override val coverage: Coverage = GERMANY
    override val maxAgeMs = 60 * 60_000L
    override val earlyRefresh = true

    private var cache: Map<Pair<String, RoadEventType>, List<RoadEvent>> = emptyMap()

    private fun roads(corridor: Corridor) = AutobahnRoads.of(corridor.route.maneuvers)

    override fun applies(corridor: Corridor): Boolean = coverage.intersects(corridor) && roads(corridor).isNotEmpty()

    override fun requestKey(corridor: Corridor): String = roads(corridor).joinToString(",")

    override suspend fun fetch(corridor: Corridor, nowMs: Long): FetchResult {
        val roads = roads(corridor)
        if (roads.isEmpty()) return FetchResult(emptyList(), ok = true)
        val keys = roads.flatMap { road -> RoadEventType.entries.map { road to it } }
        val results = coroutineScope {
            keys.map { key -> async { key to client.fetch(key.first, key.second) } }.awaitAll()
        }
        val updated = HashMap(cache.filterKeys { it in keys })
        val fresh = HashSet<String>()
        var anySuccess = false
        for ((key, list) in results) {
            if (list != null) {
                updated[key] = list
                anySuccess = true
                for (e in list) fresh += e.identifier
            }
        }
        cache = updated
        val all = updated.values.flatten()
        return FetchResult(all, ok = anySuccess, staleIds = all.map { it.identifier }.filter { it !in fresh }.toSet())
    }

    override fun reset() {
        cache = emptyMap()
    }
}
