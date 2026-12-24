package com.smsoft.carnavigationhelper.nav.ev

import com.smsoft.carnavigationhelper.nav.ActiveTripStore
import com.smsoft.carnavigationhelper.nav.AudioPathPolicy
import com.smsoft.carnavigationhelper.nav.DistancePhrases
import com.smsoft.carnavigationhelper.nav.LocationFix
import com.smsoft.carnavigationhelper.nav.NavLanguage
import com.smsoft.carnavigationhelper.nav.NavigationState
import com.smsoft.carnavigationhelper.nav.Route
import com.smsoft.carnavigationhelper.nav.RouteResult
import com.smsoft.carnavigationhelper.nav.RoutePoint
import com.smsoft.carnavigationhelper.nav.RoutingEngine
import com.smsoft.carnavigationhelper.nav.SavedTrip
import com.smsoft.carnavigationhelper.nav.Speaker
import com.smsoft.carnavigationhelper.nav.TripResume
import com.smsoft.carnavigationhelper.nav.events.Avoid
import com.smsoft.carnavigationhelper.nav.routeFrom
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.coroutines.CoroutineContext
import kotlin.math.roundToInt

/** The part of the own navigation the EV trip needs (the real one is the NavigationController). */
interface EvNavigation {
    val state: StateFlow<NavigationState>
    fun start(destination: RoutePoint)
    fun stop()
    suspend fun currentPosition(): RoutePoint?

    /** [start] for the same trip after a replan: closures it was already led around stay avoided. */
    fun startReplanned(destination: RoutePoint) = start(destination)

    /** The closures the running trip was led around, null for none. */
    val avoid: Avoid? get() = null

    /** [currentPosition] with speed and direction when they are known. */
    suspend fun currentFix(): LocationFix? = currentPosition()?.let { LocationFix(it, null, 0L) }

    /** [currentFix] after a restart, with a longer wait for a cold receiver. */
    suspend fun resumeFix(): LocationFix? = currentFix()
}

/** SOC (fraction 0..1) and outside temperature of the car right now. [isMock] marks simulated data. */
data class LiveVehicle(
    val socFrac: Double,
    val isMock: Boolean,
    val outsideTempC: Double? = null,
    /** Age of the SOC reading (on the wire plus since it arrived), ms. 0 = just read or unknown. */
    val ageMs: Long = 0L,
)

/**
 * The last good live SOC (never mock) with the wall-clock time it was read: kept while the app is unfocused and CAN is silent. It is an
 * ESTIMATE once old ([ageMs]); the first live value after a resume corrects it.
 */
data class LastKnownSoc(val socFrac: Double, val atWallMs: Long) {
    fun ageMs(nowWallMs: Long): Long = (nowWallMs - atWallMs).coerceAtLeast(0L)
}

/** Persists the [LastKnownSoc] across process restarts. */
interface LastSocStore {
    fun load(): LastKnownSoc?
    fun save(value: LastKnownSoc)
}

/** Gives fresh vehicle data, or null when there is none (no link, stale, invalid): the user then types the SOC. */
fun interface LiveVehicleSource {
    fun current(): LiveVehicle?

    /** The last fresh SOC ever seen (persisted), also while no live value exists (unfocused: CAN silent). Null when none. */
    fun lastKnown(): LastKnownSoc? = null

    /**
     * The planning read: [current] if there is fresh data, else ask the adapter for one short batch and wait at most [timeoutMs]
     * for a fresh SOC. The source must withdraw its request when it returns. Default: no wait.
     */
    suspend fun awaitCurrent(timeoutMs: Long): LiveVehicle? = current()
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

/** LAST_KNOWN: the user chose the last live value (old, not live): planned with the wide manual margin. */
enum class SocSource { LIVE, LIVE_MOCK, MANUAL, LAST_KNOWN }

/** Messages that are not plan warnings. The UI maps them to texts. */
enum class EvNotice {
    NO_LOCATION, NO_ROUTE, NO_TILES, ROUTE_FAILED, NO_CHARGER_DATA, REPLANNED_SOC, REPLANNED_ROUTE, REPLAN_FAILED,

    /** A replan used lowered reserves (tight plan). */
    REPLAN_TIGHT,

    /** A replan needs a stop above the user's charge limit (up to 100 %). */
    REPLAN_HIGH_CHARGE,

    /** A replan uses a slow AC charger. */
    REPLAN_AC_STOP,

    /** A replan found a route but no charger is reachable with the battery. */
    REPLAN_NO_CHARGER,
}

/** The notices of a replan, shown as the notice pill while driving (the others belong to the preview). */
val EvNotice.isReplanPill: Boolean
    get() = when (this) {
        EvNotice.REPLANNED_SOC, EvNotice.REPLANNED_ROUTE, EvNotice.REPLAN_FAILED,
        EvNotice.REPLAN_TIGHT, EvNotice.REPLAN_HIGH_CHARGE, EvNotice.REPLAN_AC_STOP, EvNotice.REPLAN_NO_CHARGER -> true
        else -> false
    }

/** The replan notices that expire by themselves; the failures stay until the next successful replan. */
val EvNotice.expires: Boolean
    get() = isReplanPill && this != EvNotice.REPLAN_FAILED && this != EvNotice.REPLAN_NO_CHARGER

data class EvTripState(
    val phase: EvPhase = EvPhase.IDLE,
    val destination: RoutePoint? = null,
    val destinationName: String? = null,
    val mode: PlanMode = PlanMode.DEFAULT,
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
    /** What the calculation is doing right now (PLANNING only), for the progress text. */
    val stage: EvStage? = null,
    /** NEEDS_SOC only: the last known live SOC (fraction) and the wall-clock time it was read. A suggestion for the manual field, never used as live. */
    val lastKnownSocFrac: Double? = null,
    val lastKnownAtWallMs: Long? = null,
    /** Age of the live SOC the plan started with (ms; LIVE and LIVE_MOCK), else null. */
    val socAgeMs: Long? = null,
    /** Wall-clock time the last-known SOC was read when [socSource] is LAST_KNOWN, so the sheet can show its age. */
    val usedLastKnownAtWallMs: Long? = null,
    /** The owner started it or drove on from a stop; false for a restored trip that goes on by itself. */
    val byOwner: Boolean = false,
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
    /** First and second wait for a live SOC at the start of a trip (the adapter may be asleep: it is asked twice before the user is). */
    private val socWaitMs: Long = SOC_WAIT_MS,
    private val socRetryWaitMs: Long = SOC_RETRY_WAIT_MS,
    /** The user's maximum charge target (fraction 0..1); null = the planner default. */
    private val maxChargeFrac: suspend () -> Double? = { null },
    /** The user's home electricity price (EUR/kWh) for the total trip cost; null = not set. */
    private val homePriceEurPerKwh: suspend () -> Double? = { null },
    /** How long a replan notice (not a failure) stays in the notice pill before the next stop shows again. */
    private val noticeTtlMs: Long = NOTICE_TTL_MS,
    /** One line of the drive log (announce.log): the plan, one line per stop, a failed replan. */
    private val diag: (String) -> Unit = {},
    /** Keeps the trip for the next start of the app after a power cut, null when not used. */
    private val activeTrip: ActiveTripStore? = null,
    /** A restored trip waits this long for the battery level from the car. */
    private val liveWaitMs: Long = 5_000L,
) {
    private val mutable = MutableStateFlow(EvTripState())
    val state: StateFlow<EvTripState> = mutable.asStateFlow()

    private var baseRoute: Route? = null
    private var manualSoc: Double? = null

    // Set when [manualSoc] is the last-known live value the user picked (labelled LAST_KNOWN, not MANUAL); null for a typed value
    private var lastKnownPick: LastKnownSoc? = null

    // The last live reading of this preview: a switch of the mode plans again with it (the adapter is polled only on request,
    // so live.current() is null a moment after the first read, and the switch would have asked for the SOC again)
    private var lastLive: LiveVehicle? = null
    private var lastLiveAtMs = 0L
    private var job: Job? = null

    // Every start of a calculation (a new trip, another plan type, a typed SOC) takes a new number; a result of an older number is dropped,
    // and the blocking planner of an older number stops at its next checkpoint
    @Volatile private var planGen = 0
    private val genLock = Any()

    private fun bump(): Int = synchronized(genLock) { planGen += 1; planGen }

    // Runs [block] only while [gen] is still the current calculation (the check and the write are one step)
    private fun commit(gen: Int, block: () -> Unit): Boolean = synchronized(genLock) {
        if (gen >= 0 && gen != planGen) false else { block(); true }
    }

    // The battery read of this preview. It runs while the position and the route are fetched and outlives a change of the plan type
    private var socRead: Deferred<LiveVehicle?>? = null
    private var dataAvailable: Boolean? = null

    // Current leg bookkeeping
    private var legRoute: Route? = null
    private var legSawActive = false
    private var replanning = false
    private var lastReplanMs: Long? = null
    private var lastProgressFrac = 0.0
    private var savedMs: Long? = null

    // The timer that clears the expiring replan notice; the failure that was last spoken (once per kind until a replan succeeds)
    private var noticeTimer: Job? = null
    private var failureSpoken: EvNotice? = null

    private fun log(lines: List<String>) {
        for (l in lines) try { diag(l) } catch (_: Exception) {}
    }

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
        socRead?.cancel()
        socRead = null
        val gen = bump()
        resetTrip()
        manualSoc = null
        lastKnownPick = null
        lastLive = null
        baseRoute = null
        dataAvailable = null
        mutable.value = EvTripState(
            phase = EvPhase.PLANNING, destination = destination, destinationName = name, mode = mutable.value.mode,
            stage = EvStage.POSITION,
        )
        // The battery read runs while the position and the route are fetched (it only asks the adapter for one short batch)
        // Two asks (each one short adapter batch) before the user is asked; a live value is never replaced by an older one
        val read = scope.async { live.current() ?: live.awaitCurrent(socWaitMs) ?: live.awaitCurrent(socRetryWaitMs) }
        socRead = read
        job = scope.launch {
            val pos = navigation.currentFix()
            if (pos == null) {
                read.cancel()
                mutable.value = mutable.value.copy(phase = EvPhase.PREVIEW, notices = listOf(EvNotice.NO_LOCATION), stage = null)
                return@launch
            }
            setStage(gen, EvStage.ROUTE)
            val route = fetchRoute(pos, destination)
            if (route == null) {
                read.cancel()
                return@launch
            }
            baseRoute = route
            computePlan(gen)
        }
    }

    /**
     * Goes on with a trip that was cut off (power, crash): plans again from here. While driving it starts by itself. At
     * a charging stop the plan is shown and waits for Start, and without the battery level from the car the user is
     * asked for it: nobody knows how much was charged.
     */
    fun resume(saved: SavedTrip) {
        if (mutable.value.phase != EvPhase.IDLE) return
        job?.cancel()
        socRead?.cancel()
        socRead = null
        val gen = bump()
        resetTrip()
        manualSoc = saved.socFrac.takeUnless { saved.atStop }
        lastKnownPick = null
        lastLive = null
        baseRoute = null
        dataAvailable = null
        val mode = PlanMode.entries.firstOrNull { it.name == saved.mode } ?: mutable.value.mode
        mutable.value = EvTripState(phase = EvPhase.PLANNING, destination = saved.destination, destinationName = saved.name, mode = mode)
        job = scope.launch {
            val fix = navigation.resumeFix()
            if (fix == null) {
                mutable.value = mutable.value.copy(phase = EvPhase.PREVIEW, notices = listOf(EvNotice.NO_LOCATION))
                return@launch
            }
            if (activeTrip != null) {
                activeTrip.noteFixTime(fix.timeMs)
                if (!TripResume.valid(saved, activeTrip.nowMs(), fix.point)) {
                    activeTrip.clear()
                    mutable.value = EvTripState(mode = mode)
                    return@launch
                }
            }
            withTimeoutOrNull(liveWaitMs) { while (live.current() == null) delay(LIVE_POLL_MS) }
            baseRoute = fetchRoute(fix, saved.destination) ?: return@launch
            computePlan(gen)
            if (!saved.atStop && gen == planGen) drive(byOwner = false)
        }
    }

    /**
     * Selects the plan type and calculates it. A calculation that is running (also while planning) is stopped at once: its job is
     * cancelled, the planner leaves at its next checkpoint, and a result it may still deliver is dropped (plan number). The route, the
     * battery read and the charger lookups of this trip are kept, only the objective differs.
     */
    fun setMode(mode: PlanMode) {
        val ph = mutable.value.phase
        if (ph != EvPhase.PREVIEW && ph != EvPhase.NEEDS_SOC && ph != EvPhase.PLANNING) return
        if (mutable.value.mode == mode) return
        mutable.value = mutable.value.copy(mode = mode)
        // Before the route is there nothing of the old type runs yet: the calculation reads the new type when it starts
        if (baseRoute != null && (ph == EvPhase.PREVIEW || ph == EvPhase.PLANNING)) {
            job?.cancel()
            val gen = bump()
            mutable.value = mutable.value.copy(phase = EvPhase.PLANNING, plan = null, stage = null, notices = emptyList())
            job = scope.launch { computePlan(gen) }
        }
    }

    /** The SOC typed by the user in percent (1..100). Plans, or plans again. Invalid values are ignored. */
    fun setManualSoc(percent: Double) {
        if (!percent.isFinite() || percent < 1.0 || percent > 100.0) return
        val ph = mutable.value.phase
        if (ph != EvPhase.PREVIEW && ph != EvPhase.NEEDS_SOC) return
        manualSoc = percent / 100.0
        lastKnownPick = null
        replanWithPickedSoc()
    }

    /**
     * The user's choice "Use last known SOC": plans with the last live value (never mock), labelled LAST_KNOWN and with the wide manual
     * margin. Ignored when there is no last-known value. A live value that is fresh when the plan is calculated still wins over it.
     */
    fun useLastKnownSoc() {
        val ph = mutable.value.phase
        if (ph != EvPhase.PREVIEW && ph != EvPhase.NEEDS_SOC) return
        val known = live.lastKnown() ?: return
        if (!known.socFrac.isFinite() || known.socFrac <= 0.0 || known.socFrac > 1.0) return
        manualSoc = known.socFrac
        lastKnownPick = known
        replanWithPickedSoc()
    }

    private fun replanWithPickedSoc() {
        if (baseRoute != null) {
            job?.cancel()
            val gen = bump()
            mutable.value = mutable.value.copy(phase = EvPhase.PLANNING, stage = null)
            job = scope.launch { computePlan(gen) }
        }
    }

    /** Starts driving the plan (only from a successful preview). */
    fun start() = drive(byOwner = true)

    private fun drive(byOwner: Boolean) {
        mutable.value = mutable.value.copy(byOwner = byOwner)
        val s = mutable.value
        if (s.phase != EvPhase.PREVIEW || !s.hasPlan) return
        replanCountReset()
        speakTripStart(s)
        startLeg(0)
    }

    /** From a charging stop: drive on to the next stop or the destination. */
    fun continueTrip() {
        if (mutable.value.phase != EvPhase.AT_STOP) return
        mutable.value = mutable.value.copy(byOwner = true)
        startLeg(mutable.value.currentLeg + 1)
    }

    /** Ends the trip or the preview; a running navigation is stopped. */
    fun cancel() {
        val ph = mutable.value.phase
        job?.cancel()
        socRead?.cancel()
        socRead = null
        bump()
        activeTrip?.clear()
        val driving = ph == EvPhase.NAVIGATING || ph == EvPhase.AT_STOP || ph == EvPhase.DONE
        resetTrip()
        mutable.value = EvTripState(mode = mutable.value.mode)
        if (driving) navigation.stop()
    }

    // ------------------------------------------------------------------ planning

    private suspend fun fetchRoute(from: LocationFix, to: RoutePoint): Route? {
        val lang = language()
        return when (val r = engine.routeFrom(from, to, lang)) {
            is RouteResult.Ok -> r.route
            RouteResult.NoRoute -> fail(EvNotice.NO_ROUTE)
            RouteResult.NoTiles -> fail(EvNotice.NO_TILES)
            is RouteResult.Failed -> fail(EvNotice.ROUTE_FAILED)
        }
    }

    private fun fail(n: EvNotice): Route? {
        mutable.value = mutable.value.copy(phase = EvPhase.PREVIEW, plan = null, notices = listOf(n), stage = null)
        return null
    }

    /** The stage of the progress text; a calculation that is not the current one does not report. */
    private fun setStage(gen: Int, stage: EvStage?) {
        commit(gen) { mutable.update { if (it.phase == EvPhase.PLANNING) it.copy(stage = stage) else it } }
    }

    /** Plans on [baseRoute] with the live or manual SOC, in the plan type that is selected when it starts. */
    private suspend fun computePlan(gen: Int) {
        val route = baseRoute ?: return
        // Polling is request-driven: the read started with the trip (or a former one of this preview) is awaited, bounded, before
        // falling back to the manual SOC. A change of the plan type does not read again
        // The newest live value always wins: a fresh read, else the read of this trip (it is instant once finished, and a fresher
        // value than the one of an earlier calculation), else the last live value of this preview while it is not too old
        var fresh = live.current()
        if (fresh == null && manualSoc == null) {
            val read = socRead
            if (read != null) {
                if (!read.isCompleted) setStage(gen, EvStage.SOC)
                fresh = read.await()
                // Used once: its value is then kept as lastLive (with its time); a later calculation must not read it as new again
                if (gen == planGen && socRead === read) socRead = null
            }
        }
        if (gen != planGen) return
        // A newer value exists now: the trip's first read is outdated and must not come back as "new" later
        if (fresh != null && socRead != null) { socRead?.cancel(); socRead = null }
        val nowMs = clock()
        if (fresh != null) {
            lastLive = fresh
            lastLiveAtMs = nowMs
        } else if (lastLive != null && nowMs - lastLiveAtMs > LAST_LIVE_MAX_AGE_MS) {
            lastLive = null
        }
        val lv = fresh ?: if (manualSoc == null) lastLive else null
        val soc: Double
        val source: SocSource
        var socAge: Long? = null
        if (lv != null) {
            soc = lv.socFrac
            source = if (lv.isMock) SocSource.LIVE_MOCK else SocSource.LIVE
            socAge = lv.ageMs + (if (fresh == null) (nowMs - lastLiveAtMs).coerceAtLeast(0L) else 0L)
        } else if (manualSoc != null) {
            soc = manualSoc!!
            source = if (lastKnownPick != null) SocSource.LAST_KNOWN else SocSource.MANUAL
        } else {
            val known = live.lastKnown()
            commit(gen) {
                mutable.value = mutable.value.copy(
                    phase = EvPhase.NEEDS_SOC, socSource = SocSource.MANUAL, plan = null, notices = emptyList(), stage = null,
                    lastKnownSocFrac = known?.socFrac, lastKnownAtWallMs = known?.atWallMs,
                )
            }
            return
        }
        val mode = mutable.value.mode
        val result = runPlan(route, soc, source == SocSource.MANUAL || source == SocSource.LAST_KNOWN, lv?.outsideTempC, mode, gen)
        if (gen != planGen) return
        val notices = ArrayList<EvNotice>()
        // A directory listing: not on the main thread, and once per trip
        val available = dataAvailable ?: withContext(computeContext) { chargerDataAvailable() }.also { dataAvailable = it }
        if (gen != planGen) return
        if (!available) notices += EvNotice.NO_CHARGER_DATA
        val committed = commit(gen) {
            mutable.value = mutable.value.copy(
                phase = EvPhase.PREVIEW, plan = result, socSource = source, startSocFrac = soc, socAgeMs = socAge,
                usedLastKnownAtWallMs = if (source == SocSource.LAST_KNOWN) lastKnownPick?.atWallMs else null,
                lastKnownSocFrac = null, lastKnownAtWallMs = null,
                warnings = result.warnings, notices = notices, currentLeg = 0, nextStop = result.stops.firstOrNull(), stage = null,
            )
        }
        if (!committed) return
        if (result.ok) log(ReplanReview.lines("plan", mode, soc, source, result))
        else log(listOf("ev plan: mode=$mode soc=${EvSpeech.percent(soc)}% src=$source status=${result.status} failure=${result.failure?.message ?: "-"}"))
        prefetchSpeech(result)
    }

    // Every sentence of the trip is known with its plan: they are rendered ahead (no sound), so none of them has to
    // wait for its render when it is due (the next stop, at the stop, replanned)
    private suspend fun prefetchSpeech(plan: PlanResult) {
        if (!plan.ok) return
        val lang = language()
        speaker.prepare(EvSpeech.planTexts(plan, lang), lang)
    }

    /** [gen] is the plan number of a preview calculation (checked at the planner checkpoints), or -1 for a replan. */
    private suspend fun runPlan(
        route: Route, soc: Double, manual: Boolean, tempC: Double?, mode: PlanMode, gen: Int = -1,
    ): PlanResult {
        val prefs = operatorPrefs()
        val v = vehicle()
        val cap = maxChargeFrac()?.takeIf { it.isFinite() && it in 0.5..1.0 }
        val options = PlanOptions(
            startSocFrac = (if (soc.isFinite()) soc.coerceIn(0.01, 1.0) else Double.NaN), vehicle = v, mode = mode, tempC = tempC, socIsManual = manual, prefs = prefs,
            maxChargeFrac = cap, homePriceEurPerKwh = homePriceEurPerKwh()?.takeIf { it.isFinite() && it >= 0.0 },
        )
        return withContext(computeContext) {
            val me = currentCoroutineContext()[Job]
            val hooks = PlanHooks(
                cancel = {
                    me?.ensureActive()
                    if (gen >= 0 && gen != planGen) throw CancellationException("superseded")
                },
                stage = { setStage(gen, it) },
            )
            planner.plan(route, chargers, options.copy(hooks = hooks))
        }
    }

    // ------------------------------------------------------------------ driving

    private fun resetTrip() {
        legRoute = null
        legSawActive = false
        replanning = false
        lastReplanMs = null
        lastProgressFrac = 0.0
        noticeTimer?.cancel()
        noticeTimer = null
        failureSpoken = null
    }

    /** Clears the expiring replan notices after [noticeTtlMs]; a newer replan restarts the timer. The failures stay. */
    private fun startNoticeTimer() {
        noticeTimer?.cancel()
        noticeTimer = scope.launch {
            kotlinx.coroutines.delay(noticeTtlMs)
            mutable.update { s -> if (s.notices.any { it.expires }) s.copy(notices = s.notices.filterNot { it.expires }) else s }
        }
    }

    private fun replanCountReset() {
        mutable.value = mutable.value.copy(replanCount = 0)
        lastReplanMs = null
    }

    private fun legTarget(plan: PlanResult, leg: Int, destination: RoutePoint): RoutePoint =
        plan.stops.getOrNull(leg)?.charger?.location ?: destination

    private fun startLeg(leg: Int, announce: Boolean = true, replanned: Boolean = false) {
        val s = mutable.value
        val plan = s.plan ?: return
        val dest = s.destination ?: return
        val stop = plan.stops.getOrNull(leg)
        legRoute = null
        legSawActive = false
        lastProgressFrac = 0.0
        val target = legTarget(plan, leg, dest)
        if (replanned) navigation.startReplanned(target) else navigation.start(target)
        mutable.value = s.copy(
            phase = EvPhase.NAVIGATING, currentLeg = leg, nextStop = stop,
            nextStopDistanceM = null,
        )
        saveTrip()
        if (announce && stop != null) scope.launch { val lang = language(); speakInfo(EvSpeech.nextStop(stop, null, lang), lang) }
    }

    /** Writes the trip down: where to, how, and the battery level now (measured, else as planned). */
    private fun saveTrip(atStop: Boolean = false) {
        val store = activeTrip ?: return
        val s = mutable.value
        val dest = s.destination ?: return
        savedMs = clock()
        val soc = live.current()?.socFrac ?: plannedSocNow(s) ?: s.startSocFrac
        store.save(
            SavedTrip(dest.lat, dest.lon, ev = true, atStop = atStop, name = s.destinationName, mode = s.mode.name, socFrac = soc?.takeIf { it.isFinite() }),
        )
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
                if (savedMs.let { it == null || clock() - it !in 0L until ActiveTripStore.REFRESH_MS }) saveTrip()
                checkReplan(nav)
            }
        }
    }

    private fun onLegArrived(s: EvTripState) {
        val stop = s.plan?.stops?.getOrNull(s.currentLeg)
        if (stop != null) {
            mutable.value = s.copy(phase = EvPhase.AT_STOP, nextStopDistanceM = null)
            saveTrip(atStop = true)
            scope.launch {
                val lang = language()
                speakInfo(EvSpeech.atStop(stop, lang), lang)
            }
        } else {
            mutable.value = s.copy(phase = EvPhase.DONE, nextStop = null, nextStopDistanceM = null)
            activeTrip?.clear()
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
                val pos = navigation.currentFix() ?: return@launch
                val lv = live.current()
                // No live value (unfocused, CAN silent): the plan's own estimate, else the last known SOC (marked as not live below), else the start SOC
                val soc = lv?.socFrac ?: plannedSocNow(before) ?: live.lastKnown()?.socFrac ?: before.startSocFrac ?: return@launch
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
                    // A route and a calculation but no reachable charger is said so; a failed route fetch keeps the neutral text
                    val failure = if (result != null) EvNotice.REPLAN_NO_CHARGER else EvNotice.REPLAN_FAILED
                    mutable.value = mutable.value.copy(notices = listOf(failure))
                    log(listOf(ReplanReview.failedLine(failure, before.mode, soc, result)))
                    // Keep driving; the leg route baseline moves on so a failed route-left check is not repeated every second
                    legRoute = (navigation.state.value as? NavigationState.Navigating)?.route ?: legRoute
                    // Spoken once per kind: the next try (a minute later) fails silently until a replan succeeds
                    if (failureSpoken != failure) {
                        failureSpoken = failure
                        val lang = language()
                        speakInfo(EvSpeech.replanFailed(failure, lang), lang)
                    }
                    return@launch
                }
                baseRoute = route
                failureSpoken = null
                // What got worse against the plan before (reserves lowered, a stop above the limit, a slow AC stop) is said and shown
                val downgrades = ReplanReview.downgrades(before.plan, result)
                mutable.value = mutable.value.copy(
                    plan = result, warnings = result.warnings, notices = downgrades + reason, startSocFrac = soc,
                    replanCount = mutable.value.replanCount + 1,
                    socSource = lv?.let { if (it.isMock) SocSource.LIVE_MOCK else SocSource.LIVE } ?: SocSource.MANUAL,
                )
                startLeg(0, announce = false, replanned = true)
                startNoticeTimer()
                log(ReplanReview.lines("replan:${reason.name}", before.mode, soc, mutable.value.socSource, result))
                val lang = language()
                // One sentence: "replanned" (with the downgrade, if any) and the next stop (two long sentences in a row were too much)
                speakInfo(EvSpeech.replanned(reason, lang, downgrades.firstOrNull()) + (result.stops.firstOrNull()?.let { " " + EvSpeech.nextStop(it, null, lang) } ?: ""), lang)
                // The sentences of the new plan (other stops), after the two that are spoken now
                prefetchSpeech(result)
            } finally {
                replanning = false
            }
        }
    }

    // Around the closures the navigation avoids, so plan and driven route agree; through them only when there is no other way
    private suspend fun fetchRouteQuiet(from: LocationFix, to: RoutePoint): Route? {
        val lang = language()
        val around = navigation.avoid?.let { engine.routeFrom(from, to, lang, it) as? RouteResult.Ok }
        return (around ?: engine.routeFrom(from, to, lang) as? RouteResult.Ok)?.route
    }

    // An EV sentence is INFO: it is spoken only into a free window (the speaker is idle, the last prompt ended a moment
    // ago, no turn prompt is due while it is spoken, [InfoGate]); it waits for one, at most [INFO_WAIT_MS]
    private fun speakInfo(text: String, lang: NavLanguage) {
        scope.launch {
            val deadline = clock() + INFO_WAIT_MS
            while (true) {
                val seconds = com.smsoft.carnavigationhelper.nav.PromptWindow.secondsUntilNext(System.currentTimeMillis())
                if (com.smsoft.carnavigationhelper.nav.InfoGate.open(speaker.isBusy(), speaker.msSinceSpeechEnd(), com.smsoft.carnavigationhelper.nav.SpeechTime.estimate(text), seconds)) {
                    speaker.speak(text, lang, com.smsoft.carnavigationhelper.nav.PromptPriority.INFO, "ev", null)
                    return@launch
                }
                if (clock() >= deadline) return@launch
                kotlinx.coroutines.delay(1000L)
            }
        }
    }

    private fun speakTripStart(s: EvTripState) {
        val n = s.plan?.stops?.size ?: return
        scope.launch {
            val lang = language()
            speakInfo(EvSpeech.tripStart(n, lang), lang)
        }
    }

    companion object {
        /** Replan when the real SOC is this many percentage points (as a fraction) below the plan. */
        const val DEVIATION_FRAC = 0.08

        /** A replan notice (not a failure) leaves the notice pill after this long, so the next charging stop shows again. */
        const val NOTICE_TTL_MS = 30_000L

        /** An EV sentence that finds no free window this long is dropped (it would be wrong by then). */
        const val INFO_WAIT_MS = 60_000L

        /** The longest the planning waits for a fresh SOC from the adapter before the user is asked. */
        const val SOC_WAIT_MS = 12_000L

        /** The second ask for a live SOC (adapter asleep or just connected) before the user is asked. */
        const val SOC_RETRY_WAIT_MS = 12_000L

        /** The live value of an earlier calculation of the same preview is reused for a mode switch only this long. */
        const val LAST_LIVE_MAX_AGE_MS = 10 * 60_000L
        private const val LIVE_POLL_MS = 500L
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

    /**
     * Every sentence a trip with [plan] can speak (for the prefetch): the start, per stop "next stop" (as it is spoken,
     * without a distance) and "at the stop", and both "replanned" sentences.
     */
    fun planTexts(plan: PlanResult, lang: NavLanguage): List<String> {
        val out = ArrayList<String>()
        out.add(tripStart(plan.stops.size, lang))
        for (stop in plan.stops) {
            out.add(nextStop(stop, null, lang))
            out.add(atStop(stop, lang))
        }
        for (reason in listOf(EvNotice.REPLANNED_SOC, EvNotice.REPLANNED_ROUTE)) {
            out.add(replanned(reason, lang))
            for (d in DOWNGRADES) out.add(replanned(reason, lang, d))
        }
        out.add(replanFailed(EvNotice.REPLAN_FAILED, lang))
        out.add(replanFailed(EvNotice.REPLAN_NO_CHARGER, lang))
        return out.distinct()
    }

    private val DOWNGRADES = listOf(EvNotice.REPLAN_TIGHT, EvNotice.REPLAN_HIGH_CHARGE, EvNotice.REPLAN_AC_STOP)

    /** [downgrade] (one of the REPLAN_TIGHT, REPLAN_HIGH_CHARGE, REPLAN_AC_STOP notices) adds one short sentence about what got worse. */
    fun replanned(reason: EvNotice, lang: NavLanguage, downgrade: EvNotice? = null): String {
        val base = when (lang) {
            NavLanguage.ENGLISH ->
                if (reason == EvNotice.REPLANNED_SOC) "Battery lower than planned. Charging stops recalculated."
                else "Route changed. Charging stops recalculated."
            NavLanguage.GERMAN ->
                if (reason == EvNotice.REPLANNED_SOC) "Akku niedriger als geplant. Ladestopps neu berechnet."
                else "Route geändert. Ladestopps neu berechnet."
        }
        val extra = when (downgrade) {
            EvNotice.REPLAN_TIGHT -> when (lang) {
                NavLanguage.ENGLISH -> "Plan is tight, reserves lowered."
                NavLanguage.GERMAN -> "Knapper Plan, Reserven gesenkt."
            }
            EvNotice.REPLAN_HIGH_CHARGE -> when (lang) {
                NavLanguage.ENGLISH -> "A stop charges above your limit."
                NavLanguage.GERMAN -> "Ein Stopp lädt über Ihr Limit."
            }
            EvNotice.REPLAN_AC_STOP -> when (lang) {
                NavLanguage.ENGLISH -> "The plan now uses a slow AC charger."
                NavLanguage.GERMAN -> "Der Plan nutzt jetzt einen langsamen AC-Lader."
            }
            else -> null
        }
        return if (extra == null) base else "$base $extra"
    }

    /** The spoken text of a failed replan: [EvNotice.REPLAN_NO_CHARGER] (route found, no charger reachable) or [EvNotice.REPLAN_FAILED]. */
    fun replanFailed(failure: EvNotice, lang: NavLanguage): String = when (lang) {
        NavLanguage.ENGLISH ->
            if (failure == EvNotice.REPLAN_NO_CHARGER) "No charger is reachable with the current battery."
            else "Recalculation failed. Keeping the old plan."
        NavLanguage.GERMAN ->
            if (failure == EvNotice.REPLAN_NO_CHARGER) "Mit der aktuellen Batterie ist kein Lader erreichbar."
            else "Neuberechnung fehlgeschlagen. Der alte Plan bleibt."
    }
}
