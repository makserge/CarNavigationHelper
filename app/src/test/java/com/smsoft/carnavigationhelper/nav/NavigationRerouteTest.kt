package com.smsoft.carnavigationhelper.nav

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.receiveAsFlow
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Reroute only far from the route, with ding and announcement first; tunnels keep the trip (see TunnelGuard). */
class NavigationRerouteTest {
    private val events = ArrayList<String>()

    private inner class Engine(vararg results: RouteResult) : RoutingEngine {
        val queue = ArrayDeque(results.toList())
        var calls = 0
        override suspend fun route(from: RoutePoint, to: RoutePoint, language: NavLanguage): RouteResult {
            calls++
            events += "ROUTE"
            return if (queue.size > 1) queue.removeFirst() else queue.first()
        }
    }

    private inner class RecSpeaker : Speaker {
        override fun speak(text: String, language: NavLanguage) { events += "SAY:$text" }
        override fun speak(text: String, language: NavLanguage, priority: PromptPriority, key: String?, validForMs: Long?) {
            if (key == "reroute") events += "SAY:$text"
        }
        override fun playDing(priority: PromptPriority, key: String?) { events += "DING" }
        override fun stop() {}
        override fun isVoiceAvailable(language: NavLanguage) = true
        override fun release() {}
    }

    private class Locations(private val last: LocationFix?) : LocationSource {
        val channel = Channel<LocationFix>(Channel.UNLIMITED)
        override suspend fun lastLocation() = last
        override fun updates() = channel.receiveAsFlow()
    }

    private val job = Job()
    private val scope = CoroutineScope(Dispatchers.Unconfined + job)
    private var clock = 0L
    private val tickChannel = Channel<Long>(Channel.UNLIMITED)

    @After
    fun tearDown() {
        scope.cancel()
    }

    private val shape = (0..20).map { RoutePoint(49.0 + it * 0.001, 11.0) }
    private val first = Route(
        shape,
        listOf(
            Maneuver(1, "Drive north", "Drive north", null, emptyList(), 2220.0, 160.0, 0, 20),
            Maneuver(4, "Arrive", "You will arrive", null, emptyList(), 0.0, 0.0, 20, 20),
        ),
        2220.0, 160.0,
    )
    private val second = first.copy(shape = shape.map { it.copy(lon = 11.01) })
    private val destination = RoutePoint(49.02, 11.0)

    private fun lonOffsetM(m: Double) = m / (111_320.0 * Math.cos(Math.toRadians(49.0)))

    private fun setup(language: NavLanguage = NavLanguage.ENGLISH): Triple<Engine, Locations, NavigationController> {
        val engine = Engine(RouteResult.Ok(first), RouteResult.Ok(second))
        val locations = Locations(LocationFix(RoutePoint(49.0, 11.0), 10f, 0L, 5f))
        val c = NavigationController(
            engine, RecSpeaker(), locations, { language }, scope, 15_000L, rerouteRetryMs = 10_000L,
            maxFixAgeMs = Long.MAX_VALUE, now = { clock }, ticks = tickChannel.receiveAsFlow(),
        )
        c.start(destination)
        events.clear()
        return Triple(engine, locations, c)
    }

    private fun send(l: Locations, lat: Double, offsetM: Double = 0.0, t: Long, acc: Float? = 5f, speed: Float? = 10f, bearing: Float? = null) {
        clock = t
        l.channel.trySend(LocationFix(RoutePoint(lat, 11.0 + lonOffsetM(offsetM)), speed, t, acc, bearing))
    }

    /** Records the heading of each route request. */
    private class HeadingEngine(vararg results: RouteResult) : RoutingEngine {
        val queue = ArrayDeque(results.toList())
        val headings = ArrayList<Float?>()
        override suspend fun route(from: RoutePoint, to: RoutePoint, language: NavLanguage): RouteResult = route(from, to, language, null)
        override suspend fun route(from: RoutePoint, to: RoutePoint, language: NavLanguage, heading: Float?): RouteResult {
            headings += heading
            return if (queue.size > 1) queue.removeFirst() else queue.first()
        }
    }

    private fun headingSetup(first: LocationFix): Pair<HeadingEngine, Locations> {
        val engine = HeadingEngine(RouteResult.Ok(this.first), RouteResult.Ok(second))
        val locations = Locations(first)
        NavigationController(
            engine, RecSpeaker(), locations, { NavLanguage.ENGLISH }, scope, 15_000L, rerouteRetryMs = 10_000L,
            maxFixAgeMs = Long.MAX_VALUE, now = { clock }, ticks = tickChannel.receiveAsFlow(),
        ).start(destination)
        return engine to locations
    }

    @Test
    fun rerouteSendsTheBearingOfAMovingCar() {
        val (engine, l) = headingSetup(LocationFix(RoutePoint(49.0, 11.0), 10f, 0L, 5f, 12f))
        for (t in listOf(1000L, 5000L, 10_000L)) send(l, 49.005, 150.0, t = t, bearing = 270f)
        assertEquals(listOf<Float?>(12f, 270f), engine.headings)
    }

    @Test
    fun noHeadingWhenSlowOrWithoutBearing() {
        val (engine, l) = headingSetup(LocationFix(RoutePoint(49.0, 11.0), 2f, 0L, 5f, 12f))
        for (t in listOf(1000L, 5000L, 10_000L)) send(l, 49.005, 150.0, t = t, speed = 2.5f, bearing = 270f)
        assertEquals(listOf<Float?>(null, null), engine.headings)
    }

    private fun tick(t: Long) {
        clock = t
        tickChannel.trySend(t)
    }

    private fun progress(c: NavigationController) = (c.state.value as NavigationState.Navigating).nav.progressMeters

    @Test
    fun ninetyNineMetersAwayDoesNotReroute() {
        val (engine, l, _) = setup()
        for (i in 1..12) send(l, 49.005, 99.0, t = i * 2000L)
        assertEquals(1, engine.calls)
        assertTrue(events.toString(), events.isEmpty())
    }

    @Test
    fun hundredAndOneMetersReroutesAfterTheDebounceWithDingAndAnnouncementFirst() {
        val (engine, l, c) = setup()
        send(l, 49.005, 101.0, t = 1000)
        send(l, 49.005, 101.0, t = 5000)
        assertEquals(1, engine.calls)
        assertTrue(events.isEmpty())
        send(l, 49.005, 101.0, t = 10_000)
        assertEquals(2, engine.calls)
        assertEquals(listOf("DING", "SAY:Rerouting", "ROUTE"), events)
        assertEquals(second, (c.state.value as NavigationState.Navigating).route)
    }

    @Test
    fun germanAnnouncement() {
        val (_, l, _) = setup(NavLanguage.GERMAN)
        for (t in listOf(1000L, 5000L, 10_000L)) send(l, 49.005, 150.0, t = t)
        assertEquals(listOf("DING", "SAY:Neue Route wird berechnet", "ROUTE"), events)
    }

    @Test
    fun backOnTheRouteBeforeTheRerouteCancelsItSilently() {
        val (engine, l, _) = setup()
        send(l, 49.005, 150.0, t = 1000)
        send(l, 49.005, 150.0, t = 5000)
        send(l, 49.0055, 10.0, t = 9000)
        send(l, 49.006, 150.0, t = 10_000)
        send(l, 49.0065, 150.0, t = 11_000)
        assertEquals(1, engine.calls)
        assertTrue(events.toString(), events.isEmpty())
    }

    @Test
    fun aFailedRerouteIsRetriedWithoutAnnouncingAgain() {
        val engine = Engine(RouteResult.Ok(first), RouteResult.NoRoute)
        val l = Locations(LocationFix(RoutePoint(49.0, 11.0), 10f, 0L, 5f))
        val c = NavigationController(
            engine, RecSpeaker(), l, { NavLanguage.ENGLISH }, scope, 15_000L, rerouteRetryMs = 10_000L,
            maxFixAgeMs = Long.MAX_VALUE, now = { clock }, ticks = tickChannel.receiveAsFlow(),
        )
        c.start(destination)
        events.clear()
        for (t in listOf(1000L, 5000L, 10_000L, 21_000L)) send(l, 49.005, 200.0, t = t)
        assertEquals(3, engine.calls)
        assertEquals(1, events.count { it == "DING" })
        assertEquals(2, events.count { it == "ROUTE" })
    }

    @Test
    fun arrowIsOnTheRouteWithin45MetersElseRaw() {
        val (_, l, c) = setup()
        send(l, 49.004, 30.0, t = 1000)
        assertEquals(11.0, c.lastFix.value!!.point.lon, 1e-9)
        send(l, 49.005, 70.0, t = 2000)
        assertEquals(11.0 + lonOffsetM(70.0), c.lastFix.value!!.point.lon, 1e-9)
    }

    /** Fixes at 10 m/s on the route up to t = 4 s (progress about 400 m), then the tunnel begins. */
    private fun intoTheTunnel(l: Locations) {
        for (i in 1..4) send(l, 49.0 + i * 0.0009, t = i * 1000L)
    }

    @Test
    fun tunnelWithLostFixDoesNotRerouteAndMovesTheArrowAlong() {
        val (engine, l, c) = setup()
        intoTheTunnel(l)
        val before = progress(c)
        for (t in 5000L..60_000L step 1000L) tick(t)
        assertEquals(1, engine.calls)
        assertTrue(events.toString(), events.isEmpty())
        val nav = (c.state.value as NavigationState.Navigating).nav
        assertFalse(nav.offRoute)
        // last speed 10 m/s for 56 s after the last fix at 4 s
        assertEquals(before + 560.0, nav.progressMeters, 15.0)
        val shown = c.lastFix.value!!
        assertEquals(11.0, shown.point.lon, 1e-9)
        assertEquals(0.0, shown.bearingDeg!!.toDouble(), 0.5)
    }

    @Test
    fun poorAccuracyFixesInsideATunnelNeverReroute() {
        val (engine, l, _) = setup()
        intoTheTunnel(l)
        // The provider keeps sending, but 500 m beside the route and with a huge error
        for (t in 5000L..40_000L step 1000L) send(l, 49.004, 500.0, t = t, acc = 300f)
        assertEquals(1, engine.calls)
        assertTrue(events.toString(), events.isEmpty())
    }

    @Test
    fun theTripResumesWhenTheFixIsBack() {
        val (engine, l, c) = setup()
        intoTheTunnel(l)
        for (t in 5000L..30_000L step 1000L) tick(t)
        // The car was slower than estimated: the estimate says about 650 m, the car is at about 600 m
        send(l, 49.0 + 0.0054, t = 31_000)
        assertEquals(1, engine.calls)
        assertTrue(events.toString(), events.isEmpty())
        val nav = (c.state.value as NavigationState.Navigating).nav
        assertFalse(nav.offRoute)
        assertEquals(600.0, nav.progressMeters, 30.0)
    }

    @Test
    fun aRealOffRouteAfterTheTunnelStillReroutes() {
        val (engine, l, _) = setup()
        intoTheTunnel(l)
        for (t in 5000L..30_000L step 1000L) tick(t)
        send(l, 49.007, 250.0, t = 31_000)
        send(l, 49.007, 250.0, t = 36_000)
        assertEquals(1, engine.calls)
        send(l, 49.007, 250.0, t = 41_000)
        assertEquals(2, engine.calls)
        assertEquals(listOf("DING", "SAY:Rerouting", "ROUTE"), events)
    }

    @Test
    fun aLongOutageReroutesWithTheFirstFarFixAsASafetyNet() {
        val (engine, l, _) = setup()
        intoTheTunnel(l)
        tick(5000)
        tick(700_000)
        send(l, 49.007, 250.0, t = 701_000)
        assertEquals(2, engine.calls)
        assertEquals(listOf("DING", "SAY:Rerouting", "ROUTE"), events)
    }

    @Test
    fun aFarFixAfterAShortOutageNeedsTheDebounce() {
        val (engine, l, _) = setup()
        intoTheTunnel(l)
        tick(5000)
        tick(120_000)
        send(l, 49.007, 250.0, t = 121_000)
        assertEquals(1, engine.calls)
    }
}
