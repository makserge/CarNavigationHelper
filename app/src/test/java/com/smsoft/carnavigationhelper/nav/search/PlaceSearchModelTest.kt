package com.smsoft.carnavigationhelper.nav.search

import com.smsoft.carnavigationhelper.nav.RoutePoint
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PlaceSearchModelTest {
    private class FakeSearch(var data: Boolean = true) : PlaceSearch {
        val queries = ArrayList<String>()
        override suspend fun hasData() = data
        override suspend fun search(query: String, near: RoutePoint?): List<PlaceResult> {
            queries += query
            return listOf(PlaceResult(1, query, "", "address", RoutePoint(1.0, 2.0)))
        }
    }

    private val scope = CoroutineScope(Dispatchers.Default)

    @After fun tearDown() = scope.cancel()

    private fun model(fake: FakeSearch, debounce: Long = 100) =
        PlaceSearchModel(fake, scope, near = { null }, debounceMs = debounce)

    @Test fun debounceSearchesOnlyTheLastText() = runBlocking {
        val fake = FakeSearch()
        val m = model(fake)
        m.setQuery("ha"); delay(30); m.setQuery("hau"); delay(30); m.setQuery("haupt")
        withTimeout(5000) { m.state.first { it.results.isNotEmpty() } }
        assertEquals(listOf("haupt"), fake.queries)
    }

    @Test fun shortQueryDoesNotSearch() = runBlocking {
        val fake = FakeSearch()
        val m = model(fake, debounce = 20)
        m.setQuery("h")
        delay(150)
        assertTrue(fake.queries.isEmpty())
        assertTrue(m.state.value.results.isEmpty())
        assertEquals("h", m.state.value.query)
    }

    @Test fun noDataState() = runBlocking {
        val fake = FakeSearch(data = false)
        val m = model(fake, debounce = 20)
        withTimeout(5000) { m.state.first { it.noData } }
        m.setQuery("haupt")
        delay(150)
        withTimeout(5000) { m.state.first { it.noData } }
        assertTrue(fake.queries.isEmpty())
        fake.data = true
        m.refresh()
        withTimeout(5000) { m.state.first { !it.noData } }
        assertEquals(false, m.state.value.noData)
    }

    @Test fun shortenedQueryClearsResults() = runBlocking {
        val fake = FakeSearch()
        val m = model(fake, debounce = 20)
        m.setQuery("haupt")
        withTimeout(5000) { m.state.first { it.results.isNotEmpty() } }
        m.setQuery("h")
        assertTrue(m.state.value.results.isEmpty())
    }
}

class PlaceSearchModelDebounceTest {
    private class Slow : PlaceSearch {
        val started = java.util.concurrent.CopyOnWriteArrayList<String>()
        val finished = java.util.concurrent.CopyOnWriteArrayList<String>()
        override suspend fun hasData() = true
        override suspend fun search(query: String, near: RoutePoint?): List<PlaceResult> {
            started += query
            delay(300)
            finished += query
            return listOf(PlaceResult(1, query, "", "address", RoutePoint(1.0, 2.0)))
        }
    }

    @Test fun typingQuicklySearchesOnceAndNothingBeforeSilence() = runBlocking {
        val scope = CoroutineScope(Dispatchers.Default)
        val s = Slow()
        val m = PlaceSearchModel(s, scope, near = { null }, debounceMs = 200)
        var typed = ""
        "maienstr".forEach { typed += it; m.setQuery(typed); delay(40) }
        delay(100)
        assertTrue(s.started.isEmpty()) // still within 200 ms of the last character
        assertTrue(m.state.value.searching)
        withTimeout(5000) { m.state.first { it.results.isNotEmpty() } }
        assertEquals(listOf("maienstr"), s.started)
        assertEquals("maienstr", m.state.value.results.single().title)
        scope.cancel()
    }

    @Test fun newCharacterCancelsRunningSearchAndStaleResultNeverShows() = runBlocking {
        val scope = CoroutineScope(Dispatchers.Default)
        val s = Slow()
        val m = PlaceSearchModel(s, scope, near = { null }, debounceMs = 50)
        m.setQuery("maien")
        delay(150) // the search for "maien" is running
        m.setQuery("maienstr")
        withTimeout(5000) { m.state.first { it.results.isNotEmpty() } }
        assertEquals(listOf("maien", "maienstr"), s.started)
        assertEquals(listOf("maienstr"), s.finished)
        assertEquals("maienstr", m.state.value.results.single().title)
        m.clear()
        assertTrue(m.state.value.results.isEmpty())
        scope.cancel()
    }
}
