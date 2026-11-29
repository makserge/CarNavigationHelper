package com.smsoft.carnavigationhelper.nav

import com.smsoft.carnavigationhelper.nav.events.ClosureAvoidance
import com.smsoft.carnavigationhelper.nav.events.ClosureStatus
import com.smsoft.carnavigationhelper.nav.events.EventFilter
import com.smsoft.carnavigationhelper.nav.events.RoadEventTracker
import com.smsoft.carnavigationhelper.nav.events.RouteEvent
import com.smsoft.carnavigationhelper.trips.TripRecorder
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.flow.takeWhile
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

private const val LIMITS_RETRIES = 1
private const val LIMITS_RETRY_MS = 5_000L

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
    /** Posted speed limits along a route, loaded once per route without delaying the start. */
    private val speedLimits: SpeedLimitProvider = NoSpeedLimits,
    /** "Announce earlier" in seconds, read at every position update so a changed setting counts at once. */
) {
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

    private val mutableLimit = MutableStateFlow<Int?>(null)

    /** The posted speed limit in km/h at the car's position on the route, null when unknown or off the route. */
    val limitKmh: StateFlow<Int?> = mutableLimit.asStateFlow()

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

    private suspend fun freshFix(): LocationFix? =
        locations.lastLocation()?.takeIf { FixFreshness.isFresh(it, now(), maxFixAgeMs) }
            ?: withTimeoutOrNull(locationWaitMs) { locations.updates().firstOrNull() }

    fun beginPicking() {
        mutablePicking.value = true
    }

    fun start(destination: RoutePoint) {
        trips?.finish()
        job?.cancel()
        limitsJob?.cancel()
        loadedLimits = emptyList()
        limitHold.reset()
        mutableLimit.value = null
        speaker.stop()
        roadEvents?.stop()
        mutablePicking.value = false
        mutableState.value = NavigationState.Routing
        // The audio path is kept awake from now on (a trip is on its way), until it ends and the grace period is over
        speaker.setTripActive(AudioPathPolicy.SOURCE_NAV, true)
        job = scope.launch {
            try {
                run(destination)
                speaker.setTripActive(AudioPathPolicy.SOURCE_NAV, false)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                roadEvents?.stop()
                trips?.finish()
                mutableState.value = NavigationState.Error(NavError.FAILED, e.message)
                speaker.setTripActive(AudioPathPolicy.SOURCE_NAV, false)
            }
        }
    }

    fun stop() {
        trips?.finish()
        job?.cancel()
        job = null
        limitsJob?.cancel()
        loadedLimits = emptyList()
        limitHold.reset()
        mutableLimit.value = null
        speaker.stop()
        speaker.setTripActive(AudioPathPolicy.SOURCE_NAV, false)
        roadEvents?.stop()
        mutablePicking.value = false
        mutableSpeed.value = null
        mutableFix.value = null
        mutableState.value = NavigationState.Idle
    }

    private suspend fun run(destination: RoutePoint) {
        val lang = language()
        // The engine and the render path start now (the location and the route take a while anyway)
        speaker.warmUp(lang)
        val first = freshFix()
        if (first == null) {
            mutableState.value = NavigationState.Error(NavError.NO_LOCATION)
            return
        }
        var route = when (val r = engine.route(first.point, destination, lang)) {
            is RouteResult.Ok -> r.route
            RouteResult.NoRoute -> return fail(NavError.NO_ROUTE)
            RouteResult.NoTiles -> return fail(NavError.NO_TILES)
            is RouteResult.Failed -> return fail(NavError.FAILED, r.message)
        }
        val session = NavigationSession(route)
        val prompter = VoicePrompter(route, lang)
        // The first maneuvers are rendered at once, before the car gets near the first prompt
        if (route.maneuvers.isNotEmpty()) {
            speaker.prepare(prompter.prefetchTexts(VoiceInput(0, VoicePrompter.FAR_AWAY_METERS, null, false, false)), lang)
        }
        var nextRerouteMs = Long.MIN_VALUE
        // Full closures already dealt with (one re-route attempt each)
        val closuresHandled = HashSet<String>()
        // The maneuver whose prompts were last rendered ahead (-1: none yet; a new route starts again)
        var preparedIndex = -1
        var preparedRoute = route
        mutableState.value = NavigationState.Navigating(idleState(route), route.maneuvers.firstOrNull(), route)
        estimator = EtaEstimator(route.distanceMeters, route.durationSeconds)
        roadEvents?.begin(route)
        trips?.begin()
        loadLimits(route)

        locations.updates().conflate().takeWhile { fix ->
            trips?.onFix(fix)
            mutableSpeed.value = fix.speedMps
            mutableFix.value = fix
            var nav = session.update(fix.point, fix.speedMps, fix.timeMs)
            if (nav.needsReroute && fix.timeMs >= nextRerouteMs) {
                when (val r = engine.route(fix.point, destination, lang)) {
                    is RouteResult.Ok -> {
                        route = r.route
                        session.replaceRoute(route)
                        prompter.replaceRoute(route)
                        roadEvents?.rerouted(route)
                        estimator = EtaEstimator(route.distanceMeters, route.durationSeconds)
                        loadLimits(route)
                        nav = session.update(fix.point, fix.speedMps, fix.timeMs)
                    }
                    // Keep the old route and try again later
                    else -> nextRerouteMs = fix.timeMs + rerouteRetryMs
                }
            }
            val events = roadEvents?.events?.value.orEmpty()
            // A full closure ahead on the route: re-route around it once, or say that no way around was found
            if (roadEvents != null && !nav.offRoute && !nav.arrived) {
                val closure = ClosureAvoidance.nextFull(events, nav.progressMeters, fix.timeMs)
                val id = closure?.event?.identifier
                if (closure != null && id != null && id !in closuresHandled) {
                    closuresHandled += id
                    if (!ClosureAvoidance.canAvoid(closure, nav.progressMeters)) {
                        roadEvents.setClosureStatus(id, ClosureStatus.WARNING_ONLY)
                    } else {
                        val avoid = ClosureAvoidance.avoidFor(route.shape, closure)
                        val answer = if (avoid.isEmpty) null else engine.route(fix.point, destination, lang, avoid)
                        val newRoute = (answer as? RouteResult.Ok)?.route
                        // The new route must really leave the closed stretch
                        val clear = newRoute != null && EventFilter.project(listOf(closure.event), newRoute.shape, nowMs = fix.timeMs).isEmpty()
                        if (newRoute != null && clear) {
                            route = newRoute
                            session.replaceRoute(route)
                            prompter.replaceRoute(route)
                            roadEvents.rerouted(route)
                            roadEvents.setClosureStatus(id, ClosureStatus.REROUTED)
                            estimator = EtaEstimator(route.distanceMeters, route.durationSeconds)
                            loadLimits(route)
                            nav = session.update(fix.point, fix.speedMps, fix.timeMs)
                        } else {
                            roadEvents.setClosureStatus(id, ClosureStatus.NO_ALTERNATIVE)
                        }
                    }
                }
            }
            val limits = limitsWithWorks(loadedLimits.ifEmpty { route.speedLimits }, events, fix.timeMs)
            estimator.segments = loadedLimits.ifEmpty { route.speedLimits }
            estimator.observedSegments = limits
            if (!nav.offRoute && !nav.arrived) {
                estimator.onFix(fix.timeMs, nav.progressMeters, fix.speedMps?.toDouble())
                val est = estimator.estimate(nav.progressMeters, nav.timeRemainingSeconds, events, fix.timeMs)
                nav = nav.copy(timeRemainingSeconds = est.seconds, etaEstimated = est.estimated)
            }
            mutableLimit.value =
                if (nav.arrived) { limitHold.reset(); null }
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
            val voiceInput = VoiceInput(index, nav.distanceToManeuverMeters, fix.speedMps, nav.offRoute, nav.arrived)
            // The prompts of a new next maneuver are rendered ahead, so they start without delay
            if (index != preparedIndex || route !== preparedRoute) {
                preparedIndex = index
                preparedRoute = route
                speaker.prepare(prompter.prefetchTexts(voiceInput), lang)
            }
            val prompt = prompter.nextPrompt(voiceInput)
            val text = prompt?.text
            if (prompt != null) speaker.speak(prompt.text, lang, prompt.priority)
            // A road event warning never interrupts or follows directly after a driving instruction
            val eventText = roadEvents?.onProgress(nav.progressMeters, lang, fix.speedMps)
            // Only a warning that was really spoken counts as announced; a dropped one is offered again on the next tick
            if (text == null && eventText != null && !nav.arrived && !nav.offRoute) {
                speaker.speak(eventText, lang)
                roadEvents?.warningSpoken()
            }
            !nav.arrived
        }.collect { }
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

    private fun fail(error: NavError, message: String? = null) {
        mutableState.value = NavigationState.Error(error, message)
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

}
