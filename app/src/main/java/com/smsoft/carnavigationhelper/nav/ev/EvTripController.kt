package com.smsoft.carnavigationhelper.nav.ev

import com.smsoft.carnavigationhelper.nav.AudioPathPolicy
import com.smsoft.carnavigationhelper.nav.DistancePhrases
import com.smsoft.carnavigationhelper.nav.NavLanguage
import com.smsoft.carnavigationhelper.nav.NavigationState
import com.smsoft.carnavigationhelper.nav.Route
import com.smsoft.carnavigationhelper.nav.RouteResult
import com.smsoft.carnavigationhelper.nav.RoutePoint
import com.smsoft.carnavigationhelper.nav.RoutingEngine
import com.smsoft.carnavigationhelper.nav.Speaker
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.coroutines.CoroutineContext
import kotlin.math.roundToInt

/** The part of the own navigation the EV trip needs (the real one is the NavigationController). */
interface EvNavigation {
    val state: StateFlow<NavigationState>
    fun start(destination: RoutePoint)
    fun stop()
    suspend fun currentPosition(): RoutePoint?
}

/** SOC (fraction 0..1) and outside temperature of the car right now. [isMock] marks simulated data. */
data class LiveVehicle(val socFrac: Double, val isMock: Boolean, val outsideTempC: Double? = null)

/** Gives fresh vehicle data, or null when there is none (no link, stale, invalid): the user then types the SOC. */
fun interface LiveVehicleSource {
    fun current(): LiveVehicle?
}

enum class EvPhase {
    IDLE,

    /** Route and plan are being computed. */
    PLANNING,

    /** No usable SOC: waiting for the manual value. */
    NEEDS_SOC,

    /** A plan (or its failure) is shown, waiting for Start. */
    PREVIEW,

    /** Driving a leg. */
    NAVIGATING,

    /** Arrived at a charging stop, waiting for "Continue". */
    AT_STOP,

    /** Arrived at the destination. */
    DONE,
}

enum class SocSource { LIVE, LIVE_MOCK, MANUAL }

/** Messages that are not plan warnings. The UI maps them to texts. */
enum class EvNotice { NO_LOCATION, NO_ROUTE, NO_TILES, ROUTE_FAILED, NO_CHARGER_DATA, REPLANNED_SOC, REPLANNED_ROUTE, REPLAN_FAILED }

data class EvTripState(
    val phase: EvPhase = EvPhase.IDLE,
    val destination: RoutePoint? = null,
    val destinationName: String? = null,
    val mode: PlanMode = PlanMode.FASTEST,
    val plan: PlanResult? = null,
    /** Index of the current leg: 0 until the first stop, [PlanResult.stops] size for the last leg. */
    val currentLeg: Int = 0,
    val nextStop: PlanStop? = null,
    /** Distance to [nextStop] while driving to it, else null. */
    val nextStopDistanceM: Double? = null,
    val warnings: List<PlanWarning> = emptyList(),
    val notices: List<EvNotice> = emptyList(),
    val socSource: SocSource = SocSource.MANUAL,
    /** SOC the plan starts with (fraction), null before planning. */
    val startSocFrac: Double? = null,
    val replanCount: Int = 0,
) {
    val hasPlan: Boolean get() = plan?.ok == true
}

/**
 * EV trip on top of the own navigation (design section 6): plans with the [Planner] from the current position, then
 * drives one leg at a time with [EvNavigation.start] (stop 1, stop 2, ... destination) and replans when the real SOC is more
 * than [deviationFrac] below the plan, or when the route was left (the navigation re-routed the leg).
 *
 * Flow: [prepare] -> PLANNING -> NEEDS_SOC (no live SOC; [setManualSoc]) or PREVIEW -> [start] -> NAVIGATING <-> AT_STOP
 * ([continueTrip]) -> DONE. [cancel] ends it from any phase.
 */
class EvTripController(
    private val engine: RoutingEngine,
    private val chargers: ChargerSource,
    private val navigation: EvNavigation,
    private val speaker: Speaker,
    private val language: suspend () -> NavLanguage,
    private val live: LiveVehicleSource,
    private val operatorPrefs: suspend () -> OperatorPreferences,
    private val vehicle: suspend () -> VehicleProfile,
    private val scope: CoroutineScope,
    private val planner: Planner = Planner(),
    /** Context of the planner run (the planner and the charger queries are blocking). */
    private val computeContext: CoroutineContext = kotlinx.coroutines.Dispatchers.Default,
    private val clock: () -> Long = System::currentTimeMillis,
    private val chargerDataAvailable: () -> Boolean = { true },
    private val deviationFrac: Double = DEVIATION_FRAC,
    /** Minimum time between two replans. */
    private val replanIntervalMs: Long = 60_000L,
) {
    private val mutable = MutableStateFlow(EvTripState())
    val state: StateFlow<EvTripState> = mutable.asStateFlow()

    private var baseRoute: Route? = null
    private var manualSoc: Double? = null
    private var job: Job? = null

    // Current leg bookkeeping
    private var legRoute: Route? = null
    private var legSawActive = false
    private var replanning = false
    private var lastReplanMs: Long? = null
    private var lastProgressFrac = 0.0

    init {
        scope.launch { navigation.state.collect { onNavState(it) } }
        // Driving a leg keeps the audio path awake, like a navigation does. Not the charging stop, not a navigation error
        // that nobody dismissed ([EvAudioHold]); the grace period after the hold covers the prompt at the stop
        scope.launch {
            combine(state, navigation.state) { s, n -> EvAudioHold.active(s.phase, n) }
                .collect { speaker.setTripActive(AudioPathPolicy.SOURCE_EV, it) }
        }
    }

    // ------------------------------------------------------------------ preview

    /** Starts planning a trip to [destination]. Keeps the last chosen mode. */
    fun prepare(destination: RoutePoint, name: String? = null) {
        job?.cancel()
        resetTrip()
        manualSoc = null
        baseRoute = null
        mutable.value = EvTripState(
            phase = EvPhase.PLANNING, destination = destination, destinationName = name, mode = mutable.value.mode,
        )
        job = scope.launch {
            val pos = navigation.currentPosition()
            if (pos == null) {
                mutable.value = mutable.value.copy(phase = EvPhase.PREVIEW, notices = listOf(EvNotice.NO_LOCATION))
                return@launch
            }
            val route = fetchRoute(pos, destination) ?: return@launch
            baseRoute = route
            computePlan()
        }
    }

    fun setMode(mode: PlanMode) {
        if (mutable.value.phase != EvPhase.PREVIEW && mutable.value.phase != EvPhase.NEEDS_SOC) return
        mutable.value = mutable.value.copy(mode = mode)
        if (baseRoute != null && mutable.value.phase == EvPhase.PREVIEW) {
            job?.cancel()
            job = scope.launch { computePlan() }
        }
    }

    /** The SOC typed by the user in percent (1..100). Plans, or plans again. Invalid values are ignored. */
    fun setManualSoc(percent: Double) {
        if (!percent.isFinite() || percent < 1.0 || percent > 100.0) return
        val ph = mutable.value.phase
        if (ph != EvPhase.PREVIEW && ph != EvPhase.NEEDS_SOC) return
        manualSoc = percent / 100.0
        if (baseRoute != null) {
            mutable.value = mutable.value.copy(phase = EvPhase.PLANNING)
            job?.cancel()
            job = scope.launch { computePlan() }
        }
    }

    /** Starts driving the plan (only from a successful preview). */
    fun start() {
        val s = mutable.value
        if (s.phase != EvPhase.PREVIEW || !s.hasPlan) return
        replanCountReset()
        speakTripStart(s)
        startLeg(0)
    }

    /** From a charging stop: drive on to the next stop or the destination. */
    fun continueTrip() {
        if (mutable.value.phase != EvPhase.AT_STOP) return
        startLeg(mutable.value.currentLeg + 1)
    }

    /** Ends the trip or the preview; a running navigation is stopped. */
    fun cancel() {
        val ph = mutable.value.phase
        job?.cancel()
        val driving = ph == EvPhase.NAVIGATING || ph == EvPhase.AT_STOP || ph == EvPhase.DONE
        resetTrip()
        mutable.value = EvTripState(mode = mutable.value.mode)
        if (driving) navigation.stop()
    }

    // ------------------------------------------------------------------ planning

    private suspend fun fetchRoute(from: RoutePoint, to: RoutePoint): Route? {
        val lang = language()
        return when (val r = engine.route(from, to, lang)) {
            is RouteResult.Ok -> r.route
            RouteResult.NoRoute -> fail(EvNotice.NO_ROUTE)
            RouteResult.NoTiles -> fail(EvNotice.NO_TILES)
            is RouteResult.Failed -> fail(EvNotice.ROUTE_FAILED)
        }
    }

    private fun fail(n: EvNotice): Route? {
        mutable.value = mutable.value.copy(phase = EvPhase.PREVIEW, plan = null, notices = listOf(n))
        return null
    }

    /** Plans on [baseRoute] with the live or manual SOC. */
    private suspend fun computePlan() {
        val route = baseRoute ?: return
        val lv = live.current()
        val soc: Double
        val source: SocSource
        if (lv != null) {
            soc = lv.socFrac
            source = if (lv.isMock) SocSource.LIVE_MOCK else SocSource.LIVE
        } else if (manualSoc != null) {
            soc = manualSoc!!
            source = SocSource.MANUAL
        } else {
            mutable.value = mutable.value.copy(phase = EvPhase.NEEDS_SOC, socSource = SocSource.MANUAL, plan = null, notices = emptyList())
            return
        }
        val mode = mutable.value.mode
        val result = runPlan(route, soc, source == SocSource.MANUAL, lv?.outsideTempC, mode)
        val notices = ArrayList<EvNotice>()
        // A directory listing: not on the main thread
        if (!withContext(computeContext) { chargerDataAvailable() }) notices += EvNotice.NO_CHARGER_DATA
        mutable.value = mutable.value.copy(
            phase = EvPhase.PREVIEW, plan = result, socSource = source, startSocFrac = soc,
            warnings = result.warnings, notices = notices, currentLeg = 0, nextStop = result.stops.firstOrNull(),
        )
    }

    private suspend fun runPlan(
        route: Route, soc: Double, manual: Boolean, tempC: Double?, mode: PlanMode,
    ): PlanResult {
        val prefs = operatorPrefs()
        val v = vehicle()
        val options = PlanOptions(
            startSocFrac = (if (soc.isFinite()) soc.coerceIn(0.01, 1.0) else Double.NaN), vehicle = v, mode = mode, tempC = tempC, socIsManual = manual, prefs = prefs,
        )
        return withContext(computeContext) { planner.plan(route, chargers, options) }
    }

    // ------------------------------------------------------------------ driving

    private fun resetTrip() {
        legRoute = null
        legSawActive = false
        replanning = false
        lastReplanMs = null
        lastProgressFrac = 0.0
    }

    private fun replanCountReset() {
        mutable.value = mutable.value.copy(replanCount = 0)
        lastReplanMs = null
    }

    private fun legTarget(plan: PlanResult, leg: Int, destination: RoutePoint): RoutePoint =
        plan.stops.getOrNull(leg)?.charger?.location ?: destination

    private fun startLeg(leg: Int, announce: Boolean = true) {
        val s = mutable.value
        val plan = s.plan ?: return
        val dest = s.destination ?: return
        val stop = plan.stops.getOrNull(leg)
        legRoute = null
        legSawActive = false
        lastProgressFrac = 0.0
        navigation.start(legTarget(plan, leg, dest))
        mutable.value = s.copy(
            phase = EvPhase.NAVIGATING, currentLeg = leg, nextStop = stop,
            nextStopDistanceM = null,
        )
        if (announce && stop != null) scope.launch { speaker.speak(EvSpeech.nextStop(stop, null, language()), language()) }
    }

    private fun onNavState(nav: NavigationState) {
        val s = mutable.value
        when (s.phase) {
            EvPhase.NAVIGATING -> navigating(s, nav)
            EvPhase.AT_STOP, EvPhase.DONE -> if (nav is NavigationState.Idle) {
                // The user left with the stop button of the navigation banner
                resetTrip()
                mutable.value = EvTripState(mode = s.mode)
            }
            else -> {}
        }
    }

    private fun navigating(s: EvTripState, nav: NavigationState) {
        when (nav) {
            NavigationState.Idle -> if (legSawActive) {
                resetTrip()
                mutable.value = EvTripState(mode = s.mode)
            }
            NavigationState.Routing -> legSawActive = true
            is NavigationState.Error -> legSawActive = true
            NavigationState.Arrived -> {
                legSawActive = true
                onLegArrived(s)
            }
            is NavigationState.Navigating -> {
                legSawActive = true
                if (legRoute == null) legRoute = nav.route
                val remaining = nav.nav.distanceRemainingMeters
                val progress = nav.nav.progressMeters
                val total = progress + remaining
                lastProgressFrac = if (total > 0.0) (progress / total).coerceIn(0.0, 1.0) else 0.0
                val dist = if (s.nextStop != null) remaining else null
                if (dist != s.nextStopDistanceM) mutable.value = s.copy(nextStopDistanceM = dist)
                checkReplan(nav)
            }
        }
    }

    private fun onLegArrived(s: EvTripState) {
        val stop = s.plan?.stops?.getOrNull(s.currentLeg)
        if (stop != null) {
            mutable.value = s.copy(phase = EvPhase.AT_STOP, nextStopDistanceM = null)
            scope.launch {
                val lang = language()
                speaker.speak(EvSpeech.atStop(stop, lang), lang)
            }
        } else {
            mutable.value = s.copy(phase = EvPhase.DONE, nextStop = null, nextStopDistanceM = null)
        }
    }

    /** SOC the plan expects at the current position of the leg (linear along the leg). */
    internal fun plannedSocNow(s: EvTripState = mutable.value): Double? {
        val leg = s.plan?.legs?.getOrNull(s.currentLeg) ?: return null
        return leg.startSocFrac - (leg.startSocFrac - leg.arrivalSocFrac) * lastProgressFrac
    }

    private fun checkReplan(nav: NavigationState.Navigating) {
        if (replanning) return
        val last = lastReplanMs
        val now = clock()
        if (last != null && now - last < replanIntervalMs) return
        val leftRoute = legRoute != null && nav.route !== legRoute
        var reason: EvNotice? = if (leftRoute) EvNotice.REPLANNED_ROUTE else null
        if (reason == null) {
            val lv = live.current()
            val planned = plannedSocNow()
            if (lv != null && planned != null && planned - lv.socFrac > deviationFrac) reason = EvNotice.REPLANNED_SOC
        }
        if (reason != null) replan(reason)
    }

    private fun replan(reason: EvNotice) {
        replanning = true
        val before = mutable.value
        job = scope.launch {
            try {
                val dest = before.destination ?: return@launch
                val pos = navigation.currentPosition() ?: return@launch
                val lv = live.current()
                val soc = lv?.socFrac ?: plannedSocNow(before) ?: before.startSocFrac ?: return@launch
                val route = fetchRouteQuiet(pos, dest)
                val result = if (route == null) null else try {
                    runPlan(route, soc, lv == null, lv?.outsideTempC, before.mode)
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (e: Exception) {
                    null
                }
                lastReplanMs = clock()
                if (result == null || !result.ok) {
                    mutable.value = mutable.value.copy(notices = listOf(EvNotice.REPLAN_FAILED))
                    // Keep driving; the leg route baseline moves on so a failed route-left check is not repeated every second
                    legRoute = (navigation.state.value as? NavigationState.Navigating)?.route ?: legRoute
                    return@launch
                }
                baseRoute = route
                mutable.value = mutable.value.copy(
                    plan = result, warnings = result.warnings, notices = listOf(reason), startSocFrac = soc,
                    replanCount = mutable.value.replanCount + 1,
                    socSource = lv?.let { if (it.isMock) SocSource.LIVE_MOCK else SocSource.LIVE } ?: SocSource.MANUAL,
                )
                startLeg(0, announce = false)
                val lang = language()
                speaker.speak(EvSpeech.replanned(reason, lang), lang)
                result.stops.firstOrNull()?.let { speaker.speak(EvSpeech.nextStop(it, null, lang), lang) }
            } finally {
                replanning = false
            }
        }
    }

    private suspend fun fetchRouteQuiet(from: RoutePoint, to: RoutePoint): Route? =
        (engine.route(from, to, language()) as? RouteResult.Ok)?.route

    private fun speakTripStart(s: EvTripState) {
        val n = s.plan?.stops?.size ?: return
        scope.launch {
            val lang = language()
            speaker.speak(EvSpeech.tripStart(n, lang), lang)
        }
    }

    companion object {
        /** Replan when the real SOC is this many percentage points (as a fraction) below the plan. */
        const val DEVIATION_FRAC = 0.08
    }
}

/** Spoken texts of the EV trip (English and German). */
object EvSpeech {
    /** A fraction as whole percent; NaN or infinity (a failed calculation) gives 0 instead of an exception. */
    internal fun percent(frac: Double): Int = if (frac.isFinite()) (frac * 100).roundToInt() else 0

    fun stopName(stop: PlanStop): String =
        stop.charger.name ?: stop.charger.operator ?: stop.charger.id

    fun tripStart(stops: Int, lang: NavLanguage): String = when (lang) {
        NavLanguage.ENGLISH -> when (stops) {
            0 -> "Trip without charging stops."
            1 -> "Trip with 1 charging stop."
            else -> "Trip with $stops charging stops."
        }
        NavLanguage.GERMAN -> when (stops) {
            0 -> "Fahrt ohne Ladestopp."
            1 -> "Fahrt mit 1 Ladestopp."
            else -> "Fahrt mit $stops Ladestopps."
        }
    }

    fun nextStop(stop: PlanStop, distanceM: Double?, lang: NavLanguage): String {
        val pct = percent(stop.arrivalSocFrac)
        return when (lang) {
            NavLanguage.ENGLISH -> {
                val d = distanceM?.let { " in " + DistancePhrases.amount(it, lang) }.orEmpty()
                "Next charging stop: ${stopName(stop)}$d, arrival about $pct percent."
            }
            NavLanguage.GERMAN -> {
                val d = distanceM?.let { " in " + DistancePhrases.amount(it, lang, dative = true) }.orEmpty()
                "Nächster Ladestopp: ${stopName(stop)}$d, Ankunft mit etwa $pct Prozent."
            }
        }
    }

    fun atStop(stop: PlanStop, lang: NavLanguage): String {
        val pct = percent(stop.departureSocFrac)
        val min = (if (stop.chargeMinutes.isFinite()) stop.chargeMinutes.roundToInt() else 0).coerceAtLeast(1)
        return when (lang) {
            NavLanguage.ENGLISH -> "Charge to $pct percent, about $min minutes."
            NavLanguage.GERMAN -> "Auf $pct Prozent laden, etwa $min Minuten."
        }
    }

    fun replanned(reason: EvNotice, lang: NavLanguage): String = when (lang) {
        NavLanguage.ENGLISH ->
            if (reason == EvNotice.REPLANNED_SOC) "Battery lower than planned. Charging stops recalculated."
            else "Route changed. Charging stops recalculated."
        NavLanguage.GERMAN ->
            if (reason == EvNotice.REPLANNED_SOC) "Akku niedriger als geplant. Ladestopps neu berechnet."
            else "Route geändert. Ladestopps neu berechnet."
    }
}
