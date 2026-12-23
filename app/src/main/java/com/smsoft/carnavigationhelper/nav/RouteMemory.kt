package com.smsoft.carnavigationhelper.nav

import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.io.File
import kotlin.math.cos
import kotlin.math.floor

/**
 * One re-route: where the car left the planned route, and the part of the planned route it did not drive. Collected for
 * a later analysis of the daily trips (which roads the route keeps choosing and the driver keeps leaving). Nothing is
 * learned from it yet.
 */
data class RerouteRecord(
    val timeMs: Long,
    val origin: RoutePoint,
    val destination: RoutePoint,
    /** Where the reroute was asked (the car's position). */
    val deviation: RoutePoint,
    /** Progress along the abandoned route in meters when it was left. */
    val progressMeters: Double,
    /** The street names of the maneuver the car was on, may be empty. */
    val street: String,
    /** The next [RouteMemory.ABANDONED_AHEAD_METERS] of the abandoned planned route, thinned. */
    val abandoned: List<RoutePoint>,
)

object RouteMemory {
    /** About this many meters of the abandoned route are kept. */
    const val ABANDONED_AHEAD_METERS = 1_500.0

    /** One point of the abandoned route every this many meters. */
    const val ABANDONED_STEP_METERS = 100.0

    /** Origin and destination are rounded to cells of about this size, so trips of the same day route fall together. */
    const val CELL_METERS = 300.0

    /** The lines kept in the file; older ones are dropped. */
    const val MAX_LINES = 200

    const val FILE_NAME = "route_memory.jsonl"

    private const val METERS_PER_DEG_LAT = 111_320.0

    /** The cell of [p] as "lat,lon" of its south-west corner, about [CELL_METERS] in size. */
    fun cell(p: RoutePoint): String {
        val dLat = CELL_METERS / METERS_PER_DEG_LAT
        val lat = floor(p.lat / dLat) * dLat
        // the longitude step of the whole row (from its south edge), so every place of a cell gets the same cell
        val dLon = CELL_METERS / (METERS_PER_DEG_LAT * cos(Math.toRadians(lat)).coerceAtLeast(0.01))
        val lon = floor(p.lon / dLon) * dLon
        return "%.4f,%.4f".format(java.util.Locale.ROOT, lat, lon)
    }

    /** The planned route ahead of [progressMeters] on [geometry], one point every [ABANDONED_STEP_METERS]. */
    fun abandonedAhead(geometry: RouteGeometry, progressMeters: Double): List<RoutePoint> {
        val end = minOf(geometry.totalMeters, progressMeters + ABANDONED_AHEAD_METERS)
        val out = ArrayList<RoutePoint>()
        var at = progressMeters.coerceAtLeast(0.0)
        while (at < end) {
            geometry.pointAt(at)?.let { out += it }
            at += ABANDONED_STEP_METERS
        }
        geometry.pointAt(end)?.let { if (out.lastOrNull() != it) out += it }
        return out
    }

    /** One JSON line for [r]; coordinates rounded to about 1 m. */
    fun line(r: RerouteRecord): String = buildJsonObject {
        put("ts", r.timeMs)
        put("origin", cell(r.origin))
        put("dest", cell(r.destination))
        put("dev", buildJsonArray { add(round5(r.deviation.lat)); add(round5(r.deviation.lon)) })
        put("progress_m", r.progressMeters.toLong())
        put("street", r.street)
        put("abandoned", buildJsonArray {
            for (p in r.abandoned) add(buildJsonArray { add(round5(p.lat)); add(round5(p.lon)) })
        })
    }.toString()

    private fun round5(v: Double): kotlinx.serialization.json.JsonPrimitive =
        kotlinx.serialization.json.JsonPrimitive(Math.round(v * 100_000.0) / 100_000.0)
}

/** Where re-routes are recorded. */
fun interface RerouteRecorder {
    fun record(r: RerouteRecord)
}

/**
 * The re-routes as JSON lines in [file] (filesDir/route_memory.jsonl), at most [maxLines]; the oldest are dropped.
 * Thread safe; a failing write is ignored (it is only collected for analysis).
 */
class RouteMemoryStore(private val file: File, private val maxLines: Int = RouteMemory.MAX_LINES) : RerouteRecorder {
    private val lock = Any()

    override fun record(r: RerouteRecord) = append(RouteMemory.line(r))

    fun append(line: String) {
        synchronized(lock) {
            try {
                file.parentFile?.mkdirs()
                val old = if (file.exists()) file.readLines().filter { it.isNotBlank() } else emptyList()
                val kept = (old + line).takeLast(maxLines)
                val tmp = File(file.path + ".tmp")
                tmp.writeText(kept.joinToString("\n", postfix = "\n"))
                if (!tmp.renameTo(file)) {
                    file.delete()
                    tmp.renameTo(file)
                }
            } catch (_: Exception) {
            }
        }
    }

    fun lines(): List<String> = synchronized(lock) {
        try { if (file.exists()) file.readLines().filter { it.isNotBlank() } else emptyList() } catch (_: Exception) { emptyList() }
    }

    companion object {
        fun inFilesDir(filesDir: File) = RouteMemoryStore(File(filesDir, RouteMemory.FILE_NAME))
    }
}
