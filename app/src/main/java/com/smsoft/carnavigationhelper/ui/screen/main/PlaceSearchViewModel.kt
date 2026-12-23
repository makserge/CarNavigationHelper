package com.smsoft.carnavigationhelper.ui.screen.main

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.smsoft.carnavigationhelper.nav.NavigationController
import com.smsoft.carnavigationhelper.nav.search.HistoryEntry
import com.smsoft.carnavigationhelper.nav.search.PlaceResult
import com.smsoft.carnavigationhelper.nav.search.PlaceSearch
import com.smsoft.carnavigationhelper.nav.search.PlaceSearchModel
import com.smsoft.carnavigationhelper.repository.UserPreferencesRepository
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import javax.inject.Inject

/** The address search over the map. A tap on a result starts the navigation to it. */
@HiltViewModel
class PlaceSearchViewModel @Inject constructor(
    private val controller: NavigationController,
    search: PlaceSearch,
    private val preferences: UserPreferencesRepository,
) : ViewModel() {
    private val model = PlaceSearchModel(search, viewModelScope, near = { controller.currentPosition() })
    val state = model.state

    /** The last chosen destinations, newest first (at most 30). The panel shows them while the query is empty. */
    val history: StateFlow<List<HistoryEntry>> = preferences.searchHistoryFlow
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    /** The online search switch (off by default): the panel offers to turn it on when the offline search finds nothing. */
    val onlineEnabled: StateFlow<Boolean> = preferences.onlineSearchEnabledFlow
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), true)

    /** The one-tap action of the hint: turns the online search on (only on this tap) and searches the typed text again. */
    fun turnOnOnlineSearch() {
        viewModelScope.launch {
            preferences.setOnlineSearchEnabled(true)
            // The search reads the switch from its own collector of the same store: give it a moment to see the change
            kotlinx.coroutines.delay(250)
            model.refresh()
            val q = model.state.value.query
            if (q.isNotBlank()) model.setQuery(q)
        }
    }

    fun refresh() = model.refresh()
    fun setQuery(text: String) = model.setQuery(text)
    fun clear() = model.clear()

    fun choose(result: PlaceResult) {
        remember(HistoryEntry.from(result, System.currentTimeMillis()))
        controller.start(result.point)
        model.clear()
    }

    /** A tap on a recent destination: navigates there and moves it to the top. */
    fun chooseHistory(entry: HistoryEntry) {
        remember(entry.copy(timestampMs = System.currentTimeMillis()))
        controller.start(entry.point)
        model.clear()
    }

    /** An EV trip to [result] also goes into the recent destinations (the same list as Go) and moves to the top. */
    fun rememberDestination(result: PlaceResult) = remember(HistoryEntry.from(result, System.currentTimeMillis()))

    fun deleteHistory(entry: HistoryEntry) {
        viewModelScope.launch { preferences.removeSearchHistory(entry) }
    }

    fun clearHistory() {
        viewModelScope.launch { preferences.clearSearchHistory() }
    }

    private fun remember(entry: HistoryEntry) {
        viewModelScope.launch { preferences.addSearchHistory(entry) }
    }
}
