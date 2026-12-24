package com.smsoft.carnavigationhelper.nav

import android.content.Context
import com.valhalla.valhalla.Valhalla
import com.valhalla.valhalla.ValhallaException
import com.valhalla.valhalla.config.ValhallaConfigFactory
import com.valhalla.valhalla.config.ValhallaConfigManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.Closeable
import java.io.File
import kotlin.concurrent.thread

/** Where the offline routing tiles live: one Valhalla tile extract (a .tar file) per installed region set. */
object RoutingFiles {
    fun routingDir(context: Context): File {
        val dir = context.getExternalFilesDir("routing") ?: File(context.filesDir, "routing")
        dir.mkdirs()
        return dir
    }

    /**
     * The tile extract to route with, or null when none is installed. The engine opens ONE extract, so when several
     * regions are installed the largest one is used (a route can not cross into another region's extract yet).
     */
    fun tilesFile(context: Context): File? = largest(routingDir(context).listFiles()?.toList().orEmpty())

    /** The largest *.tar of [files] (ties: first by name), or null. */
    fun largest(files: List<File>): File? =
        files.filter { it.isFile && it.extension == "tar" }
            .sortedBy { it.name }
            .maxByOrNull { it.length() }
}

/**
 * Offline routing with Valhalla on the phone. The engine is built once per tile file (building it maps the
 * tiles) and reused; it is closed when the tile file changes or when [close] is called.
 *
 * Valhalla actors are not thread safe and a cancelled coroutine does not stop a native call, so every call is
 * serialised: a second route waits (cancellably) for the first, and [close] and the engine swap take the same lock
 * as the native call (they wait for a running route instead of freeing the engine under it). Share ONE instance
 * per process.
 */
class ValhallaRoutingEngine(
    private val context: Context,
    private val routingFiles: () -> List<File> = { RoutingFiles.routingDir(context).listFiles()?.toList().orEmpty() },
    /** The route settings (route type, avoid tolls, field roads, ferries, motorways), read for each route. */
    private val options: () -> RouteOptions = { RouteOptions.DEFAULT },
) : RoutingEngine, SpeedLimitProvider, Closeable {
    // Callers queue here without blocking a thread; cancelling a waiting caller removes it from the queue
    private val queue = Mutex()
    // Held by the native calls and by close()
    private val lock = Any()
    private var engine: Valhalla? = null
    private var openedFor: String? = null

    override suspend fun route(from: RoutePoint, to: RoutePoint, language: NavLanguage): RouteResult =
        route(from, to, language, heading = null)

    override suspend fun route(from: RoutePoint, to: RoutePoint, language: NavLanguage, heading: Float?): RouteResult {
        // A re-route ([SingleRequestRoute]) is refined too, but with at most one more request and only when the first
        // answer came quickly (see [NumberedRoadRefiner.REROUTE_REFINE_BUDGET_MS])
        val reroute = kotlin.coroutines.coroutineContext[SingleRequestRoute.Key] != null
        return queue.withLock {
            withContext(Dispatchers.Default) { routeLocked(from, to, language, null, reroute = reroute, fromHeading = heading) }
        }
    }

    override suspend fun route(
        from: RoutePoint, to: RoutePoint, language: NavLanguage, avoid: com.smsoft.carnavigationhelper.nav.events.Avoid,
    ): RouteResult {
        val reroute = kotlin.coroutines.coroutineContext[SingleRequestRoute.Key] != null
        return queue.withLock {
            withContext(Dispatchers.Default) { routeLocked(from, to, language, avoid, reroute = reroute) }
        }
    }

    override suspend fun route(
        from: RoutePoint, to: RoutePoint, language: NavLanguage,
        avoid: com.smsoft.carnavigationhelper.nav.events.Avoid?, heading: StartHeading?,
    ): RouteResult {
        val reroute = kotlin.coroutines.coroutineContext[SingleRequestRoute.Key] != null
        return queue.withLock {
            withContext(Dispatchers.Default) { routeLocked(from, to, language, avoid, reroute = reroute, heading = heading) }
        }
    }

    /**
     * The tiles to route with: the largest extract, read from its tile folder when it is 4 GiB or more (see
     * [RoutingTileDir]). While that folder is being made, the largest extract below 4 GiB is used.
     */
    private fun tileSource(): File? {
        val choice = RoutingTileDir.choose(routingFiles())
        choice.pending?.let { RoutingTileDir.unpackInBackground(it) }
        return choice.dir ?: choice.tar
    }

    private fun routeLocked(
        from: RoutePoint, to: RoutePoint, language: NavLanguage, avoid: com.smsoft.carnavigationhelper.nav.events.Avoid?,
        reroute: Boolean = false, heading: StartHeading? = null, fromHeading: Float? = null,
    ): RouteResult {
        val requestStart = android.os.SystemClock.elapsedRealtime()
        val file = tileSource()
        if (file == null || !file.exists()) {
            val missing = RoutingTileDir.shortageBytes
            return if (missing > 0 && RoutingTileDir.choose(routingFiles()).pending != null) {
                RouteResult.Failed("Not enough free space to prepare the routing data: ${missing / (1024 * 1024) + 1} MB more needed")
            } else if (RoutingTileDir.isUnpacking()) {
                RouteResult.Failed("The routing data is being prepared, try again in a few minutes")
            } else {
                RouteResult.NoTiles
            }
        }
        return synchronized(lock) {
            val valhalla = try {
                engineFor(file)
            } catch (e: Exception) {
                return@synchronized RouteResult.Failed(e.message ?: "The routing engine could not start")
            }
            // Read from the preferences at each request (first route, re-route, EV legs all come through here)
            val opts = try { options() } catch (e: Exception) { RouteOptions.DEFAULT }
            var knownGoodOnly = false
            var relaxUnpaved = false
            var first = requestOnce(valhalla, ValhallaRouteParser.requestJson(from, to, language, avoid, opts, fromHeading = fromHeading, heading = heading), opts)
            // An option Valhalla rejects: the error is logged with the request and the route is tried once more with
            // only the options that worked before (route type), never silently without a trace
            if (first is RouteResult.Failed && opts.autoCosting() != opts.knownGoodCosting()) {
                knownGoodOnly = true
                val retry = ValhallaRouteParser.requestJson(from, to, language, avoid, opts, knownGoodOnly = true, fromHeading = fromHeading, heading = heading)
                log("route request retried with known good options only after: ${first.message}")
                first = requestOnce(valhalla, retry, opts, retried = true)
            } else if (first is RouteResult.NoRoute && opts.avoidUnpaved) {
                // Unpaved roads are excluded hard in the middle of a route: a place behind one has no route. One more
                // try with them allowed (tracks stay strongly discouraged)
                relaxUnpaved = true
                val retry = ValhallaRouteParser.requestJson(from, to, language, avoid, opts, relaxUnpaved = true, fromHeading = fromHeading, heading = heading)
                log("route request retried with unpaved roads allowed after: no route")
                first = requestOnce(valhalla, retry, opts, retried = true)
            }
            val firstRoute = (first as? RouteResult.Ok)?.route
            if (firstRoute == null || !opts.refinesNumbered) return@synchronized first
            val firstMs = android.os.SystemClock.elapsedRealtime() - requestStart
            if (reroute && firstMs > NumberedRoadRefiner.REROUTE_REFINE_BUDGET_MS) {
                log("numbered roads: re-route not refined, first answer took ${firstMs}ms")
                return@synchronized first
            }
            // Prefer numbered roads: stretches without a road number in the middle of the route are excluded and the
            // route is asked for again; the first route stays when the new one is not clearly better
            var lastRequest = ""
            val refineStart = android.os.SystemClock.elapsedRealtime()
            val outcome = try {
                val maxExtra = if (reroute) NumberedRoadRefiner.MAX_REROUTE_EXTRA_REQUESTS else NumberedRoadRefiner.MAX_EXTRA_REQUESTS
                NumberedRoadRefiner.refine(firstRoute, avoid, builtUp = { r -> builtUpParts(valhalla, r) }, maxExtraRequests = maxExtra) { more ->
                    lastRequest = ValhallaRouteParser.requestJson(from, to, language, more, opts, knownGoodOnly, relaxUnpaved, fromHeading = fromHeading, heading = heading)
                    requestOnce(valhalla, lastRequest, opts, retried = true, dump = false)
                }
            } catch (e: Exception) {
                log("numbered roads: check failed, first route kept: ${e.message}")
                return@synchronized first
            }
            if (outcome.extraRequests > 0) {
                val line = "numbered roads: reroute=$reroute extra_requests=${outcome.extraRequests} minor_m=${outcome.firstMinorMeters.toLong()}->${outcome.minorMeters.toLong()} " +
                    "time_s=${firstRoute.durationSeconds.toLong()}->${outcome.route.durationSeconds.toLong()} changed=${outcome.route !== firstRoute} " +
                    "total_ms=${android.os.SystemClock.elapsedRealtime() - refineStart} stretches=${outcome.stretches} excluded=${outcome.excludedPoints} " +
                    "reject=${outcome.rejectReason.ifEmpty { "-" }}"
                log(line)
                diagEvent(line)
            }
            if (outcome.route === firstRoute) return@synchronized first
            // the dump file holds the route that is driven
            dumpRoute(outcome.route, lastRequest, retried = true)
            RouteResult.Ok(outcome.route)
        }
    }

    /** The built-up parts of [route] (ONE trace_attributes call, [lock] held); empty on any failure, so today's rule applies. */
    private fun builtUpParts(valhalla: Valhalla, route: Route): List<MinorStretch> = try {
        val request = SpeedLimits.requestJson(route.shape)
        if (request == null) emptyList() else BuiltUpRoads.parse(valhalla.traceAttributesRaw(request), route.distanceMeters)
    } catch (e: Exception) {
        log("numbered roads: road class check failed: ${e.message}")
        emptyList()
    }

    private fun requestOnce(valhalla: Valhalla, request: String, opts: RouteOptions, retried: Boolean = false, dump: Boolean = true): RouteResult {
        val t0 = android.os.SystemClock.elapsedRealtime()
        var ms = 0L
        val result = try {
            ValhallaRouteParser.parse(valhalla.routeRaw(request).also { ms = android.os.SystemClock.elapsedRealtime() - t0 })
        } catch (e: ValhallaException.Internal) {
            ms = android.os.SystemClock.elapsedRealtime() - t0
            ValhallaRouteParser.errorResult(ValhallaRouteParser.codeFromMessage(e.message), e.message ?: "Routing failed")
        } catch (e: Exception) {
            RouteResult.Failed(e.message ?: "Routing failed")
        }
        when (result) {
            is RouteResult.Ok -> { val l = RouteRequestLog.line(opts, result.route) + " request_ms=$ms"; log(l); diagEvent("route request: $l"); if (dump) dumpRoute(result.route, request, retried) }
            is RouteResult.Failed -> log(RouteRequestLog.failure(opts, request, result.message))
            else -> log("route request result=$result options=${opts.autoCosting()}")
        }
        return result
    }

    // 10z2 diagnostic: the accepted route (polyline, maneuvers with points and lanes) in files/diag/route-dump.json, one summary line in the logs
    private fun dumpRoute(route: Route, request: String, retried: Boolean) {
        try {
            val sent = request.contains("\"turn_lanes\":true")
            val dir = java.io.File(context.applicationContext.filesDir, "diag").also { it.mkdirs() }
            java.io.File(dir, "route-dump.json").writeText(RouteDump.json(route, sent, retried))
            val line = RouteDump.summary(route, sent)
            log(line)
            com.smsoft.carnavigationhelper.diag.AnnounceDiagLog.get(context.applicationContext).event(line)
        } catch (_: Throwable) {
        }
    }

    private fun diagEvent(line: String) {
        try { com.smsoft.carnavigationhelper.diag.AnnounceDiagLog.get(context.applicationContext).event(line) } catch (_: Throwable) { }
    }

    private fun log(message: String) {
        try { android.util.Log.d("CarNavRoute", message) } catch (_: Throwable) { }
    }

    /**
     * The speed limit profile of [route]: ONE trace_attributes call (map_snap) on the route shape. Any failure gives an
     * empty profile, a missing limit never breaks the navigation.
     */
    override suspend fun speedLimits(route: Route): List<SpeedLimitSegment> {
        val request = SpeedLimits.requestJson(route.shape) ?: return emptyList()
        return queue.withLock {
            withContext(Dispatchers.Default) {
                val file = tileSource()
                if (file == null || !file.exists()) return@withContext emptyList()
                synchronized(lock) {
                    try {
                        val answer = engineFor(file).traceAttributesRaw(request)
                        SpeedLimits.scaleTo(SpeedLimits.parse(answer), RouteProgressShape(route.shape).totalMeters)
                    } catch (e: Exception) {
                        emptyList()
                    }
                }
            }
        }
    }

    // Called with [lock] held
    private fun engineFor(file: File): Valhalla {
        val key = EngineKey.of(file)
        engine?.let { if (openedFor == key) return it }
        engine?.close()
        engine = null
        openedFor = null
        val config = if (file.isDirectory) {
            ValhallaConfigFactory.usingTilesDir(file.absolutePath)
        } else {
            ValhallaConfigFactory.usingTileExtract(file.absolutePath)
        }
        val created = Valhalla(context.applicationContext, config, ValhallaConfigManager(context.applicationContext))
        engine = created
        openedFor = key
        // From here on nothing reads the extract this one replaces
        val tar = if (file.isDirectory) File(file.path.removeSuffix(RoutingTileDir.SUFFIX)) else file
        thread(isDaemon = true, name = "routing-superseded", priority = Thread.MIN_PRIORITY) { RoutingTileDir.deleteSupersededBy(tar) }
        return created
    }

    /** Waits for a running route, then frees the engine. */
    override fun close() {
        synchronized(lock) {
            engine?.close()
            engine = null
            openedFor = null
        }
    }
}

/** What identifies the tile file an engine was opened for: a replaced file under the same name needs a new engine. */
internal object EngineKey {
    fun of(path: String, lastModified: Long, length: Long): String = "$path|$lastModified|$length"
    fun of(file: File): String =
        if (file.isDirectory) {
            // a tile folder: its marker names the .tar it was made from
            of(file.absolutePath, File(file, RoutingTileDir.MARKER).lastModified(), File(file, RoutingTileDir.MARKER).length())
        } else {
            of(file.absolutePath, file.lastModified(), file.length())
        }
}
