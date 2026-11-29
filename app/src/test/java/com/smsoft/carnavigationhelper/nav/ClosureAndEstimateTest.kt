package com.smsoft.carnavigationhelper.nav

import com.smsoft.carnavigationhelper.nav.events.Avoid
import com.smsoft.carnavigationhelper.nav.events.ClosureAvoidance
import com.smsoft.carnavigationhelper.nav.events.ClosureStatus
import com.smsoft.carnavigationhelper.nav.events.Coverage
import com.smsoft.carnavigationhelper.nav.events.Corridor
import com.smsoft.carnavigationhelper.nav.events.FetchResult
import com.smsoft.carnavigationhelper.nav.events.ImpactHint
import com.smsoft.carnavigationhelper.nav.events.RoadDataSource
import com.smsoft.carnavigationhelper.nav.events.RoadEvent
import com.smsoft.carnavigationhelper.nav.events.RoadEventTracker
import com.smsoft.carnavigationhelper.nav.events.RoadEventType
import com.smsoft.carnavigationhelper.nav.events.RouteEvent
import com.smsoft.carnavigationhelper.nav.events.TimeWindow
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.receiveAsFlow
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

/** Estimates by event type, old data, expired windows, and the full-closure re-route (detection, request, controller). */
class ClosureAndEstimateTest {
    private val total = 20_000.0
    private val now = 10_000_000_000L
    private val flat = listOf(SpeedLimitSegment(0.0, total, null, 111))

    private fun event(
        id: String = "x", type: RoadEventType = RoadEventType.ROADWORKS, impact: ImpactHint? = null, blocked: Boolean = false,
        displayType: String = "", windows: List<TimeWindow> = emptyList(), delay: Int? = null,
    ) = RoadEvent(
        id, type, id, "", emptyList(), 0.0, 0.0, blocked, false, displayType = displayType, windows = windows,
        delayMinutes = delay, impact = impact, sourceId = "infranode",
    )

    private fun placed(e: RoadEvent, at: Double, to: Double = at, age: Long = 0L) = RouteEvent(e, at, 0.0, to, dataAgeMs = age)
    private fun eta() = EtaEstimator(total, 1_000.0, flat)

    // ---- ETA ----------------------------------------------------------------------------------------------------

    @Test
    fun laneReductionAndPartialClosureAddASmallCappedEstimateAndMarkIt() {
        val e = eta()
        val lane = e.estimate(0.0, 1_000.0, listOf(placed(event(impact = ImpactHint.LANE_REDUCED), 5_000.0)), now)
        assertEquals(1_000.0 + EtaEstimator.LANE_ESTIMATE_SECONDS, lane.seconds, 1e-6)
        assertTrue(lane.estimated)
        val partial = e.estimate(0.0, 1_000.0, listOf(placed(event(type = RoadEventType.CLOSURE, impact = ImpactHint.PARTIAL_CLOSURE, displayType = "CLOSURE_PARTIAL"), 5_000.0)), now)
        assertEquals(1_000.0 + EtaEstimator.PARTIAL_CLOSURE_ESTIMATE_SECONDS, partial.seconds, 1e-6)
        assertTrue(partial.seconds - 1_000.0 > lane.seconds - 1_000.0)
        // twenty events: capped
        val many = (1..20).map { placed(event(id = "e$it", impact = ImpactHint.PARTIAL_CLOSURE), it * 100.0) }
        val capped = e.estimate(0.0, 1_000.0, many, now)
        assertEquals(1_000.0 + EtaEstimator.ESTIMATE_CAP_SECONDS, capped.seconds, 1e-6)
        assertEquals(EtaEstimator.ESTIMATE_CAP_SECONDS, capped.estimateSeconds, 1e-6)
    }

    @Test
    fun noHintMeansNoEstimateAndNoMark() {
        val r = eta().estimate(0.0, 1_000.0, listOf(placed(event(), 5_000.0)), now)
        assertEquals(1_000.0, r.seconds, 1e-6)
        assertFalse(r.estimated)
    }

    @Test
    fun aFigureBeatsTheEstimateAndEventsBehindTheCarOrOutsideTheirWindowAreIgnored() {
        val e = eta()
        // a delay figure: the jam path is used, not the estimate
        val jam = e.estimate(0.0, 1_000.0, listOf(placed(event(type = RoadEventType.WARNING, impact = ImpactHint.LANE_REDUCED, delay = 5), 5_000.0, 6_000.0)), now)
        assertFalse(jam.estimated)
        assertEquals(1_000.0 + 300.0, jam.seconds, 1.0)
        // behind the car
        assertFalse(e.estimate(8_000.0, 500.0, listOf(placed(event(impact = ImpactHint.LANE_REDUCED), 5_000.0)), now).estimated)
        // window ended an hour ago / starts tomorrow
        val past = event(impact = ImpactHint.LANE_REDUCED, windows = listOf(TimeWindow(now - 7_200_000L, now - 3_600_000L)))
        val future = event(impact = ImpactHint.LANE_REDUCED, windows = listOf(TimeWindow(now + 86_400_000L, now + 90_000_000L)))
        assertFalse(e.estimate(0.0, 1_000.0, listOf(placed(past, 5_000.0), placed(future, 6_000.0)), now).estimated)
        val open = event(impact = ImpactHint.LANE_REDUCED, windows = listOf(TimeWindow(now - 3_600_000L, now + 3_600_000L)))
        assertTrue(e.estimate(0.0, 1_000.0, listOf(placed(open, 5_000.0)), now).estimated)
    }

    @Test
    fun oldDataCountsLess() {
        assertEquals(1.0, EtaEstimator.ageWeight(10 * 60_000L), 1e-9)
        assertEquals(0.75, EtaEstimator.ageWeight(37 * 60_000L + 30_000L), 1e-9)
        assertEquals(0.5, EtaEstimator.ageWeight(3 * 3_600_000L), 1e-9)
        val e = eta()
        val fresh = e.estimate(0.0, 1_000.0, listOf(placed(event(impact = ImpactHint.PARTIAL_CLOSURE), 5_000.0)), now).seconds - 1_000.0
        val old = e.estimate(0.0, 1_000.0, listOf(placed(event(impact = ImpactHint.PARTIAL_CLOSURE), 5_000.0, age = 2 * 3_600_000L)), now).seconds - 1_000.0
        assertEquals(fresh / 2, old, 1e-6)
        // a jam delay from old data is also weighted
        val jamFresh = e.estimate(0.0, 1_000.0, listOf(placed(event(type = RoadEventType.WARNING, delay = 10), 2_000.0, 3_000.0)), now).seconds - 1_000.0
        val jamOld = e.estimate(0.0, 1_000.0, listOf(placed(event(type = RoadEventType.WARNING, delay = 10), 2_000.0, 3_000.0, age = 2 * 3_600_000L)), now).seconds - 1_000.0
        assertEquals(jamFresh / 2, jamOld, 1e-6)
    }

    // ---- closure detection and what to avoid ---------------------------------------------------------------------

    private val shape = (0..200).map { RoutePoint(49.0 + it * 0.0005, 11.0) } // 11.1 km north

    private fun closure(from: Double, to: Double = from, id: String = "c", blocked: Boolean = true) =
        RouteEvent(event(id = id, type = RoadEventType.CLOSURE, blocked = blocked, displayType = if (blocked) "CLOSURE" else "CLOSURE_PARTIAL"), from, 0.0, to)

    @Test
    fun onlyAnActiveFullClosureAheadIsFound() {
        val full = closure(3_000.0, 4_000.0)
        assertEquals(full, ClosureAvoidance.nextFull(listOf(placed(event(), 1_000.0), full), 0.0, now))
        assertNull(ClosureAvoidance.nextFull(listOf(closure(3_000.0, blocked = false)), 0.0, now))
        assertNull(ClosureAvoidance.nextFull(listOf(full), 5_000.0, now)) // behind the car
        val expired = RouteEvent(event(id = "c", type = RoadEventType.CLOSURE, blocked = true, displayType = "CLOSURE", windows = listOf(TimeWindow(now - 7_200_000L, now - 3_600_000L))), 3_000.0, 0.0, 4_000.0)
        assertNull(ClosureAvoidance.nextFull(listOf(expired), 0.0, now))
        assertTrue(ClosureAvoidance.canAvoid(full, 0.0))
        assertFalse(ClosureAvoidance.canAvoid(full, 2_900.0))
    }

    @Test
    fun aShortClosureGivesOneClosedThinPolygonAlongTheRoute() {
        val avoid = ClosureAvoidance.avoidFor(shape, closure(3_000.0, 3_500.0))
        assertEquals(1, avoid.polygons.size)
        assertTrue(avoid.locations.isEmpty())
        val ring = avoid.polygons[0]
        assertEquals(ring.first(), ring.last())
        // the strip covers the closure plus margins, about 50 m wide
        val lats = ring.map { it.lat }
        assertEquals(49.0 + (3_000.0 - ClosureAvoidance.MARGIN_METERS) / 111_195.0, lats.min(), 0.0002)
        assertEquals(49.0 + (3_500.0 + ClosureAvoidance.MARGIN_METERS) / 111_195.0, lats.max(), 0.0002)
        val widthM = (ring.maxOf { it.lon } - ring.minOf { it.lon }) * 111_195.0 * Math.cos(Math.toRadians(49.0))
        assertEquals(2 * ClosureAvoidance.HALF_WIDTH_METERS, widthM, 2.0)
    }

    @Test
    fun aPointClosureAndALongClosureAreHandled() {
        val point = ClosureAvoidance.avoidFor(shape, closure(5_000.0))
        assertEquals(1, point.polygons.size)
        val long = ClosureAvoidance.avoidFor(shape, closure(1_000.0, 9_000.0))
        assertTrue(long.polygons.isEmpty())
        assertTrue(long.locations.size in 10..ClosureAvoidance.MAX_LOCATIONS + 1)
        assertTrue(long.locations.all { it.lon == 11.0 })
    }

    @Test
    fun theRoutingRequestCarriesExcludePolygonsOrLocations() {
        val a = RoutePoint(49.0, 11.0)
        val b = RoutePoint(49.1, 11.0)
        val plain = Json.parseToJsonElement(ValhallaRouteParser.requestJson(a, b, NavLanguage.ENGLISH)).jsonObject
        assertFalse("exclude_polygons" in plain)
        val polyReq = Json.parseToJsonElement(ValhallaRouteParser.requestJson(a, b, NavLanguage.ENGLISH, ClosureAvoidance.avoidFor(shape, closure(3_000.0, 3_500.0)))).jsonObject
        val ring = polyReq["exclude_polygons"]!!.jsonArray[0].jsonArray
        // [lon, lat] order, closed ring
        assertEquals(11.0, ring[0].jsonArray[0].toString().toDouble(), 0.001)
        assertEquals(ring.first(), ring.last())
        val locReq = Json.parseToJsonElement(ValhallaRouteParser.requestJson(a, b, NavLanguage.ENGLISH, ClosureAvoidance.avoidFor(shape, closure(1_000.0, 9_000.0)))).jsonObject
        assertTrue(locReq["exclude_locations"]!!.jsonArray.size >= 10)
        assertEquals("auto", locReq["costing"].toString().trim('"'))
    }

    // ---- controller: reroute around a full closure ---------------------------------------------------------------

    private class Engine(val first: Route, val second: RouteResult) : RoutingEngine {
        var avoidCalls = 0
        override suspend fun route(from: RoutePoint, to: RoutePoint, language: NavLanguage) = RouteResult.Ok(first)
        override suspend fun route(from: RoutePoint, to: RoutePoint, language: NavLanguage, avoid: Avoid): RouteResult {
            avoidCalls++
            return second
        }
    }

    private class OneEventSource(val events: List<RoadEvent>) : RoadDataSource {
        override val id = "infranode"
        override val name = "t"
        override val attribution = "t"
        override val coverage: Coverage = Coverage.BBox(40.0, 0.0, 60.0, 20.0)
        override val pollIntervalMs = 300_000L
        override val maxAgeMs = 3_600_000L
        override suspend fun fetch(corridor: Corridor, nowMs: Long) = FetchResult(events, ok = true)
    }

    private class FakeSpeaker : Speaker {
        override fun speak(text: String, language: NavLanguage) {}
        override fun stop() {}
        override fun isVoiceAvailable(language: NavLanguage) = true
        override fun release() {}
    }

    private class FakeLocations(private val last: LocationFix?) : LocationSource {
        val channel = Channel<LocationFix>(Channel.UNLIMITED)
        override suspend fun lastLocation() = last
        override fun updates(): Flow<LocationFix> = channel.receiveAsFlow()
    }

    private val job = Job()
    private val scope = CoroutineScope(Dispatchers.Unconfined + job)

    @After
    fun tearDown() = scope.cancel()

    private fun northRoute(lon: Double) = Route(
        (0..20).map { RoutePoint(49.0 + it * 0.001, lon) },
        listOf(
            Maneuver(1, "Drive north", "Drive north", null, emptyList(), 2220.0, 160.0, 0, 20),
            Maneuver(4, "Arrive", "You will arrive", null, emptyList(), 0.0, 0.0, 20, 20),
        ),
        2220.0, 160.0,
    )

    private fun run(second: RouteResult, closureLat: Double): Triple<Engine, NavigationController, RoadEventTracker> {
        val closureEvent = RoadEvent("cl", RoadEventType.CLOSURE, "Vollsperrung", "", emptyList(), closureLat, 11.0, true, false, displayType = "CLOSURE", sourceId = "infranode")
        val tracker = RoadEventTracker(listOf(OneEventSource(listOf(closureEvent))), { true }, scope, pause = { awaitCancellation() }, computeContext = Dispatchers.Unconfined)
        val engine = Engine(northRoute(11.0), second)
        val locations = FakeLocations(LocationFix(RoutePoint(49.0, 11.0), 10f, 0L))
        val c = NavigationController(engine, FakeSpeaker(), locations, { NavLanguage.ENGLISH }, scope, roadEvents = tracker, maxFixAgeMs = Long.MAX_VALUE, now = { 0L })
        c.start(RoutePoint(49.02, 11.0))
        locations.channel.trySend(LocationFix(RoutePoint(49.0002, 11.0), 10f, 1_000L))
        return Triple(engine, c, tracker)
    }

    @Test
    fun aFullClosureAheadStartsOneRerouteAndTheNewRouteLeavesIt() {
        val (engine, c, _) = run(RouteResult.Ok(northRoute(11.02)), closureLat = 49.010)
        assertEquals(1, engine.avoidCalls)
        val state = c.state.value as NavigationState.Navigating
        assertEquals(11.02, state.route.shape.first().lon, 1e-9)
        // the closure is no longer on the new route
        assertTrue(c.events.value.none { it.event.identifier == "cl" })
    }

    @Test
    fun withoutAWayAroundTheRouteStaysAndTheEventSaysSo() {
        val (engine, c, _) = run(RouteResult.Failed("no"), closureLat = 49.010)
        assertEquals(1, engine.avoidCalls)
        assertEquals(11.0, (c.state.value as NavigationState.Navigating).route.shape.first().lon, 1e-9)
        assertEquals(ClosureStatus.NO_ALTERNATIVE, c.events.value.single { it.event.identifier == "cl" }.closureStatus)
        // one attempt per closure, not one per fix
    }

    @Test
    fun anEngineThatReturnsTheSameRouteDoesNotCountAsAnAlternative() {
        val (engine, c, _) = run(RouteResult.Ok(northRoute(11.0)), closureLat = 49.010)
        assertEquals(1, engine.avoidCalls)
        assertEquals(ClosureStatus.NO_ALTERNATIVE, c.events.value.single { it.event.identifier == "cl" }.closureStatus)
    }

    @Test
    fun aClosureRightAheadIsOnlyWarnedAbout() {
        val (engine, c, _) = run(RouteResult.Ok(northRoute(11.02)), closureLat = 49.0005)
        assertEquals(0, engine.avoidCalls)
        assertNotNull(c.events.value.single { it.event.identifier == "cl" }.closureStatus)
        assertEquals(ClosureStatus.WARNING_ONLY, c.events.value.single { it.event.identifier == "cl" }.closureStatus)
    }

    @Test
    fun theDefaultEngineCannotAvoidAndSaysSoInsteadOfReturningTheSameRoute() {
        val engine = object : RoutingEngine {
            override suspend fun route(from: RoutePoint, to: RoutePoint, language: NavLanguage) = RouteResult.Ok(northRoute(11.0))
        }
        val r = kotlinx.coroutines.runBlocking { engine.route(RoutePoint(49.0, 11.0), RoutePoint(49.1, 11.0), NavLanguage.ENGLISH, Avoid(emptyList(), emptyList())) }
        assertTrue(r is RouteResult.Failed)
    }
}
