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
) : RoutingEngine, SpeedLimitProvider, Closeable {
    // Callers queue here without blocking a thread; cancelling a waiting caller removes it from the queue
    private val queue = Mutex()
    // Held by the native calls and by close()
    private val lock = Any()
    private var engine: Valhalla? = null
    private var openedFor: String? = null

    override suspend fun route(from: RoutePoint, to: RoutePoint, language: NavLanguage): RouteResult =
        queue.withLock {
            withContext(Dispatchers.Default) { routeLocked(from, to, language, null) }
        }

    override suspend fun route(
        from: RoutePoint, to: RoutePoint, language: NavLanguage, avoid: com.smsoft.carnavigationhelper.nav.events.Avoid,
    ): RouteResult =
        queue.withLock {
            withContext(Dispatchers.Default) { routeLocked(from, to, language, avoid) }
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

    private fun routeLocked(from: RoutePoint, to: RoutePoint, language: NavLanguage, avoid: com.smsoft.carnavigationhelper.nav.events.Avoid?): RouteResult {
        val file = tileSource()
        if (file == null || !file.exists()) {
            return if (RoutingTileDir.isUnpacking()) {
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
            try {
                ValhallaRouteParser.parse(valhalla.routeRaw(ValhallaRouteParser.requestJson(from, to, language, avoid)))
            } catch (e: ValhallaException.Internal) {
                ValhallaRouteParser.errorResult(
                    ValhallaRouteParser.codeFromMessage(e.message),
                    e.message ?: "Routing failed"
                )
            } catch (e: Exception) {
                RouteResult.Failed(e.message ?: "Routing failed")
            }
        }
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
