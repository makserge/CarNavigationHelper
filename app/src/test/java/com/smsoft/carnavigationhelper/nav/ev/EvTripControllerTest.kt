package com.smsoft.carnavigationhelper.nav.ev

import com.smsoft.carnavigationhelper.nav.Maneuver
import com.smsoft.carnavigationhelper.nav.NavLanguage
import com.smsoft.carnavigationhelper.nav.NavState
import com.smsoft.carnavigationhelper.nav.NavigationState
import com.smsoft.carnavigationhelper.nav.Route
import com.smsoft.carnavigationhelper.nav.RouteResult
import com.smsoft.carnavigationhelper.nav.RoutePoint
import com.smsoft.carnavigationhelper.nav.RoutingEngine
import com.smsoft.carnavigationhelper.nav.Speaker
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.ceil
import kotlin.math.min

class EvTripControllerTest {

    private fun kmOf(p: RoutePoint) = (p.lat - 48.0) * RouteIndex.M_PER_DEG / 1000.0

    /** Straight line north; the route from a point to a point is the matching piece of it. */
    private fun routeKm(from: Double, to: Double): Route {
        val n = ceil(to - from).toInt().coerceAtLeast(1)
        val shape = (0..n).map { EvFixtures.pointAt(min(from + it, to)) }
        val len = (to - from) * 1000.0
        val m = Maneuver(10, "Continue", null, null, emptyList(), len, len / (100.0 / 3.6), 0, n)
        return Route(shape, listOf(m), len, len / (100.0 / 3.6))
    }

    private class FakeEngine(val test: EvTripControllerTest) : RoutingEngine {
        var calls = 0
        var result: RouteResult? = null
        override suspend fun route(from: RoutePoint, to: RoutePoint, language: NavLanguage): RouteResult {
            calls++
            return result ?: RouteResult.Ok(test.routeKm(test.kmOf(from), test.kmOf(to)))
        }
    }

    private class FakeNav : EvNavigation {
        val mutableState = MutableStateFlow<NavigationState>(NavigationState.Idle)
        override val state: StateFlow<NavigationState> = mutableState
        val starts = ArrayList<RoutePoint>()
        var stops = 0
        var position: RoutePoint? = EvFixtures.pointAt(0.0)
        override fun start(destination: RoutePoint) {
            starts += destination
            mutableState.value = NavigationState.Routing
        }

        override fun stop() {
            stops++
            mutableState.value = NavigationState.Idle
        }

        override suspend fun currentPosition(): RoutePoint? = position

        private var tick = 0

        /** Every call is a new position (a millimeter further): an equal state would not be emitted again. */
        fun driving(progressM: Double, remainingM: Double, route: Route) {
            val nav = NavState(progressM + (tick++) * 0.001, remainingM, 0.0, 0, remainingM, 0.0, offRoute = false, needsReroute = false, arrived = false)
            mutableState.value = NavigationState.Navigating(nav, null, route)
        }

        fun arrive() {
            mutableState.value = NavigationState.Arrived
        }
    }

    private class FakeSpeaker : Speaker {
        val spoken = ArrayList<String>()
        override fun speak(text: String, language: NavLanguage) {
            spoken += text
        }

        // The keep-alive hold of the EV trip: the last value per source
        val tripActive = HashMap<String, Boolean>()
        override fun setTripActive(source: String, active: Boolean) {
            tripActive[source] = active
        }

        override fun stop() {}
        override fun isVoiceAvailable(language: NavLanguage) = true
        override fun release() {}
    }

    private val job = Job()
    private val scope = CoroutineScope(Dispatchers.Unconfined + job)
    private val engine = FakeEngine(this)
    private val nav = FakeNav()
    private val speaker = FakeSpeaker()
    private var live: LiveVehicle? = LiveVehicle(0.6, false)
    private var now = 1_000_000L
    private var chargerData = true
    private val dest = EvFixtures.pointAt(400.0)

    // A charger every 30 km, so that a plan exists from anywhere on the route
    private val source = InMemoryChargerSource((1..13).map { EvFixtures.charger("c${it * 30}", it * 30.0, kw = 150.0) })

    private fun controller(deviation: Double = EvTripController.DEVIATION_FRAC) = EvTripController(
        engine = engine,
        chargers = source,
        navigation = nav,
        speaker = speaker,
        language = { NavLanguage.ENGLISH },
        live = { live },
        operatorPrefs = { OperatorPreferences.NONE },
        vehicle = { VehicleProfile.id3Pro77() },
        scope = scope,
        computeContext = Dispatchers.Unconfined,
        clock = { now },
        chargerDataAvailable = { chargerData },
        deviationFrac = deviation,
    )

    private fun diag(c: EvTripController, leg: PlanLeg, planned: Double): String {
        val s = c.state.value
        return "phase=${s.phase} notices=${s.notices} start=${s.startSocFrac} leg=${leg.startSocFrac}->${leg.arrivalSocFrac} " +
            "dist=${leg.distanceM} planned=$planned live=${live?.socFrac} calls=${engine.calls} stops=${s.plan?.stops?.size} status=${s.plan?.status}"
    }

    @After
    fun tearDown() {
        scope.cancel()
    }

    @Test
    fun planWithLiveSocGivesPreview() {
        val c = controller()
        c.prepare(dest, "Far away")
        val s = c.state.value
        assertEquals(EvPhase.PREVIEW, s.phase)
        assertEquals(SocSource.LIVE, s.socSource)
        assertEquals(0.6, s.startSocFrac!!, 1e-9)
        assertTrue(s.hasPlan)
        assertTrue("400 km from 60 percent needs charging", s.plan!!.stops.isNotEmpty())
        assertEquals("Far away", s.destinationName)
        assertEquals(1, engine.calls)
    }

    @Test
    fun mockSocIsLabelled() {
        live = LiveVehicle(0.6, true)
        val c = controller()
        c.prepare(dest, null)
        assertEquals(SocSource.LIVE_MOCK, c.state.value.socSource)
    }

    @Test
    fun modeChangePlansAgainFromTheSameRoute() {
        val c = controller()
        c.prepare(dest, null)
        c.setMode(PlanMode.FEWEST_STOPS)
        val s = c.state.value
        assertEquals(PlanMode.FEWEST_STOPS, s.mode)
        assertEquals(EvPhase.PREVIEW, s.phase)
        assertTrue(s.hasPlan)
        assertEquals("the route is not requested again", 1, engine.calls)
        c.setMode(PlanMode.CHEAPEST)
        assertEquals(PlanMode.CHEAPEST, c.state.value.mode)
    }

    @Test
    fun withoutLiveSocTheUserTypesIt() {
        live = null
        val c = controller()
        c.prepare(dest, null)
        assertEquals(EvPhase.NEEDS_SOC, c.state.value.phase)
        assertNull(c.state.value.plan)
        c.start()
        assertTrue("cannot start without a plan", nav.starts.isEmpty())

        c.setManualSoc(0.0)
        c.setManualSoc(150.0)
        assertEquals("invalid values are ignored", EvPhase.NEEDS_SOC, c.state.value.phase)

        c.setManualSoc(90.0)
        val s = c.state.value
        assertEquals(EvPhase.PREVIEW, s.phase)
        assertEquals(SocSource.MANUAL, s.socSource)
        assertEquals(0.9, s.startSocFrac!!, 1e-9)
        assertTrue(s.hasPlan)
        assertTrue("a manual SOC widens the margin and warns", s.warnings.any { it.code == WarningCode.SOC_MANUAL })
    }

    @Test
    fun staleSocFallsBackToManualEvenAfterAPlanWithLiveSoc() {
        val c = controller()
        c.prepare(dest, null)
        live = null
        c.setManualSoc(70.0)
        assertEquals(SocSource.MANUAL, c.state.value.socSource)
        assertEquals(0.7, c.state.value.startSocFrac!!, 1e-9)
    }

    @Test
    fun legsAreDrivenOneByOneThenTheDestination() {
        val c = controller()
        c.prepare(dest, "Far away")
        val plan = c.state.value.plan!!
        val stops = plan.stops
        c.start()
        live = null // no deviation checks while sequencing
        assertEquals(EvPhase.NAVIGATING, c.state.value.phase)
        assertEquals(stops[0].charger.location, nav.starts[0])
        assertTrue(speaker.spoken.any { it.startsWith("Trip with") })
        assertTrue(speaker.spoken.any { it.startsWith("Next charging stop:") })

        for (i in stops.indices) {
            nav.driving(5_000.0, 20_000.0, routeKm(0.0, 25.0))
            assertEquals(i, c.state.value.currentLeg)
            assertEquals(stops[i], c.state.value.nextStop)
            assertEquals(20_000.0, c.state.value.nextStopDistanceM!!, 1e-9)
            nav.arrive()
            assertEquals(EvPhase.AT_STOP, c.state.value.phase)
            assertTrue(speaker.spoken.last().startsWith("Charge to"))
            c.continueTrip()
            assertEquals(EvPhase.NAVIGATING, c.state.value.phase)
            val expected = stops.getOrNull(i + 1)?.charger?.location ?: dest
            assertEquals(expected, nav.starts.last())
        }
        assertEquals(stops.size + 1, nav.starts.size)
        assertEquals(dest, nav.starts.last())
        assertNull("no next stop on the last leg", c.state.value.nextStop)

        nav.arrive()
        assertEquals(EvPhase.DONE, c.state.value.phase)
        // The user leaves with the stop button of the banner
        nav.stop()
        assertEquals(EvPhase.IDLE, c.state.value.phase)
    }

    @Test
    fun theAudioKeepAliveHoldsWhileDrivingNotAtTheChargingStopNorInAnError() {
        val c = controller()
        c.prepare(dest, "Far away")
        c.start()
        live = null
        val ev = com.smsoft.carnavigationhelper.nav.AudioPathPolicy.SOURCE_EV
        assertEquals(true, speaker.tripActive[ev])
        nav.driving(5_000.0, 20_000.0, routeKm(0.0, 25.0))
        assertEquals(true, speaker.tripActive[ev])

        // A navigation error that nobody dismisses: the trip stays in NAVIGATING, the hold ends
        nav.mutableState.value = NavigationState.Error(com.smsoft.carnavigationhelper.nav.NavError.FAILED, "x")
        assertEquals(EvPhase.NAVIGATING, c.state.value.phase)
        assertEquals(false, speaker.tripActive[ev])
        // Driving again holds again
        nav.driving(6_000.0, 19_000.0, routeKm(0.0, 25.0))
        assertEquals(true, speaker.tripActive[ev])

        // The charging stop (30-60 minutes) does not hold
        nav.arrive()
        assertEquals(EvPhase.AT_STOP, c.state.value.phase)
        assertEquals(false, speaker.tripActive[ev])
        c.continueTrip()
        assertEquals(EvPhase.NAVIGATING, c.state.value.phase)
        assertEquals(true, speaker.tripActive[ev])

        c.cancel()
        assertEquals(false, speaker.tripActive[ev])
    }

    @Test
    fun continueOnlyFromAStop() {
        val c = controller()
        c.prepare(dest, null)
        c.continueTrip()
        assertTrue(nav.starts.isEmpty())
        c.start()
        c.continueTrip()
        assertEquals("still the first leg", 1, nav.starts.size)
    }

    @Test
    fun socBelowPlanStartsAReplan() {
        val c = controller()
        c.prepare(dest, null)
        c.start()
        val leg = c.state.value.plan!!.legs[0]
        val legRoute = routeKm(0.0, leg.distanceM / 1000.0)
        val half = leg.distanceM / 2
        nav.position = EvFixtures.pointAt(half / 1000.0)

        // Right on the plan: nothing happens
        val planned = leg.startSocFrac - (leg.startSocFrac - leg.arrivalSocFrac) * 0.5
        live = LiveVehicle(planned, false)
        nav.driving(half, leg.distanceM - half, legRoute)
        assertEquals(0, c.state.value.replanCount)
        assertEquals(1, nav.starts.size)

        // 7 points below the plan is within the 8 point limit
        live = LiveVehicle(planned - 0.07, false)
        nav.driving(half, leg.distanceM - half, legRoute)
        assertEquals(0, c.state.value.replanCount)

        // 12 points below: replan from here with the live SOC
        live = LiveVehicle(planned - 0.12, false)
        nav.driving(half, leg.distanceM - half, legRoute)
        val s = c.state.value
        assertEquals(diag(c, leg, planned), 1, s.replanCount)
        assertTrue(EvNotice.REPLANNED_SOC in s.notices)
        assertEquals(planned - 0.12, s.startSocFrac!!, 1e-9)
        assertEquals(2, nav.starts.size)
        assertEquals(0, s.currentLeg)
        assertEquals(2, engine.calls)
        assertTrue(speaker.spoken.any { it.startsWith("Battery lower than planned") })
        assertEquals(EvPhase.NAVIGATING, s.phase)
    }

    @Test
    fun replansAreSpacedByTheInterval() {
        live = LiveVehicle(0.9, false)
        val c = controller()
        c.prepare(dest, null)
        c.start()
        val leg = c.state.value.plan!!.legs[0]
        val legRoute = routeKm(0.0, leg.distanceM / 1000.0)
        val half = leg.distanceM / 2
        nav.position = EvFixtures.pointAt(half / 1000.0)
        val planned = leg.startSocFrac - (leg.startSocFrac - leg.arrivalSocFrac) * 0.5
        live = LiveVehicle(planned - 0.12, false)
        nav.driving(half, leg.distanceM - half, legRoute)
        assertEquals(1, c.state.value.replanCount)

        // The new leg starts; the same deviation again within a minute does not replan again
        val leg2 = c.state.value.plan!!.legs[0]
        val route2 = routeKm(kmOf(nav.position!!), kmOf(nav.position!!) + leg2.distanceM / 1000.0)
        val planned2 = leg2.startSocFrac - (leg2.startSocFrac - leg2.arrivalSocFrac) * 0.5
        live = LiveVehicle(planned2 - 0.1, false)
        now += 10_000
        nav.driving(leg2.distanceM / 2, leg2.distanceM / 2, route2)
        assertEquals(1, c.state.value.replanCount)

        now += 61_000
        nav.driving(leg2.distanceM / 2, leg2.distanceM / 2, route2)
        assertEquals(diag(c, leg2, planned2), 2, c.state.value.replanCount)
    }

    @Test
    fun leavingTheRouteReplans() {
        val c = controller()
        c.prepare(dest, null)
        c.start()
        val leg = c.state.value.plan!!.legs[0]
        val first = routeKm(0.0, leg.distanceM / 1000.0)
        nav.position = EvFixtures.pointAt(10.0)
        nav.driving(5_000.0, leg.distanceM - 5_000.0, first)
        assertEquals(0, c.state.value.replanCount)

        // The navigation re-routed the leg: a new route object
        val rerouted = routeKm(10.0, leg.distanceM / 1000.0)
        nav.driving(100.0, leg.distanceM - 10_000.0, rerouted)
        val s = c.state.value
        assertEquals(1, s.replanCount)
        assertTrue(EvNotice.REPLANNED_ROUTE in s.notices)
        assertTrue(speaker.spoken.any { it.startsWith("Route changed") })
    }

    @Test
    fun withoutLiveSocNoDeviationReplanButRouteLeftStillDoes() {
        val c = controller()
        c.prepare(dest, null)
        c.start()
        live = null
        val leg = c.state.value.plan!!.legs[0]
        val route = routeKm(0.0, leg.distanceM / 1000.0)
        nav.position = EvFixtures.pointAt(10.0)
        nav.driving(leg.distanceM / 2, leg.distanceM / 2, route)
        assertEquals(0, c.state.value.replanCount)
        nav.driving(100.0, leg.distanceM - 10_000.0, routeKm(10.0, leg.distanceM / 1000.0))
        assertEquals(1, c.state.value.replanCount)
        assertEquals("the estimated SOC is marked as manual", SocSource.MANUAL, c.state.value.socSource)
    }

    @Test
    fun failedReplanKeepsTheOldPlan() {
        val c = controller()
        c.prepare(dest, null)
        c.start()
        val before = c.state.value.plan
        val leg = before!!.legs[0]
        engine.result = RouteResult.NoRoute
        nav.position = EvFixtures.pointAt(10.0)
        live = LiveVehicle(0.05, false)
        nav.driving(leg.distanceM / 2, leg.distanceM / 2, routeKm(0.0, leg.distanceM / 1000.0))
        val s = c.state.value
        assertEquals(0, s.replanCount)
        assertEquals(before, s.plan)
        assertTrue(EvNotice.REPLAN_FAILED in s.notices)
        assertEquals(EvPhase.NAVIGATING, s.phase)
        assertEquals(1, nav.starts.size)
    }

    @Test
    fun cancelStopsTheNavigation() {
        val c = controller()
        c.prepare(dest, null)
        c.cancel()
        assertEquals(0, nav.stops)
        assertEquals(EvPhase.IDLE, c.state.value.phase)

        c.prepare(dest, null)
        c.start()
        c.cancel()
        assertEquals(1, nav.stops)
        assertEquals(EvPhase.IDLE, c.state.value.phase)
    }

    @Test
    fun noLocationNoRouteAndMissingChargerDataAreReported() {
        nav.position = null
        val c = controller()
        c.prepare(dest, null)
        assertEquals(listOf(EvNotice.NO_LOCATION), c.state.value.notices)
        assertFalse(c.state.value.hasPlan)

        nav.position = EvFixtures.pointAt(0.0)
        engine.result = RouteResult.NoTiles
        c.prepare(dest, null)
        assertEquals(listOf(EvNotice.NO_TILES), c.state.value.notices)

        engine.result = null
        chargerData = false
        c.prepare(dest, null)
        assertTrue(EvNotice.NO_CHARGER_DATA in c.state.value.notices)
        assertNotNull(c.state.value.plan)
    }

    @Test
    fun userStopOnTheBannerEndsTheTripAtAStop() {
        val c = controller()
        c.prepare(dest, null)
        c.start()
        nav.arrive()
        assertEquals(EvPhase.AT_STOP, c.state.value.phase)
        nav.stop()
        assertEquals(EvPhase.IDLE, c.state.value.phase)
        assertNull(c.state.value.plan)
    }

    @Test
    fun speechTextsHaveBothLanguages() {
        val c = controller()
        c.prepare(dest, null)
        val stop = c.state.value.plan!!.stops[0]
        assertTrue(EvSpeech.nextStop(stop, 2_000.0, NavLanguage.ENGLISH).startsWith("Next charging stop:"))
        assertTrue(EvSpeech.nextStop(stop, 2_000.0, NavLanguage.GERMAN).startsWith("Nächster Ladestopp:"))
        assertTrue(EvSpeech.atStop(stop, NavLanguage.GERMAN).startsWith("Auf "))
        assertEquals("Trip with 2 charging stops.", EvSpeech.tripStart(2, NavLanguage.ENGLISH))
    }
}
