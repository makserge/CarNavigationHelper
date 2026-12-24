package com.smsoft.carnavigationhelper.nav

import com.smsoft.carnavigationhelper.nav.events.AutobahnClient
import com.smsoft.carnavigationhelper.nav.events.RoadEvent
import com.smsoft.carnavigationhelper.nav.events.RoadEventTracker
import com.smsoft.carnavigationhelper.nav.events.RoadEventType
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class NavigationControllerTest {

    private class FakeEngine(vararg results: RouteResult) : RoutingEngine {
        val queue = ArrayDeque(results.toList())
        val calls = ArrayList<Triple<RoutePoint, RoutePoint, NavLanguage>>()
        override suspend fun route(from: RoutePoint, to: RoutePoint, language: NavLanguage): RouteResult {
            calls += Triple(from, to, language)
            return if (queue.size > 1) queue.removeFirst() else queue.first()
        }
    }

    private class FakeSpeaker : Speaker {
        val spoken = ArrayList<String>()
        var stops = 0
        val priorities = ArrayList<PromptPriority>()
        // A prompt plays or waits / the last one ended this long ago (the INFO gate reads them)
        var busy = false
        var sinceEnd: Long? = null
        override fun isBusy() = busy
        override fun msSinceSpeechEnd() = sinceEnd
        override fun speak(text: String, language: NavLanguage, priority: PromptPriority, key: String?, validForMs: Long?) {
            spoken += text
            priorities += priority
        }
        // Every text handed to prepare (rendered ahead, no sound)
        val prepared = ArrayList<String>()
        override fun speak(text: String, language: NavLanguage) { spoken += text }
        override fun prepare(texts: List<String>, language: NavLanguage) { prepared += texts }
        override fun stop() { stops++ }
        override fun isVoiceAvailable(language: NavLanguage) = true
        override fun release() {}
    }

    private class FakeLocations(private val last: LocationFix?) : LocationSource {
        val channel = Channel<LocationFix>(Channel.UNLIMITED)
        var updatesFlow: Flow<LocationFix> = channel.receiveAsFlow()
        override suspend fun lastLocation() = last
        override fun updates() = updatesFlow
    }

    private val job = Job()
    private val scope = CoroutineScope(Dispatchers.Unconfined + job)
    private val speaker = FakeSpeaker()

    @After
    fun tearDown() {
        scope.cancel()
    }

    /** A straight route north from [startLat], 21 points 111 m apart: depart, a left turn at point 10, arrive. */
    private fun route(startLat: Double = 49.0, lon: Double = 11.0): Route {
        val shape = (0..20).map { RoutePoint(startLat + it * 0.001, lon) }
        val maneuvers = listOf(
            Maneuver(1, "Drive north", "Drive north", null, emptyList(), 1110.0, 80.0, 0, 10),
            Maneuver(15, "Turn left", "Turn left onto Main Street", "Continue on Main Street", emptyList(), 1110.0, 80.0, 10, 20),
            Maneuver(4, "Arrive", "You will arrive", null, emptyList(), 0.0, 0.0, 20, 20),
        )
        return Route(shape, maneuvers, 2220.0, 160.0)
    }

    private fun fix(lat: Double, lon: Double = 11.0, timeMs: Long = 0L, speed: Float? = 10f) =
        LocationFix(RoutePoint(lat, lon), speed, timeMs)

    private fun controller(
        engine: RoutingEngine,
        locations: LocationSource,
        language: NavLanguage = NavLanguage.GERMAN,
        locationWaitMs: Long = 15_000L,
    ) = NavigationController(
        engine, speaker, locations, { language }, scope, locationWaitMs, rerouteRetryMs = 10_000L,
        maxFixAgeMs = Long.MAX_VALUE,
    )

    private val destination = RoutePoint(49.02, 11.0)

    @Test
    fun limitKmhFollowsTheProgressOnceTheLimitsAreLoaded() {
        val engine = FakeEngine(RouteResult.Ok(route()))
        val locations = FakeLocations(fix(49.0))
        val provider = object : SpeedLimitProvider {
            override suspend fun speedLimits(route: Route) =
                listOf(SpeedLimitSegment(0.0, 1000.0, 50), SpeedLimitSegment(1000.0, 2300.0, 100))
        }
        val c = NavigationController(
            engine, speaker, locations, { NavLanguage.GERMAN }, scope, 15_000L, rerouteRetryMs = 10_000L,
            maxFixAgeMs = Long.MAX_VALUE, speedLimits = provider,
        )
        c.start(destination)
        assertEquals(null, c.limitKmh.value)
        locations.channel.trySend(fix(49.004, timeMs = 1000))
        assertEquals(50, c.limitKmh.value)
        locations.channel.trySend(fix(49.012, timeMs = 2000))
        assertEquals(100, c.limitKmh.value)
        c.stop()
        assertEquals(null, c.limitKmh.value)
    }

    @Test
    fun limitStaysNullWithoutLimitData() {
        val engine = FakeEngine(RouteResult.Ok(route()))
        val locations = FakeLocations(fix(49.0))
        val c = controller(engine, locations)
        c.start(destination)
        locations.channel.trySend(fix(49.004, timeMs = 1000))
        assertEquals(null, c.limitKmh.value)
    }

    @Test
    fun startRoutesWithSavedLanguageAndFollowsLocations() {
        val engine = FakeEngine(RouteResult.Ok(route()))
        val locations = FakeLocations(fix(49.0))
        val c = controller(engine, locations)

        c.start(destination)

        assertEquals(1, engine.calls.size)
        assertEquals(RoutePoint(49.0, 11.0), engine.calls[0].first)
        assertEquals(destination, engine.calls[0].second)
        assertEquals(NavLanguage.GERMAN, engine.calls[0].third)
        assertTrue(c.state.value is NavigationState.Navigating)

        // 222 m before the turn: the far prompt is spoken, with the turn as next maneuver
        locations.channel.trySend(fix(49.008, timeMs = 1000))
        val s = c.state.value as NavigationState.Navigating
        assertEquals("Turn left", s.maneuver?.instruction)
        assertEquals(222.0, s.nav.distanceToManeuverMeters, 3.0)
        assertEquals(1, speaker.spoken.size)
        assertTrue(speaker.spoken[0].contains("Turn left"))
    }

    @Test
    fun staleLastLocationIsNotTheRouteOrigin() {
        val engine = FakeEngine(RouteResult.Ok(route()))
        // the last known fix is an hour old: the first fresh update is the origin
        val locations = FakeLocations(fix(50.5, timeMs = 1_000L))
        val c = NavigationController(
            engine, speaker, locations, { NavLanguage.GERMAN }, scope, 15_000L, rerouteRetryMs = 10_000L,
            now = { 3_600_000L },
        )
        locations.channel.trySend(fix(49.0, timeMs = 3_599_000L))
        c.start(destination)
        assertEquals(RoutePoint(49.0, 11.0), engine.calls[0].first)
    }

    @Test
    fun freshnessRules() {
        val now = 100_000L
        assertTrue(FixFreshness.isFresh(LocationFix(RoutePoint(1.0, 1.0), null, now - 10_000, 20f), now))
        assertTrue(!FixFreshness.isFresh(LocationFix(RoutePoint(1.0, 1.0), null, now - 31_000, 20f), now))
        assertTrue(!FixFreshness.isFresh(LocationFix(RoutePoint(1.0, 1.0), null, now - 1_000, 500f), now))
        assertTrue(FixFreshness.isFresh(LocationFix(RoutePoint(1.0, 1.0), null, now - 1_000, null), now))
    }

    @Test
    fun routeBuiltOnlyOnceWhileOnRoute() {
        val engine = FakeEngine(RouteResult.Ok(route()))
        val locations = FakeLocations(fix(49.0))
        val c = controller(engine, locations)
        c.start(destination)
        for (i in 1..5) locations.channel.trySend(fix(49.0 + i * 0.001, timeMs = i * 1000L))
        assertEquals(1, engine.calls.size)
    }

    @Test
    fun reroutesWhenOffRoute() {
        val second = route(startLat = 49.0, lon = 11.01)
        val engine = FakeEngine(RouteResult.Ok(route()), RouteResult.Ok(second))
        val locations = FakeLocations(fix(49.0))
        val c = controller(engine, locations)
        c.start(destination)

        // 730 m beside the route: three updates and 8 s are needed
        locations.channel.trySend(fix(49.005, lon = 11.01, timeMs = 1000))
        locations.channel.trySend(fix(49.005, lon = 11.01, timeMs = 5000))
        assertEquals(1, engine.calls.size)
        locations.channel.trySend(fix(49.005, lon = 11.01, timeMs = 10_000))

        assertEquals(2, engine.calls.size)
        assertEquals(RoutePoint(49.005, 11.01), engine.calls[1].first)
        val s = c.state.value as NavigationState.Navigating
        assertEquals(second, s.route)
    }

    @Test
    fun failedRerouteKeepsRouteAndRetriesLater() {
        val first = route()
        val engine = FakeEngine(RouteResult.Ok(first), RouteResult.NoRoute)
        val locations = FakeLocations(fix(49.0))
        val c = controller(engine, locations)
        c.start(destination)
        for (t in listOf(1000L, 5000L, 10_000L)) locations.channel.trySend(fix(49.005, lon = 11.01, timeMs = t))
        assertEquals(2, engine.calls.size)
        // within the retry wait: no new request
        locations.channel.trySend(fix(49.005, lon = 11.01, timeMs = 12_000))
        assertEquals(2, engine.calls.size)
        locations.channel.trySend(fix(49.005, lon = 11.01, timeMs = 21_000))
        assertEquals(3, engine.calls.size)
        assertEquals(first, (c.state.value as NavigationState.Navigating).route)
    }

    @Test
    fun theArrivalSentenceIsRenderedAheadWithTheFirstManeuvers() {
        val engine = FakeEngine(RouteResult.Ok(route()))
        val locations = FakeLocations(fix(49.0))
        val c = controller(engine, locations, NavLanguage.ENGLISH)
        c.start(destination)
        // Before any fix of the drive: the sentence at the destination is known with the route
        assertTrue(speaker.prepared.toString(), speaker.prepared.contains(VoicePrompter.arrivalText(NavLanguage.ENGLISH)))
        assertTrue(speaker.prepared.toString(), speaker.prepared.contains("Turn left onto Main Street"))
        assertTrue(speaker.spoken.none { it == "You have arrived" })
        // What is spoken at the destination is exactly the text that was rendered ahead
        locations.channel.trySend(fix(49.0199, timeMs = 1000))
        assertEquals(listOf("You have arrived"), speaker.spoken.filter { it in speaker.prepared && it.startsWith("You have") })
        c.stop()
    }

    @Test
    fun arrivalSpeaksOnceAndStops() {
        val engine = FakeEngine(RouteResult.Ok(route()))
        val locations = FakeLocations(fix(49.0))
        val c = controller(engine, locations, NavLanguage.ENGLISH)
        c.start(destination)

        locations.channel.trySend(fix(49.0199, timeMs = 1000))

        assertEquals(NavigationState.Arrived, c.state.value)
        assertEquals(1, speaker.spoken.count { it == "You have arrived" })
        // later updates change nothing
        locations.channel.trySend(fix(49.0, timeMs = 2000))
        assertEquals(NavigationState.Arrived, c.state.value)
    }

    @Test
    fun noTilesIsAnError() {
        val c = controller(FakeEngine(RouteResult.NoTiles), FakeLocations(fix(49.0)))
        c.start(destination)
        assertEquals(NavigationState.Error(NavError.NO_TILES), c.state.value)
    }

    @Test
    fun noRouteAndFailedAreErrors() {
        val c = controller(FakeEngine(RouteResult.NoRoute), FakeLocations(fix(49.0)))
        c.start(destination)
        assertEquals(NavigationState.Error(NavError.NO_ROUTE), c.state.value)

        val d = controller(FakeEngine(RouteResult.Failed("boom")), FakeLocations(fix(49.0)))
        d.start(destination)
        assertEquals(NavigationState.Error(NavError.FAILED, "boom"), d.state.value)
    }

    @Test
    fun noLocationIsAnErrorAfterTheWait() = runBlocking {
        val locations = FakeLocations(null)
        locations.updatesFlow = flow { awaitCancellation() }
        val engine = FakeEngine(RouteResult.Ok(route()))
        val c = NavigationController(
            engine, speaker, locations, { NavLanguage.GERMAN }, scope, locationWaitMs = 50L,
            maxFixAgeMs = Long.MAX_VALUE, firstFixWaitMs = 150L,
        )
        c.start(destination)
        withTimeout(5_000) { c.gpsLost.first { it } }
        assertEquals(NavigationState.Routing, c.state.value)
        withTimeout(5_000) { c.state.first { it is NavigationState.Error } }
        assertEquals(false, c.gpsLost.value)
        assertEquals(NavigationState.Error(NavError.NO_LOCATION), c.state.value)
        assertEquals(0, engine.calls.size)
    }

    @Test
    fun stopReturnsToIdleAndIgnoresFurtherUpdates() {
        val locations = FakeLocations(fix(49.0))
        val c = controller(FakeEngine(RouteResult.Ok(route())), locations)
        c.start(destination)
        val stopsBefore = speaker.stops
        c.stop()
        assertEquals(NavigationState.Idle, c.state.value)
        assertTrue(speaker.stops > stopsBefore)
        locations.channel.trySend(fix(49.008, timeMs = 1000))
        assertEquals(NavigationState.Idle, c.state.value)
    }

    @Test
    fun startingAgainReplacesTheRunningNavigation() {
        val locations = FakeLocations(fix(49.0))
        val engine = FakeEngine(RouteResult.Ok(route()))
        val c = controller(engine, locations)
        c.start(destination)
        c.start(RoutePoint(49.01, 11.0))
        assertEquals(2, engine.calls.size)
        assertEquals(RoutePoint(49.01, 11.0), engine.calls[1].second)
        assertTrue(c.state.value is NavigationState.Navigating)
    }

    @Test
    fun pickingIsClearedByStartAndStop() {
        val c = controller(FakeEngine(RouteResult.NoTiles), FakeLocations(fix(49.0)))
        c.beginPicking()
        assertTrue(c.picking.value)
        c.start(destination)
        assertEquals(false, c.picking.value)
        c.beginPicking()
        c.stop()
        assertEquals(false, c.picking.value)
    }

    private class FakeAutobahn(private val byType: Map<RoadEventType, List<RoadEvent>>) : AutobahnClient {
        val calls = ArrayList<Pair<String, RoadEventType>>()
        override suspend fun fetch(road: String, type: RoadEventType): List<RoadEvent>? {
            calls += road to type
            return byType[type] ?: emptyList()
        }
    }

    private fun autobahnRoute(): Route {
        val base = route()
        val m = base.maneuvers.map { it.copy(streetNames = listOf("A 93", "E 52")) }
        return base.copy(maneuvers = m)
    }

    @Test
    fun roadEventsFollowTheNavigationLifecycle() {
        val event = RoadEvent("w1", RoadEventType.ROADWORKS, "Baustelle", "", emptyList(), 49.01, 11.0, false, false)
        val client = FakeAutobahn(mapOf(RoadEventType.ROADWORKS to listOf(event)))
        val tracker = RoadEventTracker(client, { true }, scope, pause = { awaitCancellation() }, computeContext = Dispatchers.Unconfined)
        val locations = FakeLocations(fix(49.0))
        val c = NavigationController(
            FakeEngine(RouteResult.Ok(autobahnRoute())), speaker, locations, { NavLanguage.ENGLISH }, scope,
            roadEvents = tracker, maxFixAgeMs = Long.MAX_VALUE,
        )
        c.start(destination)

        assertEquals(3, client.calls.size)
        assertTrue(client.calls.all { it.first == "A93" })
        assertEquals(listOf("w1"), c.events.value.map { it.event.identifier })

        // 4 km (the event is 1.1 km ahead): the warning is spoken once, not again on the next fix
        locations.channel.trySend(fix(49.002, timeMs = 1000))
        locations.channel.trySend(fix(49.003, timeMs = 2000))
        assertEquals(1, speaker.spoken.count { it.contains("Roadworks") })

        // passed: the event is no longer ahead
        locations.channel.trySend(fix(49.0105, timeMs = 3000))
        assertTrue(c.events.value.isEmpty())

        c.stop()
        assertTrue(c.events.value.isEmpty())
    }

    private fun eventController(lat: Double, locations: FakeLocations): NavigationController {
        val event = RoadEvent("w1", RoadEventType.ROADWORKS, "Baustelle", "", emptyList(), lat, 11.0, false, false)
        val client = FakeAutobahn(mapOf(RoadEventType.ROADWORKS to listOf(event)))
        val tracker = RoadEventTracker(client, { true }, scope, pause = { awaitCancellation() }, computeContext = Dispatchers.Unconfined)
        return NavigationController(
            FakeEngine(RouteResult.Ok(autobahnRoute())), speaker, locations, { NavLanguage.ENGLISH }, scope,
            roadEvents = tracker, maxFixAgeMs = Long.MAX_VALUE,
        )
    }

    @Test
    fun roadWarningWaitsForAFreeWindowAndIsSpokenOnTheFirstFreeTickAsInfo() {
        val locations = FakeLocations(fix(49.0))
        val c = eventController(49.015, locations)
        c.start(destination)
        // 165 m before the turn: the "near" turn prompt takes this tick, the warning must wait
        locations.channel.trySend(fix(49.0085, timeMs = 1000))
        assertTrue(speaker.spoken.size >= 1)
        assertEquals(0, speaker.spoken.count { it.contains("Roadworks") })
        // 111 m before the turn: no prompt now, but the "now" stage is due within the time the warning takes: it waits
        locations.channel.trySend(fix(49.0090, timeMs = 2000))
        assertEquals(0, speaker.spoken.count { it.contains("Roadworks") })
        // the "now" prompt takes this tick
        locations.channel.trySend(fix(49.0095, timeMs = 3000))
        assertEquals(0, speaker.spoken.count { it.contains("Roadworks") })
        // after it nothing is due for a long time: the first free tick speaks the warning, once, as INFO
        locations.channel.trySend(fix(49.0097, timeMs = 4000))
        assertEquals(1, speaker.spoken.count { it.contains("Roadworks") })
        assertEquals(PromptPriority.INFO, speaker.priorities[speaker.spoken.indexOfFirst { it.contains("Roadworks") }])
        locations.channel.trySend(fix(49.0098, timeMs = 5000))
        assertEquals(1, speaker.spoken.count { it.contains("Roadworks") })
        c.stop()
    }

    @Test
    fun aLateFirstPositionStillStartsTheRoute() = runBlocking {
        val locations = FakeLocations(null)
        val c = controller(FakeEngine(RouteResult.Ok(route())), locations, locationWaitMs = 50L)
        c.start(destination)
        withTimeout(5_000) { c.gpsLost.first { it } }
        locations.channel.trySend(fix(49.0, timeMs = 1_000))
        withTimeout(5_000) { c.state.first { it is NavigationState.Navigating } }
        assertEquals(false, c.gpsLost.value)
        c.stop()
    }

    @Test
    fun theStartDelayOfTheOutputMakesPromptsEarlier() {
        var asked = 0
        val delayed = object : Speaker by speaker {
            override fun extraStartDelaySeconds(): Double = 1.5.also { asked++ }
        }
        val locations = FakeLocations(fix(49.0))
        val c = NavigationController(
            FakeEngine(RouteResult.Ok(route())), delayed, locations, { NavLanguage.GERMAN }, scope, maxFixAgeMs = Long.MAX_VALUE,
        )
        c.start(destination)
        locations.channel.trySend(fix(49.004, timeMs = 1_000))
        assertEquals(true, asked > 0)
    }

    @Test
    fun roadWarningIsNotSpokenWhileASpeakerIsBusyAndCommittedSilentlyUnder300Meters() {
        val locations = FakeLocations(fix(49.0))
        val c = eventController(49.003, locations)
        c.start(destination)
        speaker.busy = true
        // 55 m from the event and the speaker is busy: no window, and it is too close to wait: marked as spoken, silently
        locations.channel.trySend(fix(49.0025, timeMs = 1000))
        assertEquals(0, speaker.spoken.count { it.contains("Roadworks") })
        speaker.busy = false
        locations.channel.trySend(fix(49.0026, timeMs = 2000))
        assertEquals(0, speaker.spoken.count { it.contains("Roadworks") })
        c.stop()
    }

    @Test
    fun roadWarningFarAwayWaitsWhileBusyAndIsSpokenWhenTheSpeakerIsFree() {
        val locations = FakeLocations(fix(49.0))
        val c = eventController(49.015, locations)
        c.start(destination)
        speaker.busy = true
        locations.channel.trySend(fix(49.002, timeMs = 1000))
        assertEquals(0, speaker.spoken.count { it.contains("Roadworks") })
        speaker.busy = false
        locations.channel.trySend(fix(49.003, timeMs = 2000))
        assertEquals(1, speaker.spoken.count { it.contains("Roadworks") })
        c.stop()
    }

    // ---- the idle map has an own position (lastFix only exists while navigating) ----

    @Test
    fun idlePositionShowsTheLastKnownFixAtOnceThenFollowsAndStopsWhenNotWanted() {
        val locations = FakeLocations(fix(49.0))
        val c = controller(FakeEngine(RouteResult.Ok(route())), locations)
        assertEquals(null, c.idleFix.value)
        c.setIdlePositionWanted(true)
        assertEquals(49.0, c.idleFix.value!!.point.lat, 1e-9)           // centered at once from the last known position
        locations.channel.trySend(fix(49.5))
        assertEquals(49.5, c.idleFix.value!!.point.lat, 1e-9)           // then the fresh fixes
        assertEquals(null, c.lastFix.value)                              // the navigation fix is not touched
        c.setIdlePositionWanted(false)
        locations.channel.trySend(fix(50.0))
        assertEquals(49.5, c.idleFix.value!!.point.lat, 1e-9)           // a trip has its own updates: the idle ones are over
    }

    @Test
    fun idlePositionWithoutPermissionOrProviderThrowsNothingAndCanBeAskedAgain() {
        val locations = FakeLocations(null)
        locations.updatesFlow = flow { throw SecurityException("no location permission") }
        val c = controller(FakeEngine(RouteResult.Ok(route())), locations)
        c.setIdlePositionWanted(true)
        assertEquals(null, c.idleFix.value)
        locations.updatesFlow = locations.channel.receiveAsFlow()      // permission granted later, the app comes to the front again
        c.setIdlePositionWanted(false)
        c.setIdlePositionWanted(true)
        locations.channel.trySend(fix(49.2))
        assertEquals(49.2, c.idleFix.value!!.point.lat, 1e-9)
    }
}
