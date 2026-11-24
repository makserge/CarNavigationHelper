package com.smsoft.carnavigationhelper.nav.search

import com.smsoft.carnavigationhelper.nav.RoutePoint
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.withTimeout

/**
 * Offline search first. The online search is asked only when [onlineEnabled] is on, [isConnected], the offline search
 * found fewer than [ENOUGH_OFFLINE] places (or there is no offline data) and the query has at least [MIN_ONLINE_QUERY]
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
        if (found.size >= ENOUGH_OFFLINE) return SearchOutcome(found)
        if (!onlineEnabled() || query.trim().length < MIN_ONLINE_QUERY) return SearchOutcome(found)
        // No internet: the offline result is the answer, at once and without an error message
        if (!isConnected()) return SearchOutcome(found)
        val outcome = try {
            withTimeout(ONLINE_TIMEOUT_MS) { online.search(query, near) }
        } catch (e: TimeoutCancellationException) {
            OnlineOutcome(emptyList(), error = true)
        }
        val merged = ResultMerge.results(found, outcome.results.map { it.copy(online = true) })
        return SearchOutcome(merged, onlineError = outcome.error && found.isEmpty())
    }

    companion object {
        const val MIN_ONLINE_QUERY = 3
        const val ENOUGH_OFFLINE = 5
        const val ONLINE_TIMEOUT_MS = 2_500L
    }
}
