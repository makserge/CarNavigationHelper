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
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.coroutines.resume

class RoadEventFreshnessTest {
    private val now = 10_000_000_000L

    private fun re(
        id: String,
        windows: List<TimeWindow> = emptyList(),
        moving: Boolean = false,
        type: RoadEventType = RoadEventType.ROADWORKS,
        startedAt: Long? = null,
        along: Double = 3_000.0,
    ) = RouteEvent(
        RoadEvent(id, type, id, "", emptyList(), 0.0, 0.0, false, false, windows = windows, moving = moving, startedAtMs = startedAt),
        along, 0.0,
    )

    @Test
    fun windowThatClosedAfterTheListWasBuiltIsNotAnnounced() {
        val ended = re("e", listOf(TimeWindow(now - 3_600_000, now - 30_000)))
        assertNull(RoadEventAnnouncer().peek(listOf(ended), 0.0, NavLanguage.ENGLISH, now, 30f))
        val open = re("o", listOf(TimeWindow(now - 3_600_000, now + 3_600_000)))
        assertNotNull(RoadEventAnnouncer().peek(listOf(open), 0.0, NavLanguage.ENGLISH, now, 30f))
    }

    @Test
    fun windowThatClosesBeforeTheCarArrivesIsNotAnnounced() {
        // 5 km at 25 m/s = 200 s; the window ends in 100 s
        val e = re("e", listOf(TimeWindow(now - 3_600_000, now + 100_000)), along = 5_000.0)
        assertNull(RoadEventAnnouncer().peek(listOf(e), 0.0, NavLanguage.ENGLISH, now, 25f))
        assertNotNull(RoadEventAnnouncer().peek(listOf(e), 0.0, NavLanguage.ENGLISH, now, 60f))
    }

    @Test
    fun movingCrewAndStaleWarningAreNotSpoken() {
        assertNull(RoadEventAnnouncer().peek(listOf(re("m", moving = true)), 0.0, NavLanguage.ENGLISH, now, 30f))
        val stale = re("w", type = RoadEventType.WARNING, startedAt = now - 13 * 3_600_000L)
        assertNull(RoadEventAnnouncer().peek(listOf(stale), 0.0, NavLanguage.ENGLISH, now, 30f))
    }

    @Test
    fun vetoSkipsToTheNextEvent() {
        val a = RoadEventAnnouncer()
        val w = a.peek(listOf(re("old", along = 1_000.0), re("new", along = 2_000.0)), 0.0, NavLanguage.ENGLISH, now, 30f) {
            it.event.identifier != "old"
        }
        assertEquals("new", w?.id)
    }

    @Test
    fun endOnlyWindowIsActiveUntilTheEnd() {
        val end = java.time.LocalDate.of(2027, 7, 1).atTime(6, 0).atZone(EventSchedule.ZONE).toInstant().toEpochMilli()
        val w = EventSchedule.windows(listOf("Ende: 01.07.2027 um 06:00"))
        assertEquals(listOf(TimeWindow(0L, end)), w)
        val e = RoadEvent("x", RoadEventType.ROADWORKS, "", "", emptyList(), 0.0, 0.0, false, false, windows = w)
        assertTrue(EventSchedule.activeAt(e, end - 1000))
        assertTrue(!EventSchedule.activeAt(e, end + 1000))
    }

    @Test
    fun beginAndEndPairByTimeOrderNotLineOrder() {
        val w = EventSchedule.windows(listOf("Ende: 02.07.2027 um 06:00", "Beginn: 01.07.2027 um 06:00"))
        assertEquals(1, w.size)
        assertTrue(w[0].startMs < w[0].endMs)
    }

    // ---- tracker: data age and early refresh

    private class FakeClient : AutobahnClient {
        var calls = 0
        val data = HashMap<Pair<String, RoadEventType>, List<RoadEvent>>()
        var offline = false
        override suspend fun fetch(road: String, type: RoadEventType): List<RoadEvent>? {
            calls++
            if (offline) return null
            return data[road to type] ?: emptyList()
        }
    }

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

    @After
    fun tearDown() = scope.cancel()

    private fun tracker() = RoadEventTracker(
        client, { true }, scope, intervalMs = 300_000L, clock = { time.now },
        pause = time::pause, pollMs = 100_000L, computeContext = Dispatchers.Unconfined,
    )

    private fun route(): Route {
        val shape = (0..100).map { RoutePoint(49.0 + it * 0.001, 11.0) }
        return Route(shape, listOf(Maneuver(1, "Go", null, null, listOf("A 93"), 11_000.0, 600.0, 0, 100)), 11_000.0, 600.0)
    }

    private fun roadworks(id: String) = RoadEvent(id, RoadEventType.ROADWORKS, id, "", emptyList(), 49.03, 11.0, false, false)

    @Test
    fun offlineDataIsNotSpokenAfter15MinutesAndNotShownAfter60() {
        client.data["A93" to RoadEventType.ROADWORKS] = listOf(roadworks("r"))
        val t = tracker()
        t.begin(route())
        assertNotNull(t.onProgress(0.0, NavLanguage.ENGLISH, 30f))
        client.offline = true
        time.now += 16 * 60_000L
        time.tick()
        assertNull(t.onProgress(0.0, NavLanguage.ENGLISH, 30f)) // still on the map, no voice
        assertEquals(listOf("r"), t.events.value.map { it.event.identifier })
        time.now += 50 * 60_000L
        time.tick()
        assertTrue(t.events.value.isEmpty())
    }

    @Test
    fun eventRemovedFromTheFeedIsDroppedBeforeItIsSpoken() {
        client.data["A93" to RoadEventType.ROADWORKS] = listOf(roadworks("r"))
        val t = tracker()
        t.begin(route())
        t.onProgress(-4_000.0, NavLanguage.ENGLISH, 30f) // 7 km ahead: out of voice range, but the position is known
        val callsBefore = client.calls
        client.data.clear() // the works finished, the feed no longer has them
        time.tick() // +100 s: data older than a minute and the event is near: asked again, long before the 5 min poll
        assertEquals(callsBefore + 3, client.calls)
        assertTrue(t.events.value.isEmpty())
    }
}
