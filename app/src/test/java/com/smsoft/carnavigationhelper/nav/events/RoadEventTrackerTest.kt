package com.smsoft.carnavigationhelper.nav.events

import com.smsoft.carnavigationhelper.nav.Maneuver
import com.smsoft.carnavigationhelper.nav.NavLanguage
import com.smsoft.carnavigationhelper.nav.Route
import com.smsoft.carnavigationhelper.nav.RoutePoint
import kotlinx.coroutines.CancellableContinuation
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.suspendCancellableCoroutine
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.coroutines.resume

class RoadEventTrackerTest {

    private class FakeClient : AutobahnClient {
        val calls = ArrayList<Pair<String, RoadEventType>>()
        val data = HashMap<Pair<String, RoadEventType>, List<RoadEvent>>()
        var offline = false
        override suspend fun fetch(road: String, type: RoadEventType): List<RoadEvent>? {
            calls += road to type
            if (offline) return null
            return data[road to type] ?: emptyList()
        }
    }

    /** Time that only moves when a test lets the loop wake up. */
    private class FakeTime {
        var now = 1_000_000L
        private var waiting: CancellableContinuation<Unit>? = null
        suspend fun pause(ms: Long) {
            suspendCancellableCoroutine<Unit> { waiting = it }
            now += ms
        }
        fun tick() {
            val w = waiting
            waiting = null
            w?.resume(Unit)
        }
    }

    private val job = Job()
    private val scope = CoroutineScope(Dispatchers.Unconfined + job)
    private val client = FakeClient()
    private val time = FakeTime()
    private var enabled = true

    @After
    fun tearDown() {
        scope.cancel()
    }

    private fun tracker(interval: Long = 300_000L, poll: Long = 100_000L) = RoadEventTracker(
        client, { enabled }, scope, intervalMs = interval, clock = { time.now }, pause = time::pause,
        pollMs = poll, rerouteGapMs = 60_000L, computeContext = Dispatchers.Unconfined,
    )

    private fun route(road: String = "A 93", lat: Double = 49.0, lon: Double = 11.0): Route {
        val shape = (0..100).map { RoutePoint(lat + it * 0.001, lon) }
        val m = listOf(Maneuver(1, "Go", null, null, listOf(road), 11_000.0, 600.0, 0, 100))
        return Route(shape, m, 11_000.0, 600.0)
    }

    private fun event(id: String, lat: Double, type: RoadEventType = RoadEventType.ROADWORKS, lon: Double = 11.0) =
        RoadEvent(id, type, id, "", emptyList(), lat, lon, false, false)

    @Test
    fun fetchesOnlyRoadsOfTheRouteAndAllThreeTypes() {
        client.data["A93" to RoadEventType.CLOSURE] = listOf(event("c", 49.05, RoadEventType.CLOSURE))
        val t = tracker()
        t.begin(route("A 93"))
        assertEquals(
            setOf("A93" to RoadEventType.ROADWORKS, "A93" to RoadEventType.WARNING, "A93" to RoadEventType.CLOSURE),
            client.calls.toSet()
        )
        assertEquals(3, client.calls.size)
        assertEquals(listOf("c"), t.events.value.map { it.event.identifier })
    }

    @Test
    fun routeWithoutAutobahnMakesNoRequest() {
        val t = tracker()
        t.begin(route("B 15"))
        assertTrue(client.calls.isEmpty())
        assertTrue(t.events.value.isEmpty())
    }

    @Test
    fun refreshesEveryIntervalWhileNavigating() {
        val t = tracker(interval = 300_000L, poll = 100_000L)
        t.begin(route())
        assertEquals(3, client.calls.size)
        time.tick() // +100 s
        time.tick() // +200 s
        assertEquals(3, client.calls.size)
        time.tick() // +300 s: due
        assertEquals(6, client.calls.size)
        t.stop()
        time.tick()
        time.tick()
        time.tick()
        assertEquals(6, client.calls.size)
    }

    @Test
    fun keepsLastResultWhenOffline() {
        client.data["A93" to RoadEventType.WARNING] = listOf(event("w", 49.03, RoadEventType.WARNING))
        val t = tracker(interval = 100_000L, poll = 100_000L)
        t.begin(route())
        assertEquals(listOf("w"), t.events.value.map { it.event.identifier })
        client.offline = true
        time.tick()
        assertEquals(6, client.calls.size)
        assertEquals(listOf("w"), t.events.value.map { it.event.identifier })
        // back online with new data: replaced
        client.offline = false
        client.data["A93" to RoadEventType.WARNING] = listOf(event("w2", 49.04, RoadEventType.WARNING))
        time.tick()
        assertEquals(listOf("w2"), t.events.value.map { it.event.identifier })
    }

    @Test
    fun partialFailureKeepsOldEventsOfThatServiceOnly() {
        client.data["A93" to RoadEventType.ROADWORKS] = listOf(event("r", 49.02))
        client.data["A93" to RoadEventType.WARNING] = listOf(event("w", 49.03, RoadEventType.WARNING))
        val failing = object : AutobahnClient {
            var failWarning = false
            override suspend fun fetch(road: String, type: RoadEventType): List<RoadEvent>? =
                if (failWarning && type == RoadEventType.WARNING) null else client.fetch(road, type)
        }
        val t = RoadEventTracker(failing, { true }, scope, intervalMs = 100_000L, clock = { time.now },
            pause = time::pause, pollMs = 100_000L, computeContext = Dispatchers.Unconfined)
        t.begin(route())
        failing.failWarning = true
        client.data.remove("A93" to RoadEventType.ROADWORKS)
        time.tick()
        assertEquals(listOf("w"), t.events.value.map { it.event.identifier })
    }

    @Test
    fun progressHidesEventsBehindTheCarAndSpeaksOnce() {
        client.data["A93" to RoadEventType.ROADWORKS] = listOf(event("near", 49.02), event("far", 49.08))
        val t = tracker()
        t.begin(route())
        assertEquals(listOf("near", "far"), t.events.value.map { it.event.identifier })

        // near is 2224 m, far 8896 m from the start
        assertEquals("Roadworks in 2 kilometers", t.onProgress(100.0, NavLanguage.ENGLISH))
        t.warningSpoken()
        assertNull(t.onProgress(200.0, NavLanguage.ENGLISH))
        assertNull(t.onProgress(3_000.0, NavLanguage.ENGLISH)) // near passed, far still 5.9 km away
        assertEquals(listOf("far"), t.events.value.map { it.event.identifier })
        assertEquals("Baustelle in 5 Kilometern", t.onProgress(3_900.0, NavLanguage.GERMAN))
    }

    @Test
    fun disabledSettingClearsEventsAndStopsRequests() {
        client.data["A93" to RoadEventType.ROADWORKS] = listOf(event("r", 49.02))
        val t = tracker(interval = 100_000L, poll = 100_000L)
        t.begin(route())
        assertEquals(1, t.events.value.size)
        enabled = false
        time.tick()
        assertTrue(t.events.value.isEmpty())
        assertEquals(3, client.calls.size)
        enabled = true
        time.tick() // back on: loads at once
        assertEquals(6, client.calls.size)
        assertEquals(1, t.events.value.size)
    }

    @Test
    fun disabledFromTheStartMakesNoRequest() {
        enabled = false
        val t = tracker()
        t.begin(route())
        assertTrue(client.calls.isEmpty())
        assertTrue(t.events.value.isEmpty())
    }

    @Test
    fun rerouteOnSameRoadsReprojectsWithoutNewRequestsUntilTheGapPassed() {
        client.data["A93" to RoadEventType.ROADWORKS] = listOf(event("r", 49.05))
        val t = tracker(interval = 1_000_000L, poll = 10_000L)
        t.begin(route())
        assertEquals(3, client.calls.size)
        // the new route starts 2.2 km further north: the event is then ahead at 3.3 km
        t.rerouted(route(lat = 49.02))
        time.tick()
        assertEquals(3, client.calls.size)
        assertEquals(listOf("r"), t.events.value.map { it.event.identifier })
        assertEquals(3336.0, t.events.value[0].distanceAlongMeters, 10.0)
    }

    @Test
    fun rerouteOntoOtherRoadsRefreshesAndDropsOldRoads() {
        client.data["A93" to RoadEventType.ROADWORKS] = listOf(event("old", 49.05))
        client.data["A6" to RoadEventType.WARNING] = listOf(event("new", 49.05, RoadEventType.WARNING))
        val t = tracker(interval = 1_000_000L, poll = 10_000L)
        t.begin(route("A 93"))
        t.rerouted(route("A 6"))
        assertTrue(t.events.value.isEmpty()) // old road dropped, the new one loads at the next check
        time.tick()
        assertTrue(client.calls.any { it.first == "A6" })
        assertEquals(listOf("new"), t.events.value.map { it.event.identifier })
    }

    @Test
    fun stopClearsEverything() {
        client.data["A93" to RoadEventType.ROADWORKS] = listOf(event("r", 49.05))
        val t = tracker()
        t.begin(route())
        assertEquals(1, t.events.value.size)
        t.stop()
        assertTrue(t.events.value.isEmpty())
        assertNull(t.onProgress(0.0, NavLanguage.ENGLISH))
    }

    @Test
    fun warningNotSpokenIsOfferedAgainUntilItWasSpoken() {
        client.data["A93" to RoadEventType.ROADWORKS] = listOf(event("near", 49.02))
        val t = tracker()
        t.begin(route())
        assertEquals("Roadworks in 2 kilometers", t.onProgress(100.0, NavLanguage.ENGLISH))
        // dropped (a turn prompt came first): offered again on the next tick
        assertEquals("Roadworks in 2 kilometers", t.onProgress(110.0, NavLanguage.ENGLISH))
        t.warningSpoken()
        assertNull(t.onProgress(120.0, NavLanguage.ENGLISH))
    }

    @Test
    fun matchingRunsOnTheComputeContextNotOnTheCallingThread() {
        client.data["A93" to RoadEventType.ROADWORKS] = listOf(event("near", 49.02))
        val names = java.util.concurrent.CopyOnWriteArrayList<String>()
        val pool = java.util.concurrent.Executors.newSingleThreadExecutor { r -> Thread(r, "compute-test") }
        val recording = object : kotlinx.coroutines.CoroutineDispatcher() {
            override fun dispatch(context: kotlin.coroutines.CoroutineContext, block: Runnable) {
                pool.execute { names += Thread.currentThread().name; block.run() }
            }
        }
        try {
            val t = RoadEventTracker(client, { true }, scope, clock = { time.now }, pause = time::pause, computeContext = recording)
            val caller = Thread.currentThread().name
            t.begin(route())
            val deadline = System.currentTimeMillis() + 5_000
            while (t.events.value.isEmpty() && System.currentTimeMillis() < deadline) Thread.sleep(10)
            assertEquals(listOf("near"), t.events.value.map { it.event.identifier })
            assertTrue(names.contains("compute-test"))
            assertTrue(caller != "compute-test")
        } finally {
            pool.shutdownNow()
        }
    }
}
