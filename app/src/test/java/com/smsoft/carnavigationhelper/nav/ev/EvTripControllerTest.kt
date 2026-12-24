package com.smsoft.carnavigationhelper.nav.ev

import com.smsoft.carnavigationhelper.nav.Maneuver
import com.smsoft.carnavigationhelper.nav.NavLanguage
import com.smsoft.carnavigationhelper.nav.PromptPriority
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
        var avoidCalls = 0
        override suspend fun route(from: RoutePoint, to: RoutePoint, language: NavLanguage, avoid: com.smsoft.carnavigationhelper.nav.events.Avoid): RouteResult {
            avoidCalls++
            return route(from, to, language)
        }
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
        var replanned = 0
        override var avoid: com.smsoft.carnavigationhelper.nav.events.Avoid? = null
        override fun startReplanned(destination: RoutePoint) {
            replanned++
            start(destination)
        }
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
        // The priority of every text spoken with one (EV sentences are INFO)
        val priorities = ArrayList<PromptPriority>()
        override fun speak(text: String, language: NavLanguage, priority: PromptPriority, key: String?, validForMs: Long?) {
            spoken += text
            priorities += priority
        }

        // Every text handed to prepare (rendered ahead, no sound)
        val prepared = ArrayList<String>()
        override fun prepare(texts: List<String>, language: NavLanguage) {
            prepared += texts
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
    private val diagLines = ArrayList<String>()
    private val dest = EvFixtures.pointAt(400.0)

    // A charger every 30 km, so that a plan exists from anywhere on the route
    private val source = InMemoryChargerSource((1..13).map { EvFixtures.charger("c${it * 30}", it * 30.0, kw = 150.0) })

    private fun controller(deviation: Double = EvTripController.DEVIATION_FRAC, liveSource: LiveVehicleSource = LiveVehicleSource { live }, planner: Planner = Planner(), maxCharge: Double? = null, homePrice: Double? = null, noticeTtlMs: Long = EvTripController.NOTICE_TTL_MS, store: com.smsoft.carnavigationhelper.nav.ActiveTripStore? = null) = EvTripController(
        engine = engine,
        chargers = source,
        navigation = nav,
        speaker = speaker,
        language = { NavLanguage.ENGLISH },
        live = liveSource,
        operatorPrefs = { OperatorPreferences.NONE },
        vehicle = { VehicleProfile.id3Pro77() },
        scope = scope,
        computeContext = Dispatchers.Unconfined,
        clock = { now },
        chargerDataAvailable = { chargerData },
        deviationFrac = deviation,
        planner = planner,
        maxChargeFrac = { maxCharge },
        homePriceEurPerKwh = { homePrice },
        noticeTtlMs = noticeTtlMs,
        diag = { diagLines += it },
        activeTrip = store,
        liveWaitMs = 0L,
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
    fun theSentencesOfThePlanAreRenderedAheadWhenThePlanIsKnown() {
        val c = controller()
        c.prepare(dest, null)
        val plan = c.state.value.plan!!
        assertTrue(plan.stops.isNotEmpty())
        // Nothing is spoken in the preview, but every sentence of the trip is handed to the prefetch
        assertTrue(speaker.spoken.isEmpty())
        val lang = NavLanguage.ENGLISH
        assertTrue(speaker.prepared.contains(EvSpeech.tripStart(plan.stops.size, lang)))
        for (stop in plan.stops) {
            assertTrue(speaker.prepared.contains(EvSpeech.nextStop(stop, null, lang)))
            assertTrue(speaker.prepared.contains(EvSpeech.atStop(stop, lang)))
        }
        assertTrue(speaker.prepared.contains(EvSpeech.replanned(EvNotice.REPLANNED_SOC, lang)))
        assertTrue(speaker.prepared.contains(EvSpeech.replanned(EvNotice.REPLANNED_ROUTE, lang)))
        // What the start of the trip speaks was rendered ahead, word for word
        c.start()
        assertTrue(speaker.spoken.isNotEmpty())
        for (text in speaker.spoken) assertTrue(text, speaker.prepared.contains(text))
    }

    @Test
    fun planTextsListEverySentenceOnce() {
        val c = controller()
        c.prepare(dest, null)
        val plan = c.state.value.plan!!
        val texts = EvSpeech.planTexts(plan, NavLanguage.GERMAN)
        assertEquals(texts.distinct(), texts)
        assertEquals(EvSpeech.tripStart(plan.stops.size, NavLanguage.GERMAN), texts.first())
        assertTrue(texts.size <= 1 + 2 * plan.stops.size + 2 * 4 + 2)
        assertTrue(texts.contains(EvSpeech.atStop(plan.stops.last(), NavLanguage.GERMAN)))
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
        // One INFO sentence, not two long ones in a row
        assertEquals(1, speaker.spoken.count { it.startsWith("Battery lower than planned") })
        assertEquals(PromptPriority.INFO, speaker.priorities.last())
        assertEquals(speaker.priorities.size, speaker.spoken.size)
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

    /** A planner whose result can be changed after the real calculation (the first plan stays real). */
    private class ScriptedPlanner : Planner() {
        var transform: ((PlanResult) -> PlanResult)? = null
        override fun plan(route: Route, source: ChargerSource, options: PlanOptions): PlanResult {
            val r = super.plan(route, source, options)
            return transform?.invoke(r) ?: r
        }
    }

    private fun tight(r: PlanResult) = r.copy(
        status = PlanStatus.TIGHT, warnings = r.warnings + PlanWarning(WarningCode.TIGHT_PLAN, "Tight plan"),
    )

    private val noCharger = { _: PlanResult -> PlanResult(PlanStatus.NO_CHARGER_REACHABLE, emptyList(), emptyList(), PlanTotals.EMPTY, emptyList()) }

    /** Starts a trip and drives half of leg 0 with the SOC 12 points under the plan: this starts a replan. */
    private fun driveIntoReplan(c: EvTripController) {
        c.prepare(dest, null)
        c.start()
        driveHalfBelowPlan(c)
    }

    private fun driveHalfBelowPlan(c: EvTripController) {
        val leg = c.state.value.plan!!.legs[0]
        val half = leg.distanceM / 2
        nav.position = EvFixtures.pointAt(half / 1000.0)
        live = LiveVehicle(leg.startSocFrac - (leg.startSocFrac - leg.arrivalSocFrac) * 0.5 - 0.12, false)
        nav.driving(half, leg.distanceM - half, routeKm(0.0, leg.distanceM / 1000.0))
    }

    @Test
    fun aReplanThatLowersTheReservesIsSaidAndShown() {
        val p = ScriptedPlanner()
        val c = controller(planner = p)
        c.prepare(dest, null)
        c.start()
        p.transform = ::tight
        speaker.spoken.clear()
        driveHalfBelowPlan(c)
        val s = c.state.value
        assertEquals(1, s.replanCount)
        assertEquals(listOf(EvNotice.REPLAN_TIGHT, EvNotice.REPLANNED_SOC), s.notices)
        assertTrue(s.notices.first().isReplanPill)
        assertEquals(1, speaker.spoken.size)
        assertTrue(speaker.spoken.single(), speaker.spoken.single().contains("Plan is tight, reserves lowered."))
        assertTrue("the next stop is in the same sentence", speaker.spoken.single().contains("Next charging stop"))
        assertTrue(speaker.prepared.contains(EvSpeech.replanned(EvNotice.REPLANNED_SOC, NavLanguage.ENGLISH, EvNotice.REPLAN_TIGHT)))
    }

    @Test
    fun aKnownDowngradeIsNotAnnouncedAgain() {
        val p = ScriptedPlanner()
        p.transform = ::tight
        val c = controller(planner = p)
        c.prepare(dest, null)
        c.start()
        assertEquals(PlanStatus.TIGHT, c.state.value.plan!!.status)
        driveHalfBelowPlan(c)
        assertEquals(1, c.state.value.replanCount)
        assertEquals(listOf(EvNotice.REPLANNED_SOC), c.state.value.notices)
        assertTrue(speaker.spoken.none { it.contains("tight") })
    }

    @Test
    fun aReplanWithoutAReachableChargerSaysSoOnceAndKeepsThePlan() {
        val p = ScriptedPlanner()
        val c = controller(planner = p)
        c.prepare(dest, null)
        c.start()
        val before = c.state.value.plan
        p.transform = noCharger
        driveHalfBelowPlan(c)
        val s = c.state.value
        assertEquals(listOf(EvNotice.REPLAN_NO_CHARGER), s.notices)
        assertEquals(before, s.plan)
        assertEquals(1, speaker.spoken.count { it.startsWith("No charger is reachable") })
        assertTrue(diagLines.any { it.startsWith("ev replan:REPLAN_NO_CHARGER FAILED") })
        // The next try a minute later fails the same way: not spoken again
        now += 61_000
        driveHalfBelowPlan(c)
        assertEquals(1, speaker.spoken.count { it.startsWith("No charger is reachable") })
    }

    @Test
    fun aFailedRouteFetchKeepsTheNeutralTextAndSpeaksOnce() {
        val c = controller()
        c.prepare(dest, null)
        c.start()
        engine.result = RouteResult.NoRoute
        driveHalfBelowPlan(c)
        assertEquals(listOf(EvNotice.REPLAN_FAILED), c.state.value.notices)
        assertEquals(1, speaker.spoken.count { it.startsWith("Recalculation failed") })
        now += 61_000
        driveHalfBelowPlan(c)
        assertEquals(1, speaker.spoken.count { it.startsWith("Recalculation failed") })
    }

    private fun waitUntil(what: String, cond: () -> Boolean) {
        val end = System.currentTimeMillis() + 5_000
        while (!cond()) {
            if (System.currentTimeMillis() > end) throw AssertionError("timeout: $what")
            Thread.sleep(10)
        }
    }

    @Test
    fun theReplanPillExpiresSoTheNextStopShowsAgain() {
        val c = controller(noticeTtlMs = 100)
        driveIntoReplan(c)
        assertTrue(EvNotice.REPLANNED_SOC in c.state.value.notices)
        waitUntil("the notice expires") { c.state.value.notices.none { it.expires } }
        assertTrue(c.state.value.notices.isEmpty())
        assertEquals(EvPhase.NAVIGATING, c.state.value.phase)
        assertNotNull(c.state.value.nextStop)
    }

    @Test
    fun theFailureNoticeDoesNotExpire() {
        val c = controller(noticeTtlMs = 50)
        c.prepare(dest, null)
        c.start()
        engine.result = RouteResult.NoRoute
        driveHalfBelowPlan(c)
        Thread.sleep(300)
        assertEquals(listOf(EvNotice.REPLAN_FAILED), c.state.value.notices)
    }

    @Test
    fun thePlanAndEveryStopAreWrittenToTheDriveLog() {
        val c = controller()
        c.prepare(dest, null)
        val plan = c.state.value.plan!!
        assertEquals(1 + plan.stops.size, diagLines.size)
        assertTrue(diagLines[0], diagLines[0].startsWith("ev plan: mode=CHEAPEST soc=60% src=LIVE status="))
        assertTrue(diagLines[1], diagLines[1].startsWith("ev stop 1/${plan.stops.size}: "))
        assertTrue(diagLines[1], diagLines[1].contains("src=${plan.stops[0].cost.source} "))
        c.start()
        driveHalfBelowPlan(c)
        assertTrue(diagLines.any { it.startsWith("ev replan:REPLANNED_SOC: ") })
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

    // ---- kept over a power cut ----

    private class Memory : com.smsoft.carnavigationhelper.trips.TripJournal {
        var text: String? = null
        override fun write(text: String) { this.text = text }
        override fun read() = text
        override fun clear() { text = null }
    }

    private val memory = Memory()
    private val store = com.smsoft.carnavigationhelper.nav.ActiveTripStore(memory) { now }

    @Test
    fun aDrivenTripIsSavedAndGoesOnByItself() {
        val c = controller(store = store)
        c.prepare(dest, "Far away")
        assertNull("a preview is no trip", memory.text)
        c.setMode(PlanMode.FEWEST_STOPS)
        c.start()
        assertTrue(c.state.value.byOwner)
        live = LiveVehicle(0.5, false)
        now += 61_000
        nav.driving(5_000.0, 20_000.0, routeKm(0.0, 25.0))
        val saved = store.load()!!
        assertEquals(now, saved.savedAtMs)
        assertEquals(0.5, saved.socFrac!!, 1e-9)

        live = null
        nav.mutableState.value = NavigationState.Idle
        nav.position = EvFixtures.pointAt(30.0)
        val before = nav.starts.size
        val d = controller(store = store)
        d.resume(saved)
        val s = d.state.value
        assertEquals(EvPhase.NAVIGATING, s.phase)
        assertEquals(PlanMode.FEWEST_STOPS, s.mode)
        assertEquals("Far away", s.destinationName)
        assertEquals("the saved level counts without the car", 0.5, s.startSocFrac!!, 1e-9)
        assertEquals(before + 1, nav.starts.size)
        assertFalse("nobody asked for reads", s.byOwner)
        d.cancel()
        assertNull(memory.text)
    }

    @Test
    fun atAChargingStopTheTripWaitsForTheDriver() {
        val c = controller(store = store)
        c.prepare(dest, null)
        c.start()
        nav.arrive()
        val saved = store.load()!!
        assertTrue(saved.atStop)
        live = null
        nav.mutableState.value = NavigationState.Idle
        nav.position = EvFixtures.pointAt(100.0)
        now += 3 * 3_600_000L
        val before = nav.starts.size
        val d = controller(store = store)
        d.resume(saved)
        assertEquals("nobody knows how much was charged", EvPhase.NEEDS_SOC, d.state.value.phase)
        d.setManualSoc(80.0)
        assertEquals(EvPhase.PREVIEW, d.state.value.phase)
        assertEquals(before, nav.starts.size)
        d.start()
        assertEquals(EvPhase.NAVIGATING, d.state.value.phase)
        assertTrue(d.state.value.byOwner)
    }

    @Test
    fun aTripOfYesterdayIsNotTakenUp() {
        val c = controller(store = store)
        c.prepare(dest, null)
        c.start()
        val saved = store.load()!!
        nav.mutableState.value = NavigationState.Idle
        now += 24 * 3_600_000L
        val d = controller(store = store)
        d.resume(saved)
        assertEquals(EvPhase.IDLE, d.state.value.phase)
        assertNull(memory.text)
    }

    @Test
    fun aReplanKeepsTheAvoidedClosures() {
        val c = controller()
        c.prepare(dest, null)
        c.start()
        nav.avoid = com.smsoft.carnavigationhelper.nav.events.Avoid(emptyList(), listOf(EvFixtures.pointAt(20.0)))
        nav.position = EvFixtures.pointAt(10.0)
        val leg = c.state.value.plan!!.legs[0]
        nav.driving(5_000.0, leg.distanceM - 5_000.0, routeKm(0.0, leg.distanceM / 1000.0))
        nav.driving(100.0, leg.distanceM - 10_000.0, routeKm(10.0, leg.distanceM / 1000.0))
        assertEquals(1, c.state.value.replanCount)
        assertEquals(1, engine.avoidCalls)
        assertEquals(1, nav.replanned)
    }

    // A source with no fresh SOC at first; awaitCurrent suspends until the test answers (a fresh SOC, or null = the wait ran out)
    private class WaitingSource : LiveVehicleSource {
        val answer = kotlinx.coroutines.CompletableDeferred<LiveVehicle?>()
        val waits = ArrayList<Long>()
        override fun current(): LiveVehicle? = null
        override suspend fun awaitCurrent(timeoutMs: Long): LiveVehicle? {
            waits += timeoutMs
            return answer.await()
        }
    }

    @Test
    fun planningWaitsForTheFirstBatchAndPlansWithTheAdapterSoc() {
        val src = WaitingSource()
        val c = controller(liveSource = src)
        c.prepare(dest, null)
        assertEquals("waits for the read, no manual question yet", EvPhase.PLANNING, c.state.value.phase)
        assertEquals(listOf(EvTripController.SOC_WAIT_MS), src.waits)
        assertEquals(12_000L, EvTripController.SOC_WAIT_MS)
        src.answer.complete(LiveVehicle(1.0, false))                   // exactly 100 percent is accepted
        val s = c.state.value
        assertEquals(EvPhase.PREVIEW, s.phase)
        assertEquals(SocSource.LIVE, s.socSource)
        assertEquals(1.0, s.startSocFrac!!, 1e-9)
    }

    @Test
    fun noSocWithinTheWaitFallsBackToTheManualQuestion() {
        val src = WaitingSource()
        val c = controller(liveSource = src)
        c.prepare(dest, null)
        src.answer.complete(null)
        assertEquals(EvPhase.NEEDS_SOC, c.state.value.phase)
        assertEquals("one retry of the wait before the user is asked", listOf(EvTripController.SOC_WAIT_MS, EvTripController.SOC_RETRY_WAIT_MS), src.waits)
        c.setManualSoc(80.0)                                           // typing it plans without another wait
        assertEquals(EvPhase.PREVIEW, c.state.value.phase)
        assertEquals(2, src.waits.size)
    }

    @Test
    fun aFreshSocAtOnceNeedsNoWaitAndModeChangesNeverWait() {
        val src = object : LiveVehicleSource {
            var waits = 0
            override fun current(): LiveVehicle? = live
            override suspend fun awaitCurrent(timeoutMs: Long): LiveVehicle? { waits++; return null }
        }
        val c = controller(liveSource = src)
        c.prepare(dest, null)
        live = null
        c.setMode(PlanMode.FEWEST_STOPS)                               // the preview re-plans without a read
        assertEquals(0, src.waits)
    }

    private class RecordingPlanner : Planner() {
        val modes = ArrayList<PlanMode>()
        val socs = ArrayList<Double>()
        val caps = ArrayList<Double?>()
        override fun plan(route: Route, source: ChargerSource, options: PlanOptions): PlanResult {
            modes += options.mode
            socs += options.startSocFrac
            caps += options.maxChargeFrac
            homePrices += options.homePriceEurPerKwh
            return super.plan(route, source, options)
        }
        val homePrices = ArrayList<Double?>()
    }

    @Test
    fun theHomePriceReachesThePlannerAndPricesTheBatteryUsed() {
        val rec = RecordingPlanner()
        val c = controller(planner = rec, homePrice = 0.28)
        c.prepare(dest, null)
        assertEquals(listOf<Double?>(0.28), rec.homePrices)
        val t = c.state.value.plan!!.totals
        assertEquals(0.28, t.energyPriceEurPerKwh, 1e-9)
        assertEquals(EnergyPriceSource.HOME, t.energyPriceSource)
        val none = RecordingPlanner()
        controller(planner = none).prepare(dest, null)
        assertEquals(listOf<Double?>(null), none.homePrices)
    }

    @Test
    fun theMaximumChargeSettingReachesThePlanner() {
        val rec = RecordingPlanner()
        controller(planner = rec, maxCharge = 0.9).prepare(dest, null)
        assertEquals(listOf<Double?>(0.9), rec.caps)
        val none = RecordingPlanner()
        controller(planner = none).prepare(dest, null)
        assertEquals(listOf<Double?>(null), none.caps)
    }

    @Test
    fun cheapestIsTheFirstAndTheDefaultOption() {
        assertEquals(PlanMode.CHEAPEST, PlanMode.ordered.first())
        assertEquals(listOf(PlanMode.CHEAPEST, PlanMode.FASTEST, PlanMode.FEWEST_STOPS), PlanMode.ordered)
        assertEquals(PlanMode.CHEAPEST, EvTripState().mode)
        val rec = RecordingPlanner()
        val c = controller(planner = rec)
        c.prepare(dest, null)
        assertEquals(PlanMode.CHEAPEST, c.state.value.mode)
        assertEquals(listOf(PlanMode.CHEAPEST), rec.modes)
    }

    @Test
    fun theSelectedModeReachesThePlannerEvenWithoutFreshLiveData() {
        val rec = RecordingPlanner()
        val c = controller(planner = rec)
        c.prepare(dest, null)
        live = null                                                    // request-driven polling: nothing fresh any more
        c.setMode(PlanMode.FASTEST)
        assertEquals(EvPhase.PREVIEW, c.state.value.phase)
        assertTrue(c.state.value.hasPlan)
        c.setMode(PlanMode.FEWEST_STOPS)
        assertEquals(listOf(PlanMode.CHEAPEST, PlanMode.FASTEST, PlanMode.FEWEST_STOPS), rec.modes)
        assertEquals("the same SOC every time", 1, rec.socs.distinct().size)
        assertEquals(PlanMode.FEWEST_STOPS, c.state.value.mode)
        assertEquals(1, engine.calls)
    }

    @Test
    fun theSelectionIsKeptWhenTheScreenIsLeftAndOpenedAgain() {
        val rec = RecordingPlanner()
        val c = controller(planner = rec)
        c.prepare(dest, "A")
        c.setMode(PlanMode.FASTEST)
        c.cancel()
        assertEquals(PlanMode.FASTEST, c.state.value.mode)
        c.prepare(dest, "B")
        assertEquals(PlanMode.FASTEST, c.state.value.mode)
        assertEquals(PlanMode.FASTEST, rec.modes.last())
    }

    @Test
    fun aModeChosenWhilePlanningIsNotLost() {
        val src = WaitingSource()
        val rec = RecordingPlanner()
        val c = controller(liveSource = src, planner = rec)
        c.prepare(dest, null)                                          // waits for the SOC
        c.setMode(PlanMode.FEWEST_STOPS)
        src.answer.complete(LiveVehicle(0.6, false))
        assertEquals(PlanMode.FEWEST_STOPS, c.state.value.mode)
        assertEquals(PlanMode.FEWEST_STOPS, rec.modes.last())
        assertEquals(EvPhase.PREVIEW, c.state.value.phase)
    }

    // ---- the manual SOC prompt offers the last known SOC with its age, never as live (2026-12-14) ----

    private class KnownSource(val known: LastKnownSoc?) : LiveVehicleSource {
        override fun current(): LiveVehicle? = null
        override fun lastKnown(): LastKnownSoc? = known
    }

    @Test
    fun theManualPromptCarriesTheLastKnownSocAndItsAgeButPlansNothingWithIt() {
        val c = controller(liveSource = KnownSource(LastKnownSoc(0.64, 1_700_000_000_000L)))
        c.prepare(dest, null)
        val s = c.state.value
        assertEquals(EvPhase.NEEDS_SOC, s.phase)
        assertEquals(0.64, s.lastKnownSocFrac!!, 1e-9)
        assertEquals(1_700_000_000_000L, s.lastKnownAtWallMs)
        assertNull("not used as live: no plan, no start SOC", s.plan)
        assertNull(s.startSocFrac)
        assertEquals(SocSource.MANUAL, s.socSource)
        c.start()
        assertTrue("cannot start without the user's confirmation", nav.starts.isEmpty())
        c.setManualSoc(60.0)                                           // the user's value counts
        assertEquals(SocSource.MANUAL, c.state.value.socSource)
        assertEquals(0.6, c.state.value.startSocFrac!!, 1e-9)
    }

    @Test
    fun usingTheLastKnownSocPlansWithTheWideMarginAndLabelsItLastKnown() {
        val c = controller(liveSource = KnownSource(LastKnownSoc(0.64, 1_700_000_000_000L)))
        c.prepare(dest, null)
        assertEquals(EvPhase.NEEDS_SOC, c.state.value.phase)
        c.useLastKnownSoc()
        val s = c.state.value
        assertEquals(EvPhase.PREVIEW, s.phase)
        assertEquals(SocSource.LAST_KNOWN, s.socSource)
        assertEquals(0.64, s.startSocFrac!!, 1e-9)
        assertEquals(1_700_000_000_000L, s.usedLastKnownAtWallMs)
        assertNull("not live: no live age", s.socAgeMs)
        assertTrue("wide manual margin applies", s.plan!!.warnings.any { it.code == WarningCode.SOC_MANUAL })
    }

    @Test
    fun useLastKnownWithoutAValueIsIgnored() {
        val c = controller(liveSource = KnownSource(null))
        c.prepare(dest, null)
        c.useLastKnownSoc()
        assertEquals(EvPhase.NEEDS_SOC, c.state.value.phase)
    }

    @Test
    fun aTypedValueAfterTheLastKnownPickIsLabelledManual() {
        val c = controller(liveSource = KnownSource(LastKnownSoc(0.64, 1_700_000_000_000L)))
        c.prepare(dest, null)
        c.useLastKnownSoc()
        c.setManualSoc(55.0)
        assertEquals(SocSource.MANUAL, c.state.value.socSource)
        assertNull(c.state.value.usedLastKnownAtWallMs)
    }

    // The source of a car whose SOC arrives late: first nothing, then a live value
    private class LateSource(val known: LastKnownSoc?) : LiveVehicleSource {
        var value: LiveVehicle? = null
        override fun current(): LiveVehicle? = value
        override fun lastKnown(): LastKnownSoc? = known
    }

    @Test
    fun aLiveValueThatBecameFreshWinsOverTheLastKnownAndOverTheTypedPick() {
        val src = LateSource(LastKnownSoc(0.64, 1_700_000_000_000L))
        val c = controller(liveSource = src)
        c.prepare(dest, null)
        c.useLastKnownSoc()
        assertEquals(SocSource.LAST_KNOWN, c.state.value.socSource)
        src.value = LiveVehicle(0.5, false, ageMs = 90_000L)
        c.setMode(PlanMode.FEWEST_STOPS)                               // a recalculation reads the newest live value
        val s = c.state.value
        assertEquals(SocSource.LIVE, s.socSource)
        assertEquals(0.5, s.startSocFrac!!, 1e-9)
        assertEquals(90_000L, s.socAgeMs)
    }

    @Test
    fun theNewestLiveValueReplacesAnOlderLiveOneOfTheSamePreview() {
        val src = LateSource(null)
        src.value = LiveVehicle(0.6, false)
        val c = controller(liveSource = src)
        c.prepare(dest, null)
        assertEquals(0.6, c.state.value.startSocFrac!!, 1e-9)
        src.value = LiveVehicle(0.55, false)
        c.setMode(PlanMode.FEWEST_STOPS)
        assertEquals(0.55, c.state.value.startSocFrac!!, 1e-9)
        src.value = null                                               // the adapter sleeps again: the last live value of this preview is reused
        c.setMode(PlanMode.FASTEST)
        assertEquals(0.55, c.state.value.startSocFrac!!, 1e-9)
        assertEquals(SocSource.LIVE, c.state.value.socSource)
        now += EvTripController.LAST_LIVE_MAX_AGE_MS + 1               // too old now: the user is asked
        c.setMode(PlanMode.CHEAPEST)
        assertEquals(EvPhase.NEEDS_SOC, c.state.value.phase)
    }

    @Test
    fun mockDataStaysMarkedMockAndIsNeverLastKnown() {
        val src = LateSource(null)
        src.value = LiveVehicle(0.6, true)
        val c = controller(liveSource = src)
        c.prepare(dest, null)
        assertEquals(SocSource.LIVE_MOCK, c.state.value.socSource)
        assertNull(c.state.value.usedLastKnownAtWallMs)
    }

    @Test
    fun noLastKnownSocLeavesThePromptEmpty() {
        val c = controller(liveSource = KnownSource(null))
        c.prepare(dest, null)
        assertEquals(EvPhase.NEEDS_SOC, c.state.value.phase)
        assertNull(c.state.value.lastKnownSocFrac)
        assertNull(c.state.value.lastKnownAtWallMs)
    }
}
