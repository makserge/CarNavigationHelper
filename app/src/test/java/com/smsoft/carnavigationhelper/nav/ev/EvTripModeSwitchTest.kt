package com.smsoft.carnavigationhelper.nav.ev

import com.smsoft.carnavigationhelper.nav.Maneuver
import com.smsoft.carnavigationhelper.nav.NavLanguage
import com.smsoft.carnavigationhelper.nav.NavigationState
import com.smsoft.carnavigationhelper.nav.Route
import com.smsoft.carnavigationhelper.nav.RoutePoint
import com.smsoft.carnavigationhelper.nav.RouteResult
import com.smsoft.carnavigationhelper.nav.RoutingEngine
import com.smsoft.carnavigationhelper.nav.Speaker
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.ceil
import kotlin.math.min

/**
 * E1: choosing another plan type stops the calculation that runs (cancelled, nothing stale is written) and starts the chosen one.
 * E2: the route and the charger lookups are shared by the plan types; the stage text follows the work.
 */
class EvTripModeSwitchTest {
    private fun kmOf(p: RoutePoint) = (p.lat - 48.0) * RouteIndex.M_PER_DEG / 1000.0

    private fun routeKm(from: Double, to: Double): Route {
        val n = ceil(to - from).toInt().coerceAtLeast(1)
        val shape = (0..n).map { EvFixtures.pointAt(min(from + it, to)) }
        val len = (to - from) * 1000.0
        val m = Maneuver(10, "Continue", null, null, emptyList(), len, len / (100.0 / 3.6), 0, n)
        return Route(shape, listOf(m), len, len / (100.0 / 3.6))
    }

    private class CountingEngine(val test: EvTripModeSwitchTest) : RoutingEngine {
        val calls = AtomicInteger()
        override suspend fun route(from: RoutePoint, to: RoutePoint, language: NavLanguage): RouteResult {
            calls.incrementAndGet()
            return RouteResult.Ok(test.routeKm(test.kmOf(from), test.kmOf(to)))
        }
    }

    private class IdleNav : EvNavigation {
        override val state: StateFlow<NavigationState> = MutableStateFlow(NavigationState.Idle)
        override fun start(destination: RoutePoint) {}
        override fun stop() {}
        override suspend fun currentPosition(): RoutePoint? = EvFixtures.pointAt(0.0)
    }

    private class QuietSpeaker : Speaker {
        override fun speak(text: String, language: NavLanguage) {}
        override fun stop() {}
        override fun isVoiceAvailable(language: NavLanguage) = true
        override fun release() {}
        override fun setTripActive(source: String, active: Boolean) {}
        override fun prepare(texts: List<String>, language: NavLanguage) {}
    }

    private val job = Job()
    private val scope = CoroutineScope(Dispatchers.Unconfined + job)
    private val engine = CountingEngine(this)
    private val dest = EvFixtures.pointAt(400.0)
    private val chargers = CountingChargerSource(InMemoryChargerSource((1..13).map { EvFixtures.charger("c${it * 30}", it * 30.0, kw = 150.0) }))

    @After
    fun tearDown() {
        scope.cancel()
    }

    private fun controller(planner: Planner, compute: kotlin.coroutines.CoroutineContext, live: LiveVehicleSource = LiveVehicleSource { LiveVehicle(0.6, false) }) = EvTripController(
        engine = engine, chargers = chargers, navigation = IdleNav(), speaker = QuietSpeaker(), language = { NavLanguage.ENGLISH },
        live = live, operatorPrefs = { OperatorPreferences.NONE }, vehicle = { VehicleProfile.id3Pro77() },
        scope = scope, planner = planner, computeContext = compute, clock = { 1_000_000L },
    )

    private fun until(ms: Long = 5000, cond: () -> Boolean): Boolean {
        val end = System.currentTimeMillis() + ms
        while (System.currentTimeMillis() < end) { if (cond()) return true; Thread.sleep(5) }
        return cond()
    }

    /** A planner that runs until released; [cooperative] ones leave at the first checkpoint after the cancel. */
    private class GatedPlanner(val cooperative: Boolean) : Planner() {
        val started = CopyOnWriteArrayList<PlanMode>()
        val finished = CopyOnWriteArrayList<PlanMode>()
        val stoppedByHook = CopyOnWriteArrayList<PlanMode>()
        val gate = CountDownLatch(1)
        @Volatile var gateMode: PlanMode? = PlanMode.CHEAPEST

        override fun plan(route: Route, source: ChargerSource, options: PlanOptions): PlanResult {
            started += options.mode
            if (options.mode == gateMode) {
                try {
                    while (!gate.await(5, TimeUnit.MILLISECONDS)) if (cooperative) options.hooks.cancel()
                } catch (e: kotlinx.coroutines.CancellationException) {
                    stoppedByHook += options.mode
                    throw e
                }
            }
            // A planner that ignores the checkpoints runs to its end
            val r = super.plan(route, source, if (cooperative) options else options.copy(hooks = PlanHooks.NONE))
            finished += options.mode
            // The type is visible in the result, to tell a stale result from the right one
            return r.copy(warnings = r.warnings + PlanWarning(WarningCode.TIGHT_PLAN, "mode=${options.mode}"))
        }
    }

    private fun EvTripController.shownMode(): String? =
        state.value.warnings.firstOrNull { it.message.startsWith("mode=") }?.message

    @Test
    fun switchingWhileACalculationRunsStopsItAndStartsTheSelectedOne() {
        val planner = GatedPlanner(cooperative = true)
        val c = controller(planner, Dispatchers.Default)
        c.prepare(dest, null)
        assertTrue(until { planner.started.contains(PlanMode.CHEAPEST) })
        assertEquals(EvPhase.PLANNING, c.state.value.phase)

        c.setMode(PlanMode.FASTEST)
        assertEquals(PlanMode.FASTEST, c.state.value.mode)
        assertTrue("the selected one runs", until { c.state.value.phase == EvPhase.PREVIEW })
        assertEquals("mode=FASTEST", c.shownMode())
        assertTrue("the old calculation reaches its checkpoint", until { planner.stoppedByHook.isNotEmpty() })
        assertEquals("the running calculation was stopped at its checkpoint", listOf(PlanMode.CHEAPEST), planner.stoppedByHook.toList())
        assertFalse("the stopped one never finished", planner.finished.contains(PlanMode.CHEAPEST))
        assertEquals(1, engine.calls.get())
    }

    @Test
    fun aStaleResultNeverOverwritesTheNewOne() {
        // The old calculation does not look at its checkpoints and finishes after the new one: its result is dropped
        val planner = GatedPlanner(cooperative = false)
        val c = controller(planner, Dispatchers.Default)
        val longLived = job.children.toSet()                           // the controller's own collectors
        c.prepare(dest, null)
        assertTrue(until { planner.started.contains(PlanMode.CHEAPEST) })
        c.setMode(PlanMode.FEWEST_STOPS)
        assertTrue(until { c.state.value.phase == EvPhase.PREVIEW })
        assertEquals("mode=FEWEST_STOPS", c.shownMode())
        planner.gate.countDown()                                       // now the old one completes
        assertTrue(until { planner.finished.contains(PlanMode.CHEAPEST) })
        // every launched calculation has ended, so the stale result has been handled (and dropped); no timing guess
        assertTrue(until { job.children.none { it !in longLived && it.isActive } })
        assertEquals(PlanMode.FEWEST_STOPS, c.state.value.mode)
        assertEquals(EvPhase.PREVIEW, c.state.value.phase)
        assertEquals("mode=FEWEST_STOPS", c.shownMode())
    }

    @Test
    fun severalQuickSwitchesEndWithTheLastSelection() {
        val planner = GatedPlanner(cooperative = true)
        planner.gateMode = null
        val c = controller(planner, Dispatchers.Default)
        c.prepare(dest, null)
        assertTrue(until { c.state.value.phase == EvPhase.PREVIEW })
        for (m in listOf(PlanMode.FASTEST, PlanMode.FEWEST_STOPS, PlanMode.CHEAPEST, PlanMode.FASTEST)) c.setMode(m)
        assertTrue(until { c.state.value.phase == EvPhase.PREVIEW && c.shownMode() == "mode=FASTEST" })
        assertEquals(PlanMode.FASTEST, c.state.value.mode)
        assertNotNull(c.state.value.plan)
    }

    @Test
    fun theThreePlanTypesShareTheRouteAndTheChargerLookups() {
        val c = controller(Planner(), Dispatchers.Unconfined)
        c.prepare(dest, null)
        assertEquals(EvPhase.PREVIEW, c.state.value.phase)
        c.setMode(PlanMode.FASTEST)
        c.setMode(PlanMode.FEWEST_STOPS)
        c.setMode(PlanMode.CHEAPEST)
        c.setMode(PlanMode.FASTEST)
        assertEquals("one routing call for the trip", 1, engine.calls.get())
        assertEquals("one corridor lookup for the trip", 1, chargers.lookups)
        assertTrue(c.state.value.hasPlan)
    }

    @Test
    fun theSelectedChipIsTheSelectedModeAlsoWhilePlanning() {
        val planner = GatedPlanner(cooperative = true)
        val c = controller(planner, Dispatchers.Default)
        c.prepare(dest, null)
        assertTrue(until { planner.started.contains(PlanMode.CHEAPEST) })
        planner.gateMode = PlanMode.FASTEST
        c.setMode(PlanMode.FASTEST)
        assertEquals(PlanMode.FASTEST, c.state.value.mode)
        assertEquals(EvPhase.PLANNING, c.state.value.phase)
        assertNull("the old plan is not shown for the new type", c.state.value.plan)
        c.setMode(PlanMode.FEWEST_STOPS)
        assertEquals(PlanMode.FEWEST_STOPS, c.state.value.mode)
        assertTrue(until { c.state.value.phase == EvPhase.PREVIEW })
        assertEquals("mode=FEWEST_STOPS", c.shownMode())
    }

    @Test
    fun theBatteryReadRunsWhileTheRouteIsFetchedAndSurvivesASwitch() {
        val answer = CompletableDeferred<LiveVehicle?>()
        var waits = 0
        val src = object : LiveVehicleSource {
            override fun current(): LiveVehicle? = null
            override suspend fun awaitCurrent(timeoutMs: Long): LiveVehicle? { waits++; return answer.await() }
        }
        val planner = GatedPlanner(cooperative = true)
        planner.gateMode = null
        val c = controller(planner, Dispatchers.Unconfined, src)
        c.prepare(dest, null)
        assertEquals("the read started with the trip, not after the route", 1, waits)
        assertEquals(EvPhase.PLANNING, c.state.value.phase)
        assertEquals(EvStage.SOC, c.state.value.stage)
        c.setMode(PlanMode.FASTEST)                                    // the calculation restarts, the read goes on
        assertEquals(1, waits)
        assertEquals(EvPhase.PLANNING, c.state.value.phase)
        answer.complete(LiveVehicle(0.6, false))
        assertEquals(EvPhase.PREVIEW, c.state.value.phase)
        assertEquals(listOf(PlanMode.FASTEST), planner.started.toList())
        assertEquals(1, waits)
    }

    @Test
    fun theStageNamesTheWorkAndEndsWithThePlan() {
        val seen = CopyOnWriteArrayList<EvStage?>()
        lateinit var c: EvTripController
        val planner = object : Planner() {
            override fun plan(route: Route, source: ChargerSource, options: PlanOptions): PlanResult {
                // what the sheet shows at the moment the planner works: set through the hook, while the phase is PLANNING
                options.hooks.stage(EvStage.CHARGERS)
                seen += c.state.value.stage
                options.hooks.stage(EvStage.STOPS)
                seen += c.state.value.stage
                return super.plan(route, source, options)
            }
        }
        c = controller(planner, Dispatchers.Unconfined)
        c.prepare(dest, null)
        assertEquals(listOf<EvStage?>(EvStage.CHARGERS, EvStage.STOPS), seen.toList())
        assertEquals(EvPhase.PREVIEW, c.state.value.phase)
        assertNull("no stage text once the plan is shown", c.state.value.stage)
    }
}
