package com.smsoft.carnavigationhelper.nav.search

import com.smsoft.carnavigationhelper.nav.RoutePoint
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.withTimeout

/**
 * Offline search first. The online search is asked only when [onlineEnabled] is on, [isConnected], the offline search
 * found fewer than [ENOUGH_OFFLINE] places or only weak ones, see [needsOnline] (or there is no offline data) and the query has at least [MIN_ONLINE_QUERY]
 * characters; it gets [ONLINE_TIMEOUT_MS] and its places are appended to the offline ones.
 */
class CompositePlaceSearch(
    private val offline: PlaceSearch,
    private val online: OnlineSearch,
    /** False when the device has no working internet: the online search is skipped, never waited for. */
    private val isConnected: () -> Boolean = { true },
    private val onlineEnabled: () -> Boolean,
) : PlaceSearch {
    /** With the online fallback on, the search works without installed data. */
    override suspend fun hasData(): Boolean = offline.hasData() || onlineEnabled()

    override suspend fun search(query: String, near: RoutePoint?): List<PlaceResult> =
        searchWithStatus(query, near).results

    override suspend fun searchWithStatus(query: String, near: RoutePoint?): SearchOutcome {
        val found = if (offline.hasData()) offline.search(query, near) else emptyList()
        if (!needsOnline(found, query)) return SearchOutcome(found)
        if (!onlineEnabled() || query.trim().length < MIN_ONLINE_QUERY) return SearchOutcome(found)
        // No internet: the offline result is the answer, at once and without an error message
        if (!isConnected()) return SearchOutcome(found)
        val outcome = try {
            withTimeout(ONLINE_TIMEOUT_MS) { online.search(query, near) }
        } catch (e: TimeoutCancellationException) {
            OnlineOutcome(emptyList(), error = true)
        }
        val merged = liftExactNames(ResultMerge.results(found, outcome.results.map { it.copy(online = true) }), query)
        return SearchOutcome(merged, onlineError = outcome.error && found.isEmpty())
    }

    companion object {
        /**
         * True when the offline result is too weak to be the answer: fewer than [ENOUGH_OFFLINE] places, or (for a short
         * query without numbers, a town or POI name) no result has the typed words as whole words of its name. "Hamburg" with only
         * "Hamburger Strasse" streets offline is weak, "Hauptstrasse" with "Hauptstrasse 5" is not.
         */
        fun needsOnline(found: List<PlaceResult>, query: String): Boolean {
            if (found.size < ENOUGH_OFFLINE) return true
            val tokens = QueryBuilder.tokens(query)
            if (tokens.isEmpty() || tokens.size > 2 || tokens.any { it.first().isDigit() }) return false
            return found.none { r -> QueryBuilder.tokens(r.title).let { words -> tokens.all { it in words } } }
        }

        /** Merged offline + online list: a town or POI named exactly like the query comes first (stable otherwise). */
        fun liftExactNames(results: List<PlaceResult>, query: String): List<PlaceResult> {
            val tokens = QueryBuilder.tokens(query)
            if (tokens.isEmpty() || tokens.size > 2) return results
            return results.sortedBy { if ((it.kind == "place" || it.kind == "poi") && Ranker.isWholeName(it.title, tokens)) 0 else 1 }
        }

        const val MIN_ONLINE_QUERY = 3
        const val ENOUGH_OFFLINE = 5
        const val ONLINE_TIMEOUT_MS = 2_500L
    }
}
