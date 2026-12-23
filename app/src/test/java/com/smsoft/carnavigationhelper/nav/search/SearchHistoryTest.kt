package com.smsoft.carnavigationhelper.nav.search

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SearchHistoryTest {
    private fun e(name: String, lat: Double = 50.0, lon: Double = 8.0, t: Long = 0, address: String = "addr") =
        HistoryEntry(name, address, lat, lon, t)

    @Test
    fun newestFirst() {
        var l = emptyList<HistoryEntry>()
        l = SearchHistoryRules.add(l, e("A", 50.0, t = 1))
        l = SearchHistoryRules.add(l, e("B", 51.0, t = 2))
        assertEquals(listOf("B", "A"), l.map { it.name })
    }

    @Test
    fun sameNameAndAddressIsDeduplicatedAndMovesUp() {
        var l = listOf(e("A", 50.0), e("B", 51.0))
        l = SearchHistoryRules.add(l, e(" a ", 60.0, t = 9))
        assertEquals(listOf(" a ", "B"), l.map { it.name })
        assertEquals(9L, l[0].timestampMs)
    }

    @Test
    fun samePositionIsDeduplicatedEvenWithOtherName() {
        val l = SearchHistoryRules.add(listOf(e("A", 50.0, 8.0)), e("Other", 50.00003, 8.00003, address = "x"))
        assertEquals(listOf("Other"), l.map { it.name })
    }

    @Test
    fun limitIsThirtyOldestDropped() {
        var l = emptyList<HistoryEntry>()
        for (i in 1..40) l = SearchHistoryRules.add(l, e("P$i", 40.0 + i, t = i.toLong()))
        assertEquals(30, l.size)
        assertEquals("P40", l.first().name)
        assertEquals("P11", l.last().name)
    }

    @Test
    fun blankEntryIsIgnored() {
        assertTrue(SearchHistoryRules.add(emptyList(), e("", address = "")).isEmpty())
    }

    @Test
    fun removeDropsOnePlace() {
        val l = SearchHistoryRules.remove(listOf(e("A", 50.0), e("B", 51.0)), e("A", 50.0))
        assertEquals(listOf("B"), l.map { it.name })
    }

    @Test
    fun encodeDecodeRoundTripAndBadInput() {
        val l = listOf(e("A", 50.0, t = 5), e("Ae \"q\"", 51.0, 9.0, t = 6))
        assertEquals(l, SearchHistoryRules.decode(SearchHistoryRules.encode(l)))
        assertTrue(SearchHistoryRules.decode(null).isEmpty())
        assertTrue(SearchHistoryRules.decode("not json").isEmpty())
        assertTrue(SearchHistoryRules.decode(SearchHistoryRules.encode(listOf(e("X", 95.0)))).isEmpty())
    }
}

class EvTripRecentsTest {
    private fun place(title: String, lat: Double) =
        PlaceResult(id = 7L, title = title, subtitle = "Street 1", kind = "", point = com.smsoft.carnavigationhelper.nav.RoutePoint(lat, 8.0))

    @Test
    fun anEvTripDestinationEntersTheRecentsAtTheTop() {
        var l = listOf(HistoryEntry("Old", "x", 40.0, 8.0, 1))
        l = SearchHistoryRules.add(l, HistoryEntry.from(place("Berlin", 52.5), 5))
        assertEquals(listOf("Berlin", "Old"), l.map { it.name })
    }

    @Test
    fun aRecentEntryChosenForTheEvTripKeepsItsPlaceAndMovesUp() {
        val a = HistoryEntry("A", "addr", 50.0, 8.0, 1)
        val b = HistoryEntry("B", "addr", 51.0, 8.0, 2)
        val chosen = a.toPlaceResult()
        assertEquals(a.point, chosen.point)
        val l = SearchHistoryRules.add(listOf(b, a), HistoryEntry.from(chosen, 9))
        assertEquals(listOf("A", "B"), l.map { it.name })
        assertEquals(9L, l[0].timestampMs)
    }

    @Test
    fun theSearchShowsTheRecentsWhileTheFieldIsEmpty() {
        assertTrue(com.smsoft.carnavigationhelper.ui.composable.SearchPanelRules.showHistory("", 3, false))
        assertTrue(!com.smsoft.carnavigationhelper.ui.composable.SearchPanelRules.showHistory("ber", 3, false))
    }

    @Test
    fun theOnlineHintShowsOnlyWhenOfflineFoundNothingAndOnlineIsOff() {
        val rules = com.smsoft.carnavigationhelper.ui.composable.SearchPanelRules
        val nothing = PlaceSearchUiState(query = "Hamburg", noMatch = true)
        assertTrue(rules.showOnlineHint(nothing, onlineEnabled = false))
        assertTrue(rules.showOnlineHint(PlaceSearchUiState(noData = true), onlineEnabled = false))
        // online already on (an online error has its own message), still searching, or results found: no hint
        assertTrue(!rules.showOnlineHint(nothing, onlineEnabled = true))
        assertTrue(!rules.showOnlineHint(PlaceSearchUiState(query = "Hamburg", onlineError = true), onlineEnabled = true))
        assertTrue(!rules.showOnlineHint(nothing.copy(searching = true), onlineEnabled = false))
        assertTrue(!rules.showOnlineHint(PlaceSearchUiState(query = "Hamburg"), onlineEnabled = false))
        assertTrue(!rules.showOnlineHint(PlaceSearchUiState(query = "", noMatch = true), onlineEnabled = false))
    }

    @Test
    fun theOnlineSearchStaysOffByDefault() {
        assertTrue(!com.smsoft.carnavigationhelper.repository.UserPreferencesRepository.DEFAULT_ONLINE_SEARCH_ENABLED)
    }
}
