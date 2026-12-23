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
 * Keeps the road events of the current route from the [sources]: the sources whose coverage meets the route corridor are
 * asked when a route starts and then every poll interval of each source while navigating; [events] offers the events
 * near the route and ahead of the car. Each source has its own cache, due time and failure handling: a source that
 * cannot be loaded keeps its last result (up to its max age) and never disturbs another. While the setting is off
 * ([enabled] false) or a source is switched off ([sourceEnabled]) nothing is requested from it and its events are gone.
 * Duplicates between two sources are merged ([EventDedup]). Call all functions from one thread (the [scope]
 * dispatcher); the requests run on their own threads inside the sources.
 *
 * [clock] (milliseconds) and [pause] (waiting between two checks) can be replaced in tests.
 */
class RoadEventTracker(
    /** In priority order: an event of an earlier source wins a duplicate. */
    private val sources: List<RoadDataSource>,
    private val enabled: suspend () -> Boolean,
    private val scope: CoroutineScope,
    /** The per-source setting. */
    private val sourceEnabled: suspend (String) -> Boolean = { true },
    private val clock: () -> Long = System::currentTimeMillis,
    private val pause: suspend (Long) -> Unit = { delay(it) },
    /** The loop looks at the setting and the due time this often. */
    private val pollMs: Long = 10_000L,
    /** A reroute onto the same roads refreshes only when the last refresh is older than this. */
    private val rerouteGapMs: Long = 60_000L,
    /** Where the (CPU heavy) matching of events to the route runs; the result is published on the [scope] dispatcher. */
    private val computeContext: CoroutineContext = Dispatchers.Default,
) {
    /** The Autobahn API alone, as before the source registry existed. */
    constructor(
        client: AutobahnClient,
        enabled: suspend () -> Boolean,
        scope: CoroutineScope,
        intervalMs: Long = DEFAULT_INTERVAL_MS,
        clock: () -> Long = System::currentTimeMillis,
        pause: suspend (Long) -> Unit = { delay(it) },
        pollMs: Long = 10_000L,
        rerouteGapMs: Long = 60_000L,
        computeContext: CoroutineContext = Dispatchers.Default,
    ) : this(listOf(AutobahnSource(client, intervalMs)), enabled, scope, { true }, clock, pause, pollMs, rerouteGapMs, computeContext)

    companion object {
        const val DEFAULT_INTERVAL_MS = 5 * 60_000L
        const val RETRY_MS = 30_000L

        /** Never spoken from data older than this (three poll intervals). */
        const val ANNOUNCE_MAX_DATA_AGE_MS = 15 * 60_000L

        /** Not even shown from data older than this (a long offline stretch); a source may set a shorter or longer [RoadDataSource.maxAgeMs]. */
        const val DISPLAY_MAX_DATA_AGE_MS = 60 * 60_000L

        /** An event this close to being announced is checked again when its data is older than [EARLY_REFRESH_AGE_MS]. */
        const val EARLY_REFRESH_METERS = RoadEventAnnouncer.ANNOUNCE_METERS + 3_000.0
        const val EARLY_REFRESH_AGE_MS = 60_000L
    }

    private val mutableEvents = MutableStateFlow<List<RouteEvent>>(emptyList())

    /** Events near the route and not behind the car, nearest first. */
    val events: StateFlow<List<RouteEvent>> = mutableEvents.asStateFlow()

    private val announcer = RoadEventAnnouncer()
    private var job: Job? = null
    private var route: Route? = null
    private var corridor: Corridor? = null
    private var selected: List<RoadDataSource> = emptyList()
    private val requestKeys = HashMap<String, String>()
    private val cache = HashMap<String, List<RoadEvent>>()
    private val dueMs = HashMap<String, Long>()
    private val byId = sources.associateBy { it.id }
    private var projected: List<RouteEvent> = emptyList()
    private var progress = 0.0
    private var lastRefreshMs = Long.MIN_VALUE / 2
    private var projectJob: Job? = null
    private var generation = 0
    private var lastProjectMinute = Long.MIN_VALUE
    private var pending: RoadEventAnnouncer.Warning? = null
    private val closureStatus = HashMap<String, ClosureStatus>()

    // When each event was last seen in a successful answer; an offline stretch lets the data age
    private val seenAtMs = HashMap<String, Long>()
    private var lastEarlyAttemptMs = Long.MIN_VALUE / 2

    /** A navigation starts with [route]: refresh now and then at the poll interval of each source. */
    fun begin(route: Route) {
        stop()
        this.route = route
        val c = Corridor.of(route)
        corridor = c
        selected = SourceSelector.select(sources, c)
        for (s in selected) {
            requestKeys[s.id] = s.requestKey(c)
            dueMs[s.id] = 0L
        }
        projected = emptyList()
        reproject()
        job = scope.launch { loop() }
    }

    /** The route was replaced after a reroute. Events are placed on the new line; a source whose request changed is refreshed. */
    fun rerouted(route: Route) {
        if (job == null) return
        this.route = route
        val c = Corridor.of(route)
        corridor = c
        val newSelected = SourceSelector.select(sources, c)
        var changed = false
        val ids = newSelected.map { it.id }.toSet()
        for (gone in selected.filter { it.id !in ids }) {
            cache.remove(gone.id)
            dueMs.remove(gone.id)
            requestKeys.remove(gone.id)
            changed = true
        }
        for (s in newSelected) {
            val key = s.requestKey(c)
            if (requestKeys[s.id] != key) {
                cache.remove(s.id)
                dueMs[s.id] = 0L
                requestKeys[s.id] = key
                changed = true
            }
        }
        selected = newSelected
        progress = 0.0
        if (changed || clock() - lastRefreshMs >= rerouteGapMs) selected.forEach { dueMs[it.id] = 0L }
        // Distances along the old line mean nothing on the new one
        projected = emptyList()
        publish()
        reproject()
    }

    fun stop() {
        job?.cancel()
        job = null
        route = null
        corridor = null
        selected = emptyList()
        requestKeys.clear()
        cache.clear()
        dueMs.clear()
        seenAtMs.clear()
        closureStatus.clear()
        sources.forEach { it.reset() }
        projected = emptyList()
        progress = 0.0
        generation++
        projectJob?.cancel()
        projectJob = null
        pending = null
        announcer.reset()
        publish()
    }

    /** What was done about a full closure on the route; shown with the event. */
    fun setClosureStatus(identifier: String, status: ClosureStatus) {
        if (closureStatus[identifier] == status) return
        closureStatus[identifier] = status
        publish()
    }

    /**
     * The car is [progressMeters] along the route. Returns the text of a warning to speak now, or null. The warning is
     * not yet counted as spoken: call [warningSpoken] after it was really spoken, otherwise it is offered again.
     */
    fun onProgress(progressMeters: Double, language: NavLanguage, speedMps: Float? = null): String? {
        progress = progressMeters
        publish()
        val now = clock()
        pending = announcer.peek(mutableEvents.value, progressMeters, language, now, speedMps) { e ->
            now - (seenAtMs[e.event.identifier] ?: Long.MIN_VALUE / 2) <= ANNOUNCE_MAX_DATA_AGE_MS
        }
        return pending?.text
    }

    /** The warning texts that will most likely be spoken soon ([RoadEventAnnouncer.upcomingTexts]): rendered ahead by the caller. */
    fun upcomingWarningTexts(progressMeters: Double, language: NavLanguage): List<String> =
        announcer.upcomingTexts(mutableEvents.value, progressMeters, language)

    /** The sources owning the next unspoken events that are within [EARLY_REFRESH_METERS] with data older than a minute. */
    private fun earlyRefreshSources(now: Long): List<RoadDataSource> {
        if (now - lastEarlyAttemptMs < EARLY_REFRESH_AGE_MS) return emptyList()
        val ids = mutableEvents.value.filter { e ->
            val d = e.distanceAlongMeters - progress
            d in 0.0..EARLY_REFRESH_METERS && !e.event.moving && announcer.notYetSpoken(e.event.identifier) &&
                now - (seenAtMs[e.event.identifier] ?: Long.MIN_VALUE / 2) > EARLY_REFRESH_AGE_MS
        }.map { it.event.sourceId }.toSet()
        return selected.filter { it.earlyRefresh && it.id in ids }
    }

    /** Distance in meters to the event of the warning returned by the last [onProgress], null when there is none. */
    fun pendingDistanceMeters(): Double? = pending?.distanceMeters

    /** The warning returned by the last [onProgress] was spoken: it is not announced again. */
    fun warningSpoken() {
        pending?.let { announcer.commit(it.id) }
        pending = null
    }

    /** Loads all selected sources once. Keeps the old events of what fails. */
    suspend fun refreshNow() {
        val list = selected.filter { isOn(it) }
        if (list.isEmpty()) return
        refresh(list)
        reproject()
        projectJob?.join()
    }

    private suspend fun isOn(s: RoadDataSource): Boolean = try {
        sourceEnabled(s.id)
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        true
    }

    /** Asks [list] in parallel; one failing source never affects another. */
    private suspend fun refresh(list: List<RoadDataSource>) {
        val c = corridor ?: return
        val startNow = clock()
        val results = coroutineScope {
            list.map { s ->
                async {
                    s to try {
                        s.fetch(c, startNow)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        null
                    }
                }
            }.awaitAll()
        }
        if (corridor !== c) return // the route changed while loading
        val now = clock()
        for ((s, r) in results) {
            if (r != null && r.ok) {
                cache[s.id] = r.events
                for (ev in r.events) if (ev.identifier !in r.staleIds) seenAtMs[ev.identifier] = now
                lastRefreshMs = now
                dueMs[s.id] = now + s.pollIntervalMs
            } else {
                dueMs[s.id] = now + minOf(s.retryMs, s.pollIntervalMs)
            }
        }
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
                    cache.clear()
                    reproject()
                }
                selected.forEach { dueMs[it.id] = 0L }
            } else {
                val now = clock()
                val active = ArrayList<RoadDataSource>()
                var dropped = false
                for (s in selected) {
                    if (isOn(s)) {
                        active += s
                    } else {
                        if (cache.remove(s.id) != null) dropped = true
                        dueMs[s.id] = 0L
                    }
                }
                if (dropped) reproject()
                val early = earlyRefreshSources(now)
                val due = active.filter { now >= (dueMs[it.id] ?: 0L) || it in early }
                if (due.isNotEmpty()) {
                    lastEarlyAttemptMs = clock()
                    refresh(due)
                    reproject()
                    projectJob?.join()
                }
            }
            // The time windows of short-term works open and close: place the cached events again once a minute
            if (route != null && clock() / 60_000L != lastProjectMinute) reproject()
            pause(pollMs)
        }
    }

    /** Matches the cached events to the route on [computeContext]; a newer call replaces an older, still running one. */
    private fun reproject() {
        val r = route
        generation++
        lastProjectMinute = clock() / 60_000L
        projectJob?.cancel()
        if (r == null) {
            projectJob = null
            projected = emptyList()
            publish()
            return
        }
        val gen = generation
        val nowForAge = clock()
        // Data from a long offline stretch is no longer shown
        val all = cache.values.flatten().filter { e ->
            val maxAge = byId[e.sourceId]?.maxAgeMs ?: DISPLAY_MAX_DATA_AGE_MS
            nowForAge - (seenAtMs[e.identifier] ?: nowForAge) <= maxAge
        }
        val ages = HashMap<String, Long>()
        for (e in all) ages[e.identifier] = nowForAge - (seenAtMs[e.identifier] ?: nowForAge)
        val order = sources.map { it.id }
        projectJob = scope.launch {
            val now = clock()
            lastProjectMinute = now / 60_000L
            val result = withContext(computeContext) {
                val placed = EventFilter.project(all, r.shape, nowMs = now)
                EventDedup.merge(placed) { id -> order.indexOf(id).let { if (it < 0) Int.MAX_VALUE else it } }
                    .map { it.copy(dataAgeMs = ages[it.event.identifier] ?: 0L) }
            }
            if (gen == generation) {
                projected = result
                publish()
            }
        }
    }

    private fun publish() {
        val ahead = EventFilter.ahead(projected, progress)
        mutableEvents.value = if (closureStatus.isEmpty()) ahead
        else ahead.map { e -> closureStatus[e.event.identifier]?.let { e.copy(closureStatus = it) } ?: e }
    }
}
