package com.smsoft.carnavigationhelper.nav

import com.smsoft.carnavigationhelper.nav.events.Avoid
import com.smsoft.carnavigationhelper.nav.events.ClosureAvoidance
import com.smsoft.carnavigationhelper.nav.events.ClosureStatus
import com.smsoft.carnavigationhelper.nav.events.DetourMemory
import com.smsoft.carnavigationhelper.nav.events.EventFilter
import com.smsoft.carnavigationhelper.nav.events.RoadEventTracker
import com.smsoft.carnavigationhelper.nav.events.RouteEvent
import com.smsoft.carnavigationhelper.trips.TripRecorder
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.onCompletion
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.takeWhile
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

private const val LIMITS_RETRIES = 1
private const val LIMITS_RETRY_MS = 5_000L
private const val REROUTE_PROMPT_VALID_MS = 6_000L
/** Below this speed (m/s) the fix bearing is not trusted as the direction of travel for a route request. */
private const val HEADING_MIN_SPEED_MPS = StartHeading.MIN_SPEED_MPS
/** Positions and clock ticks come once a second each: a pause this long between two of them is written to the diagnostics log. */
private const val LOOP_GAP_NOTE_MS = 2_500L

/** A position fix or a clock tick ([fix] null) with the time it was received (ms of the [NavigationController.now] clock). */
private class TripEvent(val fix: LocationFix?, val atMs: Long)

/** The clock ticks of the production controller: once a second, the time of [now]. */
fun navTicks(periodMs: Long = 1_000L, now: () -> Long = System::currentTimeMillis): Flow<Long> = kotlinx.coroutines.flow.flow {
    while (true) {
        kotlinx.coroutines.delay(periodMs)
        emit(now())
    }
}

/** A position fix of the car. */
data class LocationFix(
    val point: RoutePoint,
    val speedMps: Float?,
    val timeMs: Long,
    /** Estimated horizontal error in meters, null when unknown. */
    val accuracyM: Float? = null,
    /** Direction of travel in degrees clockwise from north, null when the provider gives none. */
    val bearingDeg: Float? = null,
)

/** Where the positions come from. The Android implementation is the fused location provider. */
interface LocationSource {
    /** The last known position, or null. */
    suspend fun lastLocation(): LocationFix?

    /** Position updates, about one per second, until the collector stops. */
    fun updates(): Flow<LocationFix>
}

/** Decides whether a last known position may be used as the start of a route. */
object FixFreshness {
    const val MAX_AGE_MS = 30_000L
    const val MAX_ACCURACY_M = 100f

    fun isFresh(fix: LocationFix, nowMs: Long, maxAgeMs: Long = MAX_AGE_MS): Boolean {
        val age = nowMs - fix.timeMs
        if (age > maxAgeMs) return false
        val acc = fix.accuracyM
        return acc == null || acc <= MAX_ACCURACY_M
    }
}

enum class NavError { NO_TILES, NO_ROUTE, FAILED, NO_LOCATION }

sealed interface NavigationState {
    data object Idle : NavigationState
    data object Routing : NavigationState
    data class Navigating(
        val nav: NavState,
        /** The next maneuver, null if the route has none. */
        val maneuver: Maneuver?,
        val route: Route,
    ) : NavigationState

    data class Error(val error: NavError, val message: String? = null) : NavigationState
    data object Arrived : NavigationState
}

/**
 * Own navigation: routes with the [RoutingEngine], follows the car with a [NavigationSession], speaks with a
 * [VoicePrompter] and re-routes when the car leaves the route. One navigation at a time, [start] replaces a running one.
 */
class NavigationController(
    private val engine: RoutingEngine,
    private val speaker: Speaker,
    private val locations: LocationSource,
    private val language: suspend () -> NavLanguage,
    private val scope: CoroutineScope,
    private val locationWaitMs: Long = 15_000L,
    /** After a failed re-route the next attempt waits this long. */
    private val rerouteRetryMs: Long = 10_000L,
    /** Road events (Autobahn API) along the route, null when not used. */
    private val roadEvents: RoadEventTracker? = null,
    /** Records the driven trip for the upload to Home Assistant, null when not used. */
    private val trips: TripRecorder? = null,
    /** A last known position older than this (or less exact than [FixFreshness.MAX_ACCURACY_M]) is not a route origin. */
    private val maxFixAgeMs: Long = FixFreshness.MAX_AGE_MS,
    private val now: () -> Long = System::currentTimeMillis,
    /** Clock ticks (ms, same clock as [now]) that move the car along the route while no fix arrives (tunnel). None in tests that need none. */
    private val ticks: Flow<Long> = emptyFlow(),
    private val tunnelConfig: TunnelGuard.Config = TunnelGuard.Config(),
    /** Posted speed limits along a route, loaded once per route without delaying the start. */
    private val speedLimits: SpeedLimitProvider = NoSpeedLimits,
    /** Whether "Avoid toll roads" is set (read for each route); with a toll route it gives a notice. */
    private val avoidTolls: suspend () -> Boolean = { false },
    /** Records each re-route (where the planned route was left) for a later analysis of the daily trips; null = not recorded. */
    private val routeMemory: RerouteRecorder? = null,
    /** Keeps the running route for the next start of the app after a power cut, null when not used. */
    private val activeTrip: ActiveTripStore? = null,
    /** Without a position for this long the GPS counts as lost. */
    private val gpsLostMs: Long = 6_000L,
    /** A new route waits this long in all for its first position: a cold receiver needs more than [locationWaitMs]. */
    private val firstFixWaitMs: Long = RESUME_WAIT_MS,
) {
    private val mutableTollNotices = MutableSharedFlow<Unit>(extraBufferCapacity = 1)

    /** Emits when a route has toll roads although "Avoid toll roads" is set; the route is kept. */
    val tollNotices: SharedFlow<Unit> = mutableTollNotices.asSharedFlow()

    private val mutableState = MutableStateFlow<NavigationState>(NavigationState.Idle)
    val state: StateFlow<NavigationState> = mutableState.asStateFlow()

    /** True while the user is choosing a destination on the map (own navigation only). */
    private val mutablePicking = MutableStateFlow(false)
    val picking: StateFlow<Boolean> = mutablePicking.asStateFlow()

    /** Road events near the route and ahead of the car, nearest first. Empty without a tracker. */
    val events: StateFlow<List<RouteEvent>> = roadEvents?.events ?: MutableStateFlow<List<RouteEvent>>(emptyList()).asStateFlow()

    private var job: Job? = null

    private val mutableSpeed = MutableStateFlow<Float?>(null)
    private val mutableFix = MutableStateFlow<LocationFix?>(null)

    /** The last position fix while navigating (for the follow camera), null otherwise. */
    val lastFix: StateFlow<LocationFix?> = mutableFix.asStateFlow()

    private val mutableIdleFix = MutableStateFlow<LocationFix?>(null)

    /**
     * The own position while no trip runs and the app is in front (see [setIdlePositionWanted]): the map centers on it at the
     * start and the position marker follows it. Without it the idle map had no position at all ([lastFix] only exists while navigating).
     */
    val idleFix: StateFlow<LocationFix?> = mutableIdleFix.asStateFlow()
    private var idleJob: Job? = null

    /**
     * Wanted while the app is in front and no trip runs. Starts the position updates for the idle map (the last known position
     * first, so the map is centered at once, then the fresh fixes); false stops them, a trip has its own. No permission or no
     * provider: the map stays where it is, nothing is thrown.
     */
    fun setIdlePositionWanted(wanted: Boolean) {
        if (wanted == (idleJob?.isActive == true)) return
        idleJob?.cancel()
        idleJob = null
        if (!wanted) return
        idleJob = scope.launch {
            try {
                locations.lastLocation()?.let { if (mutableIdleFix.value == null) mutableIdleFix.value = it }
                locations.updates().collect { mutableIdleFix.value = it }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
            }
        }
    }

    private val mutableLimit = MutableStateFlow<Int?>(null)

    /** The posted speed limit in km/h at the car's position on the route, null when unknown or off the route. */
    val limitKmh: StateFlow<Int?> = mutableLimit.asStateFlow()

    private val mutableByOwner = MutableStateFlow(false)

    /** The route was started by the owner. False for an automatic or a restored one, and for the legs of an EV trip. */
    val byOwner: StateFlow<Boolean> = mutableByOwner.asStateFlow()

    private val mutableGpsLost = MutableStateFlow(false)

    /**
     * True while navigating without position updates: speed, distances and position on the screen are old. Also true while
     * a route that was asked for still waits for its first position ([NavigationState.Routing]).
     */
    val gpsLost: StateFlow<Boolean> = mutableGpsLost.asStateFlow()
    private var gpsWatch: Job? = null
    private var gpsLostSpokenNs: Long? = null

    // The closures this trip was led around; every later route request avoids them too
    private val detours = DetourMemory()

    /** What a route calculated elsewhere for the running trip must avoid as well, null for nothing. */
    val avoid: Avoid? get() = detours.avoid()

    private var limitsJob: Job? = null
    private val limitHold = SpeedLimitHold()

    // The ETA estimator of the current route, and the limit profile with the roadworks limits laid over it
    private var estimator = EtaEstimator(0.0, 0.0)
    private var overlayBase: List<SpeedLimitSegment>? = null
    private var overlayEvents: List<RouteEvent>? = null
    private var overlayNowMinute = 0L
    private var overlaid: List<SpeedLimitSegment> = emptyList()

    @Volatile
    private var loadedLimits: List<SpeedLimitSegment> = emptyList()

    /** Speed of the last position fix in m/s while navigating, null when unknown. */
    val speedMps: StateFlow<Float?> = mutableSpeed.asStateFlow()

    /** The last known position of the car, for ranking search results. Null when unknown. */
    suspend fun currentPosition(): RoutePoint? = locations.lastLocation()?.point

    /**
     * A position good enough to start a route from: a recent, exact last known fix, else the next fix of the
     * location updates (waits at most [locationWaitMs]). Null when there is none.
     */
    suspend fun freshPosition(): RoutePoint? = freshFix()?.point

    suspend fun freshFix(waitMs: Long = locationWaitMs): LocationFix? =
        locations.lastLocation()?.takeIf { FixFreshness.isFresh(it, now(), maxFixAgeMs) }
            ?: withTimeoutOrNull(waitMs) { locations.updates().firstOrNull() }

    fun beginPicking() {
        mutablePicking.value = true
    }

    /** [byOwner] is false for a trip the app starts by itself: that is no request to read from the car. */
    fun start(destination: RoutePoint, byOwner: Boolean = true) {
        activeTrip?.save(SavedTrip(destination.lat, destination.lon))
        launchRun(destination, keep = true)
        mutableByOwner.value = byOwner
    }

    /**
     * Drives a part of a trip that somebody else keeps (the EV trip). With [keepDetours] it is the same trip calculated
     * again: the closures it was already led around stay avoided.
     */
    fun startLeg(destination: RoutePoint, keepDetours: Boolean = false) = launchRun(destination, keepDetours = keepDetours)

    /** Goes on with a route that was cut off. Waits longer for the position (cold GPS); ends quietly when it is out of date. */
    fun resume(saved: SavedTrip) = launchRun(saved.destination, keep = true, resumed = saved)

    private fun launchRun(destination: RoutePoint, keepDetours: Boolean = false, keep: Boolean = false, resumed: SavedTrip? = null) {
        mutableByOwner.value = false
        trips?.finish()
        job?.cancel()
        limitsJob?.cancel()
        loadedLimits = emptyList()
        limitHold.reset()
        mutableLimit.value = null
        speaker.stop()
        roadEvents?.stop()
        endGpsWatch()
        if (!keepDetours) detours.clear()
        mutablePicking.value = false
        mutableState.value = NavigationState.Routing
        // The audio path is kept awake from now on (a trip is on its way), until it ends and the grace period is over
        speaker.setTripActive(AudioPathPolicy.SOURCE_NAV, true)
        job = scope.launch {
            try {
                run(destination, keep, resumed)
                endGpsWatch()
                speaker.setTripActive(AudioPathPolicy.SOURCE_NAV, false)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                endGpsWatch()
                roadEvents?.stop()
                trips?.finish()
                mutableState.value = NavigationState.Error(NavError.FAILED, e.message)
                speaker.setTripActive(AudioPathPolicy.SOURCE_NAV, false)
            }
        }
    }

    fun stop() {
        activeTrip?.clear()
        endGpsWatch()
        detours.clear()
        trips?.finish()
        job?.cancel()
        job = null
        limitsJob?.cancel()
        loadedLimits = emptyList()
        limitHold.reset()
        mutableLimit.value = null
        speaker.stop()
        speaker.setTripActive(AudioPathPolicy.SOURCE_NAV, false)
        PromptWindow.clear()
        roadEvents?.stop()
        mutablePicking.value = false
        mutableSpeed.value = null
        mutableFix.value = null
        mutableState.value = NavigationState.Idle
    }

    private fun endGpsWatch() {
        gpsWatch?.cancel()
        gpsWatch = null
        mutableGpsLost.value = false
    }

    /** A position came in (or the watch begins): the GPS counts as lost when none follows in time. */
    private fun armGpsWatch(lang: NavLanguage) {
        gpsWatch?.cancel()
        mutableGpsLost.value = false
        gpsWatch = scope.launch {
            delay(gpsLostMs)
            mutableGpsLost.value = true
            mutableSpeed.value = null
            mutableLimit.value = null
            // The place stays (the last known one), its speed does not
            mutableFix.value = mutableFix.value?.copy(speedMps = null)
            // Said once per loss, and not again and again with a receiver that comes and goes
            val now = System.nanoTime()
            val last = gpsLostSpokenNs
            if (last == null || now - last >= GPS_LOST_SPEECH_GAP_NS) {
                gpsLostSpokenNs = now
                speaker.speak(gpsLostText(lang), lang)
            }
        }
    }

    /** A route around all known closures of the trip. Only when there is none, one through them; their status then says so. */
    private suspend fun routeAround(fix: LocationFix, destination: RoutePoint, lang: NavLanguage): Pair<RouteResult, List<String>> {
        detours.prune(fix.timeMs)
        detours.avoid()?.let { avoid ->
            val around = engine.routeFrom(fix, destination, lang, avoid)
            if (around is RouteResult.Ok) return around to emptyList()
        }
        val plain = engine.routeFrom(fix, destination, lang)
        val crossed = if (plain is RouteResult.Ok) detours.crossedBy(plain.route.shape, fix.timeMs) else emptyList()
        return plain to crossed
    }

    /** A route that leaves the new [closure] without running into one that was avoided before, or null. */
    private suspend fun detour(fix: LocationFix, destination: RoutePoint, lang: NavLanguage, shape: List<RoutePoint>, closure: RouteEvent): Route? {
        val own = ClosureAvoidance.avoidFor(shape, closure)
        if (own.isEmpty) return null
        detours.prune(fix.timeMs)
        fun clear(r: Route) = EventFilter.project(listOf(closure.event), r.shape, nowMs = fix.timeMs).isEmpty()
        val all = engine.routeFrom(fix, destination, lang, detours.avoidWith(shape, closure) ?: own)
        if (all is RouteResult.Ok && clear(all.route)) return all.route
        if (detours.isEmpty) return null
        // The car may stand inside an old excluded strip: without the old ones, if the route keeps clear of them by itself
        val single = (engine.routeFrom(fix, destination, lang, own) as? RouteResult.Ok)?.route ?: return null
        return single.takeIf { clear(it) && detours.crossedBy(it.shape, fix.timeMs).isEmpty() }
    }

    private suspend fun run(destination: RoutePoint, keep: Boolean, resumed: SavedTrip?) {
        val lang = language()
        // The engine and the render path start now (the location and the route take a while anyway)
        speaker.warmUp(lang)
        // The destination is kept and the wait goes on: the driver need not choose it again when the position comes
        val first = freshFix() ?: run {
            mutableGpsLost.value = true
            freshFix((firstFixWaitMs - locationWaitMs).coerceAtLeast(0L))
        }
        mutableGpsLost.value = false
        if (first == null) {
            mutableState.value = NavigationState.Error(NavError.NO_LOCATION)
            return
        }
        val origin = first.point
        activeTrip?.noteFixTime(first.timeMs)
        if (resumed != null && activeTrip != null && !TripResume.valid(resumed, activeTrip.nowMs(), first.point)) {
            activeTrip.clear()
            mutableState.value = NavigationState.Idle
            return
        }
        val (firstResult, firstCrossed) = routeAround(first, destination, lang)
        var route = when (val r = firstResult) {
            is RouteResult.Ok -> r.route
            RouteResult.NoRoute -> {
                if (keep) activeTrip?.clear()
                return fail(NavError.NO_ROUTE)
            }
            RouteResult.NoTiles -> return fail(NavError.NO_TILES)
            is RouteResult.Failed -> return fail(NavError.FAILED, r.message)
        }
        noticeForTolls(route)
        val session = NavigationSession(route)
        val prompter = VoicePrompter(route, lang, speaker::extraStartDelaySeconds, speaker::predictedRenderSeconds, speaker::note, speaker::knownSpeechSeconds)
        // The first maneuvers are rendered at once, before the car gets near the first prompt; the arrival sentence
        // with them (it is known now, and a prompt that is not rendered when it is due has to wait for its render)
        speaker.prepare(
            prompter.prefetchTexts(VoiceInput(0, VoicePrompter.FAR_AWAY_METERS, null, false, false)) + VoicePrompter.arrivalText(lang) + VoicePrompter.reroutingText(lang),
            lang,
        )
        var nextRerouteMs = Long.MIN_VALUE
        // Full closures already dealt with (one re-route attempt each on a route line)
        val closuresHandled = HashSet<String>(detours.ids)
        var savedAtNs = System.nanoTime()
        // The maneuver whose prompts were last rendered ahead (-1: none yet; a new route starts again)
        var preparedIndex = -1
        var preparedRoute = route
        var preparedTexts = emptyList<String>()
        // The road event warnings that were last rendered ahead
        var preparedEventTexts = emptyList<String>()
        mutableState.value = NavigationState.Navigating(idleState(route), route.maneuvers.firstOrNull(), route)
        estimator = EtaEstimator(route.distanceMeters, route.durationSeconds)
        roadEvents?.begin(route)
        firstCrossed.forEach { roadEvents?.setClosureStatus(it, ClosureStatus.NO_ALTERNATIVE) }
        trips?.begin()
        loadLimits(route)

        armGpsWatch(lang)
        val guard = TunnelGuard(tunnelConfig)
        var rerouteJob: kotlinx.coroutines.Deferred<Pair<RouteResult, List<String>>>? = null
        var geometry = RouteGeometry(route.shape)
        // The "rerouting" ding and sentence were played for this off-route episode (a failed attempt is retried silently)
        var rerouteAnnounced = false
        // 17a: the way around a full closure is calculated beside the loop as well (it used to hold back every position and
        // every prompt for the seconds the calculation takes): the closure asked for, the route it was asked on, the answer
        var closureJob: kotlinx.coroutines.Deferred<Route?>? = null
        var closureAsked: RouteEvent? = null
        var closureRoute: Route? = null
        var lastEventAtMs = 0L
        // Fixes and clock ticks: each source keeps only its newest value while a reroute is calculated. The ticks make the
        // tunnel work: no fix arrives then, so only the clock moves the car along the route. The GPS watch sees every
        // position as it comes, also while the loop is busy
        merge(
            locations.updates().onEach { armGpsWatch(lang) }.conflate().map { TripEvent(it, now()) },
            ticks.conflate().map { TripEvent(null, it) },
        ).takeWhile { event ->
            // Diagnostics: the loop stood still (the main thread was busy, or no position and no tick came)
            val seenAt = now()
            if (lastEventAtMs != 0L && seenAt - lastEventAtMs >= LOOP_GAP_NOTE_MS) {
                speaker.note("nav: no position or tick handled for ${seenAt - lastEventAtMs}ms")
            }
            lastEventAtMs = seenAt
            val raw = event.fix
            raw?.let {
                trips?.onFix(it)
                activeTrip?.noteFixTime(it.timeMs)
                if (keep && System.nanoTime() - savedAtNs >= ActiveTripStore.REFRESH_MS * 1_000_000L) {
                    savedAtNs = System.nanoTime()
                    activeTrip?.save(SavedTrip(destination.lat, destination.lon))
                }
            }
            val reliable = raw?.takeIf { guard.isReliable(it) }
            var tunnel = false
            val fix: LocationFix
            var nav: NavState
            if (reliable != null) {
                // After a tunnel the matching starts again from the last place that was really seen: the estimate may be ahead
                guard.resumeProgress(event.atMs)?.let { session.rewindTo(it) }
                val longOutage = guard.outageOverCap(event.atMs)
                mutableSpeed.value = reliable.speedMps
                nav = session.update(reliable.point, reliable.speedMps, reliable.timeMs, reliable.accuracyM, reliable.bearingDeg)
                guard.onReliableFix(reliable, event.atMs, nav)
                // The safety net: after the hard cap a fix that is far from the route reroutes at once, no debounce
                if (longOutage && nav.offRoute && !nav.arrived) nav = nav.copy(needsReroute = true)
                fix = reliable
            } else {
                // No usable fix: in a tunnel the car is moved along the route by its last speed, otherwise nothing is known
                val estimate = guard.deadReckon(event.atMs, geometry.totalMeters) ?: return@takeWhile true
                tunnel = true
                nav = session.assume(estimate.progressMeters)
                val on = geometry.pointAt(nav.progressMeters) ?: return@takeWhile true
                fix = LocationFix(on, estimate.speedMps.toFloat(), estimate.timeMs, null, geometry.bearingAt(nav.progressMeters)?.toFloat())
            }
            if (!nav.offRoute) rerouteAnnounced = false
            // The reroute is calculated beside the loop (it can take seconds): positions keep flowing meanwhile and the
            // answer is applied by the first position after it is ready
            suspend fun applyReroute() {
            val pendingReroute = rerouteJob
            if (pendingReroute != null && pendingReroute.isCompleted) {
                rerouteJob = null
                val (answer, crossed) = pendingReroute.getCompleted()
                if (!nav.offRoute && !nav.needsReroute) {
                    // back on the old route meanwhile: the answer is dropped
                } else when (val r = answer) {
                    is RouteResult.Ok -> {
                        route = r.route
                        noticeForTolls(route)
                        session.replaceRoute(route)
                        geometry = RouteGeometry(route.shape)
                        prompter.replaceRoute(route)
                        roadEvents?.rerouted(route)
                        crossed.forEach { roadEvents?.setClosureStatus(it, ClosureStatus.NO_ALTERNATIVE) }
                        // A closure that could not be avoided from the old line may be avoidable from the new one
                        closuresHandled.clear()
                        closuresHandled += detours.ids
                        estimator = EtaEstimator(route.distanceMeters, route.durationSeconds)
                        loadLimits(route)
                        nav = session.update(fix.point, fix.speedMps, fix.timeMs, fix.accuracyM, fix.bearingDeg)
                        guard.onReliableFix(fix, event.atMs, nav)
                        rerouteAnnounced = false
                    }
                    // Keep the old route and try again later
                    else -> nextRerouteMs = fix.timeMs + rerouteRetryMs
                }
            }
            }
            applyReroute()
            if (rerouteJob == null && !tunnel && nav.needsReroute && fix.timeMs >= nextRerouteMs) {
                // Ding and "rerouting" first, then the new route is asked for
                val firstAttempt = !rerouteAnnounced
                if (!rerouteAnnounced) {
                    rerouteAnnounced = true
                    speaker.playDing(PromptPriority.URGENT, "reroute-ding")
                    speaker.speak(VoicePrompter.reroutingText(lang), lang, PromptPriority.URGENT, "reroute", REROUTE_PROMPT_VALID_MS)
                }
                val from = fix.point
                val heading = headingFor(fix)
                noteReroute(route, geometry, nav, from, origin, destination, fix.timeMs, heading, record = firstAttempt)
                val fromFix = fix
                rerouteJob = scope.async(SingleRequestRoute, start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) { routeAround(fromFix, destination, lang) }
                // an answer that is ready at once (cached, fast) is applied by this position already
                applyReroute()
            }
            mutableFix.value = RouteArrow.display(geometry, nav, fix)
            val events = roadEvents?.events?.value.orEmpty()
            // A full closure ahead on the route: re-route around it once, or say that no way around was found
            if (roadEvents != null && !tunnel && !nav.offRoute && !nav.arrived) {
                val closure = ClosureAvoidance.nextFull(events, nav.progressMeters, fix.timeMs)
                val id = closure?.event?.identifier
                if (closureJob == null && closure != null && id != null && id !in closuresHandled) {
                    closuresHandled += id
                    if (!ClosureAvoidance.canAvoid(closure, nav.progressMeters)) {
                        roadEvents.setClosureStatus(id, ClosureStatus.WARNING_ONLY)
                    } else {
                        val from = fix
                        val shape = route.shape
                        closureAsked = closure
                        closureRoute = route
                        closureJob = scope.async(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) { detour(from, destination, lang, shape, closure) }
                    }
                }
            }
            // The answer for a closure: applied by the first position after it is ready (at once when the engine answered at once)
            val closureAnswer = closureJob
            if (roadEvents != null && closureAnswer != null && closureAnswer.isCompleted && !tunnel) {
                closureJob = null
                val closure = closureAsked
                val askedOn = closureRoute
                closureAsked = null
                closureRoute = null
                val id = closure?.event?.identifier
                if (closure != null && id != null) {
                    if (askedOn !== route) {
                        // The route was replaced meanwhile (a reroute): the answer does not fit it, the closure is looked at again
                        closuresHandled -= id
                    } else {
                        // detour() only returns a route that really leaves the closed stretch
                        val newRoute = closureAnswer.getCompleted()
                        if (newRoute != null && !nav.arrived) {
                            detours.add(route.shape, closure)
                            route = newRoute
                            session.replaceRoute(route)
                            geometry = RouteGeometry(route.shape)
                            prompter.replaceRoute(route)
                            roadEvents.rerouted(route)
                            roadEvents.setClosureStatus(id, ClosureStatus.REROUTED)
                            estimator = EtaEstimator(route.distanceMeters, route.durationSeconds)
                            loadLimits(route)
                            nav = session.update(fix.point, fix.speedMps, fix.timeMs, fix.accuracyM, fix.bearingDeg)
                        } else {
                            roadEvents.setClosureStatus(id, ClosureStatus.NO_ALTERNATIVE)
                        }
                    }
                }
            }
            val limits = limitsWithWorks(loadedLimits.ifEmpty { route.speedLimits }, events, fix.timeMs)
            estimator.segments = loadedLimits.ifEmpty { route.speedLimits }
            estimator.observedSegments = limits
            if (!tunnel && !nav.offRoute && !nav.arrived) {
                estimator.onFix(fix.timeMs, nav.progressMeters, fix.speedMps?.toDouble())
                val est = estimator.estimate(nav.progressMeters, nav.timeRemainingSeconds, events, fix.timeMs)
                nav = nav.copy(timeRemainingSeconds = est.seconds, etaEstimated = est.estimated)
            }
            mutableLimit.value =
                if (nav.arrived) { limitHold.reset(); null }
                // Lost while this position was still being worked on
                else if (mutableGpsLost.value && !tunnel) null
                else limitHold.update(
                    if (nav.offRoute) null else SpeedLimits.limitAt(limits, nav.progressMeters, SpeedLimitHold.TAIL_METERS),
                    nav.progressMeters, fix.timeMs, nav.offRoute,
                    !nav.offRoute && SpeedLimits.unlimitedAt(limits, nav.progressMeters),
                )
            val index = nav.maneuverIndex
            mutableState.value = if (nav.arrived) {
                NavigationState.Arrived
            } else {
                NavigationState.Navigating(nav, route.maneuvers.getOrNull(index), route)
            }
            val voiceInput = VoiceInput(
                index, nav.distanceToManeuverMeters, fix.speedMps, nav.offRoute, nav.arrived,
                fixAgeSeconds = PositionPrediction.ageSeconds(fix.timeMs, now()),
            )
            // The prompts of a new next maneuver are rendered ahead, so they start without delay; again when the texts change with the speed
            val wanted = prompter.prefetchTexts(voiceInput)
            if (index != preparedIndex || route !== preparedRoute || wanted != preparedTexts) {
                preparedIndex = index
                preparedRoute = route
                preparedTexts = wanted
                speaker.prepare(wanted, lang)
            }
            val prompt = prompter.nextPrompt(voiceInput)
            val text = prompt?.text
            if (prompt != null) speaker.speak(prompt.text, lang, prompt.priority, prompt.key, prompt.validForMs)
            // The time to the next turn prompt for the other speakers (the EV trip uses the same gate)
            PromptWindow.publish(if (nav.arrived || nav.offRoute) VoicePrompter.NO_PROMPT_SECONDS else prompter.secondsUntilNextPrompt(voiceInput), System.currentTimeMillis())
            // The warning of a road event that comes into range soon is rendered ahead too (its text is known before it is due)
            if (roadEvents != null && !nav.arrived && !nav.offRoute) {
                val upcoming = roadEvents.upcomingWarningTexts(nav.progressMeters, lang)
                if (upcoming.isNotEmpty() && upcoming != preparedEventTexts) speaker.prepare(upcoming, lang)
                preparedEventTexts = upcoming
            }
            // A road event warning is INFO: it is spoken only into a free window ([InfoGate]): nothing plays or waits, the
            // last prompt ended a moment ago and no turn prompt is due while it is spoken. Otherwise it is offered again
            // on the next tick; one closer than [InfoGate.COMMIT_SILENT_METERS] that found no window is marked as spoken silently
            val eventText = roadEvents?.onProgress(nav.progressMeters, lang, fix.speedMps)
            if (eventText != null && !nav.arrived && !nav.offRoute) {
                val open = text == null && InfoGate.open(
                    speaker.isBusy(), speaker.msSinceSpeechEnd(), prompter.totalSeconds(eventText), prompter.secondsUntilNextPrompt(voiceInput),
                )
                if (open) {
                    speaker.speak(eventText, lang, PromptPriority.INFO, "event", null)
                    roadEvents?.warningSpoken()
                } else if (InfoGate.commitSilently(roadEvents?.pendingDistanceMeters() ?: Double.MAX_VALUE)) {
                    roadEvents?.warningSpoken()
                }
            }
            !nav.arrived
        }.onCompletion { rerouteJob?.cancel(); closureJob?.cancel() }.collect { }
        if (keep) activeTrip?.clear()
        trips?.finish()
        roadEvents?.stop()
    }

    // The limits come later than the route; until then (and when they are unknown) there is no limit
    // The sign keeps the last limit for a short stretch meanwhile (SpeedLimitHold). A failed or empty answer is asked once more
    private fun loadLimits(route: Route) {
        limitsJob?.cancel()
        loadedLimits = emptyList()
        limitHold.routeChanged()
        limitsJob = scope.launch {
            var limits: List<SpeedLimitSegment> = emptyList()
            for (attempt in 0..LIMITS_RETRIES) {
                limits = try {
                    speedLimits.speedLimits(route)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    warn("speed limits failed: ${e.javaClass.simpleName}: ${e.message}")
                    emptyList()
                }
                if (limits.isNotEmpty()) break
                if (attempt < LIMITS_RETRIES) delay(LIMITS_RETRY_MS) else warn("speed limits: no data for this route")
            }
            loadedLimits = limits
        }
    }

    private fun warn(message: String) {
        try {
            android.util.Log.w("NavLimits", message)
        } catch (_: Throwable) {
            // not available in plain JVM tests
        }
    }

    private fun limitsWithWorks(base: List<SpeedLimitSegment>, events: List<RouteEvent>, nowMs: Long): List<SpeedLimitSegment> {
        if (events.none { it.event.maxSpeedKmh != null }) return base
        val minute = nowMs / 60_000L
        if (base !== overlayBase || events !== overlayEvents || minute != overlayNowMinute) {
            overlaid = SpeedLimits.overlay(base, events, nowMs)
            overlayBase = base
            overlayEvents = events
            overlayNowMinute = minute
        }
        return overlaid
    }

    private suspend fun noticeForTolls(route: Route) {
        if (RouteRequestLog.tollNotice(avoidTolls(), route)) mutableTollNotices.tryEmit(Unit)
    }

    private fun fail(error: NavError, message: String? = null) {
        mutableState.value = NavigationState.Error(error, message)
    }

    /** The direction of travel for a route request: the fix bearing, only while the car really moves (else null). */
    private fun headingFor(fix: LocationFix): Float? {
        val bearing = fix.bearingDeg ?: return null
        val speed = fix.speedMps ?: return null
        return if (speed > HEADING_MIN_SPEED_MPS && bearing.isFinite()) bearing else null
    }

    /**
     * A re-route: a line in the diagnostics log for every attempt, and on the first attempt of an off-route episode
     * ([record]) the abandoned planned route in the route memory, for a later analysis of the daily trips.
     */
    private fun noteReroute(
        route: Route, geometry: RouteGeometry, nav: NavState, at: RoutePoint, origin: RoutePoint, destination: RoutePoint,
        timeMs: Long, heading: Float?, record: Boolean,
    ) {
        val street = route.maneuvers.getOrNull(nav.maneuverIndex)?.streetNames.orEmpty().joinToString("/")
        speaker.note(
            "reroute: %.5f,%.5f progress=%d street=%s heading=%s".format(
                java.util.Locale.ROOT, at.lat, at.lon, nav.progressMeters.toLong(), street.ifEmpty { "-" }, heading?.toInt()?.toString() ?: "-",
            ),
        )
        val memory = routeMemory ?: return
        if (!record) return
        val rec = try {
            RerouteRecord(timeMs, origin, destination, at, nav.progressMeters, street, RouteMemory.abandonedAhead(geometry, nav.progressMeters))
        } catch (e: Exception) {
            return
        }
        scope.launch(kotlinx.coroutines.Dispatchers.IO) {
            try { memory.record(rec) } catch (_: Exception) { }
        }
    }

    private fun idleState(route: Route) = NavState(
        progressMeters = 0.0,
        distanceRemainingMeters = route.distanceMeters,
        timeRemainingSeconds = route.durationSeconds,
        maneuverIndex = if (route.maneuvers.isEmpty()) -1 else 0,
        distanceToManeuverMeters = if (route.maneuvers.isEmpty()) route.distanceMeters else 0.0,
        distanceFromRouteMeters = 0.0,
        offRoute = false,
        needsReroute = false,
        arrived = false,
    )

    companion object {
        /** A route waits this long for the first position: the receiver may start cold with the box. */
        const val RESUME_WAIT_MS = 5 * 60_000L
        private const val GPS_LOST_SPEECH_GAP_NS = 120_000_000_000L

        internal fun gpsLostText(language: NavLanguage): String = when (language) {
            NavLanguage.ENGLISH -> "GPS signal lost."
            NavLanguage.GERMAN -> "GPS-Signal verloren."
        }
    }
}
