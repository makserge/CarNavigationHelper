package com.smsoft.carnavigationhelper.nav.search

import com.smsoft.carnavigationhelper.nav.RoutePoint
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

data class PlaceSearchUiState(
    val query: String = "",
    val results: List<PlaceResult> = emptyList(),
    val searching: Boolean = false,
    /** No address database is installed. */
    val noData: Boolean = false,
    /** The query is long enough and the search found nothing. */
    val noMatch: Boolean = false,
    /** The online fallback was tried and failed (no network, server error). */
    val onlineError: Boolean = false,
)

/**
 * Debounced search as a state; the view model wraps it. [near] gives the car position for ranking.
 * "Is data installed" is asked through the suspending [PlaceSearch.hasData] (IO dispatcher), never on the main thread.
 */
class PlaceSearchModel(
    private val search: PlaceSearch,
    private val scope: CoroutineScope,
    private val near: suspend () -> RoutePoint?,
    private val debounceMs: Long = 300L,
) {
    private val mutable = MutableStateFlow(PlaceSearchUiState())
    val state: StateFlow<PlaceSearchUiState> = mutable.asStateFlow()
    private var job: Job? = null
    private var checkJob: Job? = null

    init {
        refresh()
    }

    /** Re-checks whether data is installed, for example when the search opens. */
    fun refresh() {
        checkJob?.cancel()
        checkJob = scope.launch {
            val noData = !search.hasData()
            mutable.value = mutable.value.copy(noData = noData)
        }
    }

    fun setQuery(text: String) {
        job?.cancel()
        if (QueryBuilder.build(text) == null) {
            mutable.value = PlaceSearchUiState(query = text, noData = mutable.value.noData)
            refresh()
            return
        }
        mutable.value = mutable.value.copy(query = text, searching = true, noData = false, noMatch = false, onlineError = false)
        job = scope.launch {
            // Nothing runs before the user stopped typing for debounceMs; every new character cancels this job
            delay(debounceMs)
            if (!search.hasData()) {
                mutable.value = PlaceSearchUiState(query = text, noData = true)
                return@launch
            }
            val outcome = try {
                search.searchWithStatus(text, near())
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                SearchOutcome(emptyList())
            }
            mutable.value = mutable.value.copy(
                results = outcome.results,
                searching = false,
                noMatch = outcome.results.isEmpty() && !outcome.onlineError,
                onlineError = outcome.onlineError,
            )
        }
    }

    fun clear() {
        job?.cancel()
        mutable.value = PlaceSearchUiState(noData = mutable.value.noData)
        refresh()
    }
}
