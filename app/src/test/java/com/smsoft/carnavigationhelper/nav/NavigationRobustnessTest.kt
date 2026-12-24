package com.smsoft.carnavigationhelper.nav

import com.smsoft.carnavigationhelper.nav.events.Avoid
import com.smsoft.carnavigationhelper.nav.events.ClosureStatus
import com.smsoft.carnavigationhelper.nav.events.Corridor
import com.smsoft.carnavigationhelper.nav.events.Coverage
import com.smsoft.carnavigationhelper.nav.events.DetourMemory
import com.smsoft.carnavigationhelper.nav.events.EventFilter
import com.smsoft.carnavigationhelper.nav.events.FetchResult
import com.smsoft.carnavigationhelper.nav.events.RoadDataSource
import com.smsoft.carnavigationhelper.nav.events.RoadEvent
import com.smsoft.carnavigationhelper.nav.events.RoadEventTracker
import com.smsoft.carnavigationhelper.nav.events.RoadEventType
import com.smsoft.carnavigationhelper.nav.events.RouteEvent
import com.smsoft.carnavigationhelper.trips.TripJournal
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Closures stay avoided, the driving direction is sent, lost GPS is noticed, a cut route comes back. */
class NavigationRobustnessTest {
    private class Call(val from: RoutePoint, val avoid: Avoid?, val heading: StartHeading?)

    private class Engine(val answer: (Call) -> RouteResult) : RoutingEngine {
        val calls = ArrayList<Call>()
        override suspend fun route(from: RoutePoint, to: RoutePoint, language: NavLanguage) = error("not used")
        override suspend fun route(from: RoutePoint, to: RoutePoint, language: NavLanguage, avoid: Avoid?, heading: StartHeading?): RouteResult =
            answer(Call(from, avoid, heading).also { calls += it })
    }

    private class Voice : Speaker {
        val spoken = java.util.concurrent.CopyOnWriteArrayList<String>()
        override fun speak(text: String, language: NavLanguage) { spoken += text }
        override fun stop() {}
        override fun isVoiceAvailable(language: NavLanguage) = true
        override fun release() {}
    }

    private class Locations(var last: LocationFix?) : LocationSource {
        val channel = Channel<LocationFix>(Channel.UNLIMITED)
        override suspend fun lastLocation() = last
        override fun updates() = channel.receiveAsFlow()
    }

    private class Events(val events: List<RoadEvent>) : RoadDataSource {
        override val id = "infranode"
        override val name = "t"
        override val attribution = "t"
        override val coverage: Coverage = Coverage.BBox(40.0, 0.0, 60.0, 20.0)
        override val pollIntervalMs = 300_000L
        override val maxAgeMs = 3_600_000L
        override suspend fun fetch(corridor: Corridor, nowMs: Long) = FetchResult(events, ok = true)
    }

    private class Memory : TripJournal {
        var text: String? = null
        override fun write(text: String) { this.text = text }
        override fun read() = text
        override fun clear() { text = null }
    }

    private val job = Job()
    private val scope = CoroutineScope(Dispatchers.Unconfined + job)
    private val voice = Voice()
    private val dest = RoutePoint(49.02, 11.0)

    @After
    fun tearDown() = scope.cancel()

    private fun north(lon: Double) = Route(
        (0..20).map { RoutePoint(49.0 + it * 0.001, lon) },
        listOf(
            Maneuver(1, "Drive north", "Drive north", null, emptyList(), 2220.0, 160.0, 0, 20),
            Maneuver(4, "Arrive", "You will arrive", null, emptyList(), 0.0, 0.0, 20, 20),
        ),
        2220.0, 160.0,
    )

    private fun closure(id: String, lat: Double, lon: Double = 11.0) =
        RoadEvent(id, RoadEventType.CLOSURE, "Vollsperrung", "", emptyList(), lat, lon, true, false, displayType = "CLOSURE", sourceId = "infranode")

    private fun fix(lat: Double, lon: Double, t: Long) = LocationFix(RoutePoint(lat, lon), 10f, t)

    private fun controller(
        engine: RoutingEngine, locations: LocationSource, events: List<RoadEvent> = emptyList(),
        store: ActiveTripStore? = null, gpsLostMs: Long = 60_000L,
    ) = NavigationController(
        engine, voice, locations, { NavLanguage.ENGLISH }, scope, maxFixAgeMs = Long.MAX_VALUE, now = { 0L },
        roadEvents = RoadEventTracker(listOf(Events(events)), { true }, scope, pause = { awaitCancellation() }, computeContext = Dispatchers.Unconfined),
        activeTrip = store, gpsLostMs = gpsLostMs,
    )

    private val NavigationController.lon get() = (state.value as NavigationState.Navigating).route.shape.first().lon

    private fun leaveTheRoute(l: Locations, lon: Double) {
        for (t in listOf(2_000L, 6_000L, 11_000L)) l.channel.trySend(fix(49.004, lon, t))
    }

    @Test
    fun aRerouteStillAvoidsTheClosure() {
        val engine = Engine { RouteResult.Ok(north(if (it.avoid == null) 11.0 else 11.02)) }
        val l = Locations(fix(49.0, 11.0, 0))
        val c = controller(engine, l, listOf(closure("a", 49.01)))
        c.start(dest)
        l.channel.trySend(fix(49.0002, 11.0, 1_000))
        assertEquals(11.02, c.lon, 1e-9)
        val before = engine.calls.size
        leaveTheRoute(l, 11.04)
        assertEquals(before + 1, engine.calls.size)
        assertNotNull(engine.calls.last().avoid)
        assertEquals(11.02, c.lon, 1e-9)
        // the same trip calculated again (EV replan) keeps it, a new trip does not
        c.startLeg(dest, keepDetours = true)
        assertNotNull(engine.calls.last().avoid)
        assertEquals(11.02, c.lon, 1e-9)
        val start = engine.calls.size
        c.start(dest)
        assertNull(engine.calls[start].avoid)
    }

    @Test
    fun aSecondClosureIsAvoidedTogetherWithTheFirst() {
        val engine = Engine {
            val n = it.avoid?.polygons?.size ?: 0
            RouteResult.Ok(north(11.0 + n * 0.02))
        }
        val l = Locations(fix(49.0, 11.0, 0))
        val c = controller(engine, l, listOf(closure("a", 49.01), closure("b", 49.01, 11.02)))
        c.start(dest)
        l.channel.trySend(fix(49.0002, 11.0, 1_000))
        assertEquals(11.02, c.lon, 1e-9)
        l.channel.trySend(fix(49.0003, 11.02, 2_000))
        assertEquals(2, engine.calls.last().avoid!!.polygons.size)
        assertEquals(11.04, c.lon, 1e-9)
    }

    @Test
    fun withoutAnyWayAroundTheRerouteGoesThroughAndSaysSo() {
        var blocked = false
        val engine = Engine { if (it.avoid == null) RouteResult.Ok(north(11.0)) else if (blocked) RouteResult.NoRoute else RouteResult.Ok(north(11.02)) }
        val l = Locations(fix(49.0, 11.0, 0))
        val c = controller(engine, l, listOf(closure("a", 49.01)))
        c.start(dest)
        l.channel.trySend(fix(49.0002, 11.0, 1_000))
        blocked = true
        leaveTheRoute(l, 11.04)
        assertEquals(11.0, c.lon, 1e-9)
        l.channel.trySend(fix(49.004, 11.0, 12_000))
        assertEquals(ClosureStatus.NO_ALTERNATIVE, c.events.value.single { it.event.identifier == "a" }.closureStatus)
    }

    @Test
    fun manyClosuresStayInsideTheLimitsOfTheEngine() {
        val shape = (0..400).map { RoutePoint(49.0 + it * 0.001, 11.0) }
        val m = DetourMemory()
        for (i in 0 until 10) m.add(shape, RouteEvent(closure("c$i", 49.0), i * 4_000.0 + 200, 0.0, i * 4_000.0 + 3_200))
        val a = m.avoid()!!
        val meters = a.polygons.sumOf { r -> r.zipWithNext { p, q -> p.distanceTo(q) }.sum() }
        assertTrue(a.polygons.isNotEmpty() && meters <= 10_000 && a.polygons.sumOf { it.size } <= 100)
        assertTrue(a.locations.size in 1..50)
        assertTrue(EventFilter.project(listOf(closure("x", 49.1)), shape).isNotEmpty())
    }

    @Test
    fun theHeadingIsSentOnlyWhileDriving() {
        val p = RoutePoint(49.0, 11.0)
        assertNull(StartHeading.of(LocationFix(p, 10f, 0, 37f, null)))
        assertNull(StartHeading.of(LocationFix(p, null, 0, 37f, 90f)))
        assertNull(StartHeading.of(LocationFix(p, 1f, 0, 37f, 90f)))
        assertEquals(StartHeading(0, 60, 37), StartHeading.of(LocationFix(p, 10f, 0, 37f, 359.8f)))
        val h = StartHeading.of(LocationFix(p, 10f, 0, 500f, 90f))
        val from = Json.parseToJsonElement(ValhallaRouteParser.requestJson(p, dest, NavLanguage.ENGLISH, heading = h)).jsonObject["locations"]!!.jsonArray
        assertEquals("90", from[0].jsonObject["heading"].toString())
        assertEquals("60", from[0].jsonObject["radius"].toString())
        assertFalse("heading" in from[1].jsonObject)
    }

    @Test
    fun startAndRerouteCarryTheHeadingAndFallBackWithoutIt() {
        val engine = Engine { if (it.heading != null) RouteResult.NoRoute else RouteResult.Ok(north(11.0)) }
        val l = Locations(fix(49.0, 11.0, 0).copy(bearingDeg = 180f))
        val c = controller(engine, l)
        c.start(dest)
        assertEquals(listOf(180, null), engine.calls.map { it.heading?.degrees })
        assertTrue(c.state.value is NavigationState.Navigating)
        for (t in listOf(2_000L, 6_000L, 11_000L)) l.channel.trySend(fix(49.004, 11.04, t).copy(bearingDeg = 90f))
        assertEquals(listOf(90, null), engine.calls.drop(2).map { it.heading?.degrees })
    }

    @Test
    fun lostGpsIsShownAndSpokenOnceUntilAPositionComes() = runBlocking {
        val l = Locations(fix(49.0, 11.0, 0))
        val c = controller(Engine { RouteResult.Ok(north(11.0)) }, l, gpsLostMs = 300)
        c.start(dest)
        l.channel.trySend(fix(49.001, 11.0, 1_000).copy(accuracyM = 37f))
        assertFalse(c.gpsLost.value)
        assertEquals(10f, c.speedMps.value)
        withTimeout(5_000) { c.gpsLost.first { it } }
        kotlinx.coroutines.delay(100)
        assertNull(c.speedMps.value)
        assertNull(c.limitKmh.value)
        assertNull(c.lastFix.value!!.speedMps)
        l.channel.trySend(fix(49.002, 11.0, 2_000))
        assertFalse(c.gpsLost.value)
        assertEquals(10f, c.speedMps.value)
        withTimeout(5_000) { c.gpsLost.first { it } }
        kotlinx.coroutines.delay(100)
        assertEquals(1, voice.spoken.count { it == "GPS signal lost." })
        c.stop()
        assertFalse(c.gpsLost.value)
    }

    @Test
    fun aRouteIsKeptUntilItEndsAndComesBack() {
        val memory = Memory()
        val store = ActiveTripStore(memory) { 1_000_000L }
        val l = Locations(fix(49.0, 11.0, 0))
        val engine = Engine { RouteResult.Ok(north(11.0)) }
        val c = controller(engine, l, store = store)
        c.start(dest)
        assertTrue(c.byOwner.value)
        val saved = store.load()!!
        assertEquals(dest, saved.destination)
        // another process
        val d = controller(engine, l, store = store)
        d.resume(saved)
        assertTrue(d.state.value is NavigationState.Navigating)
        assertFalse("a restored trip is no request of the owner", d.byOwner.value)
        assertNotNull(memory.text)
        d.stop()
        assertNull(memory.text)
        // arrival ends it too
        c.start(dest)
        assertNotNull(memory.text)
        l.channel.trySend(fix(49.0199, 11.0, 1_000))
        assertEquals(NavigationState.Arrived, c.state.value)
        assertNull(memory.text)
    }

    @Test
    fun anOldRouteIsDroppedQuietly() {
        val memory = Memory()
        val store = ActiveTripStore(memory) { 0L } // the clock of the box is not set
        val engine = Engine { RouteResult.Ok(north(11.0)) }
        val day = 86_400_000L
        val saved = SavedTrip(dest.lat, dest.lon, savedAtMs = 100 * day)
        val c = controller(engine, Locations(fix(49.0, 11.0, 103 * day)), store = store)
        c.resume(saved)
        assertEquals(NavigationState.Idle, c.state.value)
        assertEquals(0, engine.calls.size)
        assertNull(memory.text)
    }
}
