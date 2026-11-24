package com.smsoft.carnavigationhelper.nav.events

import com.smsoft.carnavigationhelper.nav.NavLanguage
import com.smsoft.carnavigationhelper.nav.Route
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.coroutines.CoroutineContext

/**
 * Keeps the road events of the current route: asks the [client] for the autobahns on the route when a route starts
 * and every [intervalMs] while navigating, and offers the events near the route and ahead of the car in [events].
 * A road that cannot be loaded keeps its last result, so the events stay while the phone is offline. While the
 * setting is off ([enabled] false) nothing is requested and [events] is empty. Call all functions from one thread
 * (the [scope] dispatcher); the requests run on their own threads inside the client.
 *
 * [clock] (milliseconds) and [pause] (waiting between two checks) can be replaced in tests.
 */
class RoadEventTracker(
    private val client: AutobahnClient,
    private val enabled: suspend () -> Boolean,
    private val scope: CoroutineScope,
    private val intervalMs: Long = DEFAULT_INTERVAL_MS,
    private val clock: () -> Long = System::currentTimeMillis,
    private val pause: suspend (Long) -> Unit = { delay(it) },
    /** The loop looks at the setting and the due time this often. */
    private val pollMs: Long = 10_000L,
    /** A reroute onto the same roads refreshes only when the last refresh is older than this. */
    private val rerouteGapMs: Long = 60_000L,
    /** Where the (CPU heavy) matching of events to the route runs; the result is published on the [scope] dispatcher. */
    private val computeContext: CoroutineContext = Dispatchers.Default,
) {
    companion object {
        const val DEFAULT_INTERVAL_MS = 5 * 60_000L
        const val RETRY_MS = 30_000L
    }

    private val mutableEvents = MutableStateFlow<List<RouteEvent>>(emptyList())

    /** Events near the route and not behind the car, nearest first. */
    val events: StateFlow<List<RouteEvent>> = mutableEvents.asStateFlow()

    private val announcer = RoadEventAnnouncer()
    private var job: Job? = null
    private var route: Route? = null
    private var roads: List<String> = emptyList()
    private var cache: Map<Pair<String, RoadEventType>, List<RoadEvent>> = emptyMap()
    private var projected: List<RouteEvent> = emptyList()
    private var progress = 0.0
    private var nextDueMs = 0L
    private var lastRefreshMs = Long.MIN_VALUE / 2
    private var projectJob: Job? = null
    private var generation = 0
    private var pending: RoadEventAnnouncer.Warning? = null

    /** A navigation starts with [route]: refresh now and then every [intervalMs]. */
    fun begin(route: Route) {
        stop()
        this.route = route
        roads = AutobahnRoads.of(route.maneuvers)
        nextDueMs = 0L
        projected = emptyList()
        reproject()
        job = scope.launch { loop() }
    }

    /** The route was replaced after a reroute. Events are placed on the new line, refreshed if the roads changed. */
    fun rerouted(route: Route) {
        if (job == null) return
        this.route = route
        val newRoads = AutobahnRoads.of(route.maneuvers)
        val changed = newRoads != roads
        roads = newRoads
        cache = cache.filterKeys { it.first in newRoads }
        progress = 0.0
        if (changed || clock() - lastRefreshMs >= rerouteGapMs) nextDueMs = 0L
        // Distances along the old line mean nothing on the new one
        projected = emptyList()
        publish()
        reproject()
    }

    fun stop() {
        job?.cancel()
        job = null
        route = null
        roads = emptyList()
        cache = emptyMap()
        projected = emptyList()
        progress = 0.0
        generation++
        projectJob?.cancel()
        projectJob = null
        pending = null
        announcer.reset()
        publish()
    }

    /**
     * The car is [progressMeters] along the route. Returns the text of a warning to speak now, or null. The warning is
     * not yet counted as spoken: call [warningSpoken] after it was really spoken, otherwise it is offered again.
     */
    fun onProgress(progressMeters: Double, language: NavLanguage): String? {
        progress = progressMeters
        publish()
        pending = announcer.peek(mutableEvents.value, progressMeters, language)
        return pending?.text
    }

    /** The warning returned by the last [onProgress] was spoken: it is not announced again. */
    fun warningSpoken() {
        pending?.let { announcer.commit(it.id) }
        pending = null
    }

    /** Loads all roads of the route and all three event types once. Keeps the old events of what fails. */
    suspend fun refreshNow() {
        val current = roads
        if (current.isEmpty()) return
        val keys = current.flatMap { road -> RoadEventType.entries.map { road to it } }
        val results = coroutineScope {
            keys.map { key -> async { key to client.fetch(key.first, key.second) } }.awaitAll()
        }
        if (roads != current) return // the route changed while loading
        val updated = HashMap(cache.filterKeys { it in keys })
        var anySuccess = false
        for ((key, list) in results) {
            if (list != null) {
                updated[key] = list
                anySuccess = true
            }
        }
        cache = updated
        if (anySuccess) lastRefreshMs = clock()
        reproject()
        projectJob?.join()
    }

    private suspend fun loop() {
        while (true) {
            val on = try {
                enabled()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                true
            }
            if (!on) {
                if (cache.isNotEmpty()) {
                    cache = emptyMap()
                    reproject()
                }
                nextDueMs = 0L
            } else if (clock() >= nextDueMs) {
                val before = lastRefreshMs
                val roadsBefore = roads
                refreshNow()
                // A failed refresh (no signal in a tunnel or a dead zone) is retried soon, not after the full interval
                nextDueMs = if (roads != roadsBefore) 0L // rerouted onto other roads during the load: load those at once
                else clock() + if (lastRefreshMs != before || roads.isEmpty()) intervalMs else RETRY_MS
            }
            pause(pollMs)
        }
    }

    /** Matches the cached events to the route on [computeContext]; a newer call replaces an older, still running one. */
    private fun reproject() {
        val r = route
        generation++
        projectJob?.cancel()
        if (r == null) {
            projectJob = null
            projected = emptyList()
            publish()
            return
        }
        val gen = generation
        val all = cache.values.flatten()
        projectJob = scope.launch {
            val result = withContext(computeContext) { EventFilter.project(all, r.shape) }
            if (gen == generation) {
                projected = result
                publish()
            }
        }
    }

    private fun publish() {
        mutableEvents.value = EventFilter.ahead(projected, progress)
    }
}
