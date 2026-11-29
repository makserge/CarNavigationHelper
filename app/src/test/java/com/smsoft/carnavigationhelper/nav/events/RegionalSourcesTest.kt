package com.smsoft.carnavigationhelper.nav.events

import com.smsoft.carnavigationhelper.nav.Maneuver
import com.smsoft.carnavigationhelper.nav.Route
import com.smsoft.carnavigationhelper.nav.RoutePoint
import kotlinx.coroutines.CancellableContinuation
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.suspendCancellableCoroutine
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.coroutines.resume

/** Source registry, selection by corridor, InfraNode parsing on the captured fixtures, failure isolation and dedup. */
class RegionalSourcesTest {
    private val now = RoadDataFixtures.berlin("2026-11-26T09:45:00+01:00[Europe/Berlin]")

    private fun route(startLat: Double, startLon: Double, roads: List<String> = emptyList(), dLat: Double = 0.001, dLon: Double = 0.0): Route {
        val shape = (0..100).map { RoutePoint(startLat + it * dLat, startLon + it * dLon) }
        val m = listOf(Maneuver(1, "Go", null, null, roads, 11_000.0, 600.0, 0, 100))
        return Route(shape, m, 11_000.0, 600.0)
    }

    private fun infra(client: InfraNodeClient = object : InfraNodeClient { override suspend fun cityRoadEvents(slug: String): String? = null }) = InfraNodeSource(client)

    // ---- selection by the area of the route -------------------------------------------------------------------

    @Test
    fun theSelectorPicksSourcesByCoverageOfTheWholeRouteNotOnlyTheStart() {
        val sources = listOf(AutobahnSource(NoAutobahn), infra())
        // Starts in the countryside west of Hamburg's box and drives east through Hamburg: InfraNode is picked
        val throughHamburg = Corridor.of(route(53.55, 9.3, listOf("A 7"), dLat = 0.0, dLon = 0.01))
        assertEquals(listOf("autobahn", "infranode"), SourceSelector.select(sources, throughHamburg).map { it.id })
        assertEquals("hamburg", InfraNodeSource(NoInfra).requestKey(throughHamburg))
        // The A93 near Regensburg touches no covered city: only the Autobahn source
        val regensburg = Corridor.of(route(49.0, 12.0, listOf("A 93")))
        assertEquals(listOf("autobahn"), SourceSelector.select(sources, regensburg).map { it.id })
        // A country road in the Alps: no source, nothing is requested
        val country = Corridor.of(route(47.6, 11.0, listOf("B 2")))
        assertTrue(SourceSelector.select(sources, country).isEmpty())
        // A route far outside Germany never reaches the German sources
        val spain = Corridor.of(route(40.0, -3.7, listOf("A 3")))
        assertTrue(SourceSelector.select(sources, spain).isEmpty())
    }

    @Test
    fun aRouteAcrossTwoCitiesAsksBothAndNoOther() {
        // Koeln (51.0, 6.95) to Dortmund (51.5, 7.45) region: a diagonal route
        val c = Corridor.of(route(50.9, 6.8, dLat = 0.007, dLon = 0.0065))
        val keys = InfraNodeSource(NoInfra).requestKey(c).split(',')
        assertTrue("koeln" in keys && "dortmund" in keys)
        assertFalse("hamburg" in keys)
    }

    @Test
    fun polygonCoverageUsesPointInPolygon() {
        val square = Coverage.Polygon(listOf(RoutePoint(50.0, 10.0), RoutePoint(50.0, 11.0), RoutePoint(51.0, 11.0), RoutePoint(51.0, 10.0)))
        assertTrue(square.intersects(Corridor.of(route(50.5, 10.5))))
        assertFalse(square.intersects(Corridor.of(route(52.0, 10.5))))
    }

    // ---- InfraNode on the captured fixtures -------------------------------------------------------------------

    private fun parse(city: String) = InfraNodeParser.parse(RoadDataFixtures.text("infranode/road_events_${city}_first3.json"), city, now)!!

    @Test
    fun hamburgEventsWithCoordinatesBecomePointEventsWithAttribution() {
        val p = parse("hamburg")
        assertEquals(3, p.events.size)
        val e = p.events[0]
        assertEquals(RoadEventType.ROADWORKS, e.type)
        assertEquals(InfraNodeSource.ID, e.sourceId)
        assertTrue(e.geometry.isEmpty())
        assertEquals(53.554173566269874, e.lat, 1e-9)
        assertTrue(e.attribution!!.startsWith("Freie und Hansestadt Hamburg, dl-de/by-2.0"))
        assertTrue(e.identifier.startsWith("infranode:hamburg:"))
        // "01.04.2020" to "31.12.2026": inside the window at the test time, the end counts to the end of that day
        assertTrue(EventSchedule.activeAt(e, now))
        assertFalse(EventSchedule.activeAt(e, RoadDataFixtures.berlin("2027-01-01T00:30:00+01:00[Europe/Berlin]")))
    }

    @Test
    fun berlinEventsWithoutCoordinatesAreSkippedAndCounted() {
        val p = parse("berlin")
        assertTrue(p.events.isEmpty())
        assertEquals(3, p.skippedNoCoordinates)
    }

    @Test
    fun koelnDuplicatesShareTheIdentifierAndTheIsoWindowIsRead() {
        val p = parse("koeln")
        assertEquals(3, p.events.size)
        assertEquals(2, p.events.map { it.identifier }.distinct().size)
        assertTrue(p.events[0].attribution!!.contains("dl-de/zero-2.0"))
        assertTrue(EventSchedule.activeAt(p.events[0], now))
    }

    @Test
    fun muenchenWorksOnParkingBaysAreLeftOut() {
        val p = parse("muenchen")
        assertEquals(1, p.skippedOffCarriageway) // "Parkbucht" only
        assertEquals(2, p.events.size)           // "GehwegFahrbahn" and the one without an area
    }

    @Test
    fun notCoveredAndDisabledEnvelopesMeanNoDataNotFailure() {
        for (f in listOf("nuernberg", "stuttgart")) {
            val p = InfraNodeParser.parse(RoadDataFixtures.text("infranode/road_events_$f.json"), f, now)
            assertNotNull(f, p)
            assertTrue(p!!.events.isEmpty())
        }
        assertEquals(null, InfraNodeParser.parse("<html>502</html>", "hamburg", now))
    }

    private fun body(vararg events: String) =
        """{"data":{"license_id":"dl_de_by_2_0","attribution":{"text":"Test City"},"payload":{"events":[${events.joinToString(",")}]}},"meta":{"source_status":"ok"}}"""

    @Test
    fun fullClosureLaneReductionPartialClosureAndExpiredWorks() {
        val p = InfraNodeParser.parse(
            body(
                """{"name":"A","content":"Leitungsbau, Vollsperrung für Kfz-Verkehr","start":"2026-11-01","end":"2026-12-31","lat":53.5,"lon":10.0}""",
                """{"name":"B","content":"Fahrbahn auf einen Fahrstreifen verengt","start":"2026-11-01","end":"2026-12-31","lat":53.5,"lon":10.01}""",
                """{"name":"C","content":"Halbseitige Sperrung","start":"2026-11-01","end":"2026-12-31","lat":53.5,"lon":10.02}""",
                """{"name":"D","content":"Vollsperrung","start":"2026-01-01","end":"2026-02-01","lat":53.5,"lon":10.03}""",
                """{"name":"E","content":"Baustelle","start":"2026-12-01","end":"2026-12-31","lat":53.5,"lon":10.04}""",
            ),
            "hamburg", now,
        )!!
        val byName = p.events.associateBy { it.title }
        assertEquals(1, p.skippedExpired)
        assertTrue(byName["A"]!!.blocked && byName["A"]!!.type == RoadEventType.CLOSURE && byName["A"]!!.impact == null)
        assertEquals(ImpactHint.LANE_REDUCED, byName["B"]!!.impact)
        assertEquals(ImpactHint.PARTIAL_CLOSURE, byName["C"]!!.impact)
        assertFalse(byName["C"]!!.blocked)
        assertFalse("D" in byName)
        // E starts next week: present in the list but not active now
        assertFalse(EventSchedule.activeAt(byName["E"]!!, now))
    }

    // ---- hub: failure isolation, per-source switch, cache age, dedup ------------------------------------------

    private class FakeSource(
        override val id: String,
        override val coverage: Coverage = Coverage.BBox(40.0, 0.0, 60.0, 20.0),
        override val pollIntervalMs: Long = 300_000L,
    ) : RoadDataSource {
        override val name = id
        override val attribution = "attr $id"
        override val maxAgeMs = 60 * 60_000L
        var events: List<RoadEvent> = emptyList()
        var failing = false
        var throwing = false
        var calls = 0
        override suspend fun fetch(corridor: Corridor, nowMs: Long): FetchResult {
            calls++
            if (throwing) throw IllegalStateException("boom")
            return if (failing) FetchResult(emptyList(), ok = false) else FetchResult(events, ok = true)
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
    private val time = FakeTime()
    private var off = emptySet<String>()

    @After
    fun tearDown() = scope.cancel()

    private fun tracker(vararg sources: RoadDataSource) = RoadEventTracker(
        sources.toList(), { true }, scope, sourceEnabled = { it !in off }, clock = { time.now }, pause = time::pause,
        pollMs = 100_000L, computeContext = Dispatchers.Unconfined,
    )

    private val hubRoute = route(49.0, 11.0)

    private fun ev(id: String, source: String, lat: Double, type: RoadEventType = RoadEventType.ROADWORKS, maxSpeed: Int? = null) =
        RoadEvent(id, type, id, "", emptyList(), lat, 11.0, false, false, sourceId = source, maxSpeedKmh = maxSpeed)

    @Test
    fun aFailingOrThrowingSourceNeverBreaksAnother() {
        val a = FakeSource("a").apply { events = listOf(ev("ea", "a", 49.02)); throwing = true }
        val b = FakeSource("b").apply { events = listOf(ev("eb", "b", 49.05)) }
        val t = tracker(a, b)
        t.begin(hubRoute)
        assertEquals(listOf("eb"), t.events.value.map { it.event.identifier })
        // a recovers at its retry time (30 s), b is not asked again before its interval
        a.throwing = false
        time.tick(); time.tick(); time.tick() // +300 s
        assertEquals(listOf("ea", "eb"), t.events.value.map { it.event.identifier })
        assertTrue(a.calls >= 2)
    }

    @Test
    fun aSourceKeepsItsLastEventsWhenItFailsLaterAndLosesThemAfterItsMaxAge() {
        val a = FakeSource("a").apply { events = listOf(ev("ea", "a", 49.02)) }
        val t = tracker(a)
        t.begin(hubRoute)
        a.failing = true
        time.now += 20 * 60_000L
        time.tick()
        assertEquals(listOf("ea"), t.events.value.map { it.event.identifier })
        time.now += 50 * 60_000L // 70 min since the last confirmation
        time.tick()
        assertTrue(t.events.value.isEmpty())
    }

    @Test
    fun aSwitchedOffSourceIsNotAskedAndItsEventsAreGone() {
        val a = FakeSource("a").apply { events = listOf(ev("ea", "a", 49.02)) }
        val b = FakeSource("b").apply { events = listOf(ev("eb", "b", 49.05)) }
        val t = tracker(a, b)
        t.begin(hubRoute)
        assertEquals(2, t.events.value.size)
        off = setOf("a")
        val before = a.calls
        time.tick()
        assertEquals(listOf("eb"), t.events.value.map { it.event.identifier })
        time.tick(); time.tick(); time.tick(); time.tick()
        assertEquals(before, a.calls)
        off = emptySet()
        time.tick()
        assertEquals(2, t.events.value.size)
    }

    @Test
    fun onlySourcesWhoseCoverageMeetsTheRouteAreAsked() {
        val near = FakeSource("near")
        val far = FakeSource("far", coverage = Coverage.BBox(53.0, 9.0, 54.0, 10.5))
        val t = tracker(near, far)
        t.begin(hubRoute)
        assertEquals(1, near.calls)
        assertEquals(0, far.calls)
        // a reroute into the far area selects it
        t.rerouted(route(53.5, 9.5))
        time.tick()
        assertTrue(far.calls >= 1)
    }

    @Test
    fun theSameEventFromTwoSourcesShowsOnceAndTheFirstSourceWins() {
        val a = FakeSource("a").apply { events = listOf(ev("ea", "a", 49.03, maxSpeed = null)) }
        val b = FakeSource("b").apply { events = listOf(ev("eb", "b", 49.0305, maxSpeed = 60), ev("far", "b", 49.07)) }
        val t = tracker(a, b)
        t.begin(hubRoute)
        val ids = t.events.value.map { it.event.identifier }
        assertEquals(listOf("ea", "far"), ids)
        assertEquals(60, t.events.value[0].event.maxSpeedKmh) // the missing figure comes from the duplicate
    }

    @Test
    fun dedupKeepsEventsOfOneSourceAndOfOtherTypes() {
        fun re(id: String, src: String, type: RoadEventType, at: Double) = RouteEvent(ev(id, src, 0.0, type), at, 0.0, at)
        val merged = EventDedup.merge(
            listOf(re("1", "a", RoadEventType.ROADWORKS, 100.0), re("2", "a", RoadEventType.ROADWORKS, 150.0), re("3", "b", RoadEventType.CLOSURE, 120.0), re("4", "b", RoadEventType.ROADWORKS, 5_000.0)),
        ) { if (it == "a") 0 else 1 }
        assertEquals(listOf("1", "3", "2", "4").sorted(), merged.map { it.event.identifier }.sorted()) // nothing is a duplicate
    }

    @Test
    fun dataAgeIsCarriedToThePlacedEvent() {
        val a = FakeSource("a").apply { events = listOf(ev("ea", "a", 49.02)) }
        val t = tracker(a)
        t.begin(hubRoute)
        assertEquals(0L, t.events.value[0].dataAgeMs)
        a.failing = true
        time.now += 20 * 60_000L
        time.tick()
        assertEquals(20 * 60_000L, t.events.value[0].dataAgeMs, 200_000.0)
    }

    private fun assertEquals(expected: Long, actual: Long, delta: Double) = assertEquals(expected.toDouble(), actual.toDouble(), delta)

    // ---- InfraNode source with a fake client -----------------------------------------------------------------

    @Test
    fun infraNodeAsksOnlyTheCitiesOfTheCorridorAndOneFailingCityKeepsTheOther() = runBlocking {
        val asked = ArrayList<String>()
        val client = object : InfraNodeClient {
            override suspend fun cityRoadEvents(slug: String): String? {
                asked += slug
                return when (slug) {
                    "koeln" -> RoadDataFixtures.text("infranode/road_events_koeln_first3.json")
                    else -> null // dortmund fails
                }
            }
        }
        val source = InfraNodeSource(client)
        val corridor = Corridor.of(route(50.9, 6.8, dLat = 0.007, dLon = 0.0065))
        val r = source.fetch(corridor, now)
        assertTrue(r.ok)
        assertTrue(asked.toSet() == setOf("koeln", "dortmund"))
        assertEquals(3, r.events.size)
        // a second round with koeln failing keeps its answer (marked not confirmed)
        val failing = InfraNodeSource(object : InfraNodeClient {
            var koelnAsked = false
            override suspend fun cityRoadEvents(slug: String): String? =
                if (slug == "koeln" && !koelnAsked) { koelnAsked = true; RoadDataFixtures.text("infranode/road_events_koeln_first3.json") } else null
        })
        failing.fetch(corridor, now)
        val again = failing.fetch(corridor, now + 60_000L)
        assertFalse(again.ok)
        assertEquals(3, again.events.size)
        assertEquals(2, again.staleIds.size) // 3 events, two distinct identifiers
    }

    private object NoAutobahn : AutobahnClient {
        override suspend fun fetch(road: String, type: RoadEventType): List<RoadEvent>? = null
    }

    @Test
    fun aCityPointClosureOffTheLineDoesNotBlockTheRoute() {
        fun ev(src: String) = RoadEvent("x", RoadEventType.CLOSURE, "t", "", emptyList(), 53.5, 10.0, blocked = true, future = false, displayType = "CLOSURE", sourceId = src)
        assertTrue(ClosureAvoidance.isFull(RouteEvent(ev("infranode"), 100.0, 5.0)))
        assertFalse(ClosureAvoidance.isFull(RouteEvent(ev("infranode"), 100.0, 35.0)))
        assertTrue(ClosureAvoidance.isFull(RouteEvent(ev("autobahn"), 100.0, 35.0)))
    }

    private object NoInfra : InfraNodeClient {
        override suspend fun cityRoadEvents(slug: String): String? = null
    }
}
