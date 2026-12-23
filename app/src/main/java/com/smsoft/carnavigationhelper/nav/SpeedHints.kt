package com.smsoft.carnavigationhelper.nav

import android.database.sqlite.SQLiteDatabase
import com.smsoft.carnavigationhelper.nav.search.PlacesStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.cos
import kotlin.math.sqrt

/**
 * A limit the map tiles do not carry but the OSM extract does (30/20/10 zones, living streets, built-up roads with
 * "urban" tags and no number), bundled in the region places database as table speed_hints
 * (tools/build_speed_hints.py). [points] is the polyline of the way.
 */
class SpeedHint(val kmh: Int, val points: List<RoutePoint>)

/** Where the hints come from; a failure or missing data gives an empty list. */
interface SpeedHintSource {
    suspend fun near(minLat: Double, minLon: Double, maxLat: Double, maxLon: Double): List<SpeedHint>
}

object NoSpeedHints : SpeedHintSource {
    override suspend fun near(minLat: Double, minLon: Double, maxLat: Double, maxLon: Double): List<SpeedHint> = emptyList()
}

/** Pure part (unit-tested): which hint belongs to a route stretch. */
object SpeedHints {
    /** A hint counts for a route point when its way is this close (meters). */
    const val MAX_DISTANCE_METERS = 14.0

    /** Sample points per route segment. */
    const val SAMPLES = 3

    /** Meters from [p] to the polyline [way] (planar approximation around [p]); infinity for fewer than 2 points. */
    fun distanceTo(p: RoutePoint, way: List<RoutePoint>): Double {
        if (way.size < 2) return Double.POSITIVE_INFINITY
        val kLat = 111_320.0
        val kLon = 111_320.0 * cos(Math.toRadians(p.lat))
        var best = Double.POSITIVE_INFINITY
        for (i in 0 until way.size - 1) {
            val ax = (way[i].lon - p.lon) * kLon
            val ay = (way[i].lat - p.lat) * kLat
            val bx = (way[i + 1].lon - p.lon) * kLon
            val by = (way[i + 1].lat - p.lat) * kLat
            val dx = bx - ax
            val dy = by - ay
            val len2 = dx * dx + dy * dy
            val t = if (len2 <= 0.0) 0.0 else ((-ax * dx - ay * dy) / len2).coerceIn(0.0, 1.0)
            val ex = ax + t * dx
            val ey = ay + t * dy
            val d = sqrt(ex * ex + ey * ey)
            if (d < best) best = d
        }
        return best
    }

    /** The limit of the hint way nearest to [p] within [MAX_DISTANCE_METERS], null when there is none. */
    fun nearest(p: RoutePoint, hints: List<SpeedHint>): Int? {
        var best: SpeedHint? = null
        var bestD = MAX_DISTANCE_METERS
        for (h in hints) {
            val d = distanceTo(p, h.points)
            if (d <= bestD) {
                bestD = d
                best = h
            }
        }
        return best?.kmh
    }

    /** True for a segment a hint may fill: no tagged limit (a limit inferred from the road class does not count as tagged). */
    fun isGap(s: SpeedLimitSegment): Boolean = (s.limitKmh == null && !s.unlimited) || s.inferred

    /** The limit for the route stretch [from]..[to] of [shape]: the hint at most of the sample points, null otherwise. */
    fun limitFor(shape: RouteProgressShape, from: Double, to: Double, hints: List<SpeedHint>): Int? {
        if (hints.isEmpty() || to <= from) return null
        val votes = HashMap<Int, Int>()
        for (i in 0 until SAMPLES) {
            val at = from + (to - from) * (i + 1) / (SAMPLES + 1)
            val p = shape.pointAt(at) ?: continue
            nearest(p, hints)?.let { votes.merge(it, 1, Int::plus) }
        }
        val top = votes.maxByOrNull { it.value } ?: return null
        return if (top.value * 2 > SAMPLES) top.key else null
    }

    /** A gap is decided in pieces of about this length (meters): a village inside a long untagged stretch gets its limit. */
    const val PIECE_METERS = 60.0

    /** The gap [s] cut into pieces of about [PIECE_METERS], each decided by [limitFor]; neighbours with the same result merged. */
    fun pieces(shape: RouteProgressShape, s: SpeedLimitSegment, hints: List<SpeedHint>): List<SpeedLimitSegment> {
        val length = s.endMeters - s.startMeters
        if (hints.isEmpty() || length <= 0.0) return listOf(s)
        val n = kotlin.math.max(1, kotlin.math.ceil(length / PIECE_METERS).toInt())
        val out = ArrayList<SpeedLimitSegment>()
        for (i in 0 until n) {
            val from = if (i == 0) s.startMeters else s.startMeters + length * i / n
            val to = if (i == n - 1) s.endMeters else s.startMeters + length * (i + 1) / n
            val kmh = limitFor(shape, from, to, hints)
            val piece = if (kmh == null) s.copy(startMeters = from, endMeters = to) else s.copy(startMeters = from, endMeters = to, limitKmh = kmh, inferred = true)
            val last = out.lastOrNull()
            if (last != null && last.limitKmh == piece.limitKmh && last.inferred == piece.inferred) out[out.size - 1] = last.copy(endMeters = to)
            else out += piece
        }
        return out
    }

    /** [segments] with the hint limits laid into the gaps (piece by piece, see [pieces]). */
    suspend fun fill(segments: List<SpeedLimitSegment>, route: Route, source: SpeedHintSource): List<SpeedLimitSegment> {
        if (segments.none { isGap(it) }) return segments
        val shape = RouteProgressShape(route.shape)
        val out = ArrayList<SpeedLimitSegment>()
        for (s in segments) {
            if (!isGap(s)) {
                out += s
                continue
            }
            val pts = shape.between(s.startMeters, s.endMeters)
            if (pts.isEmpty()) {
                out += s
                continue
            }
            val margin = 0.0002
            val hints = source.near(
                pts.minOf { it.lat } - margin, pts.minOf { it.lon } - margin,
                pts.maxOf { it.lat } + margin, pts.maxOf { it.lon } + margin,
            )
            out += pieces(shape, s, hints)
        }
        return out
    }
}

/** Reads speed_hints from every places database; a missing table or a broken file gives no hints from that file. */
class SqliteSpeedHints(private val dirProvider: () -> File) : SpeedHintSource {
    constructor(context: android.content.Context) : this({ PlacesStore.placesDir(context) })

    override suspend fun near(minLat: Double, minLon: Double, maxLat: Double, maxLon: Double): List<SpeedHint> =
        withContext(Dispatchers.IO) {
            PlacesStore.files(dirProvider()).flatMap { f ->
                try {
                    SQLiteDatabase.openDatabase(f.absolutePath, null, SQLiteDatabase.OPEN_READONLY).use { db ->
                        db.rawQuery(
                            "SELECT h.kmh, h.pts FROM speed_hints_idx i JOIN speed_hints h ON h.id = i.id " +
                                "WHERE i.max_lat >= ? AND i.min_lat <= ? AND i.max_lon >= ? AND i.min_lon <= ?",
                            arrayOf(minLat.toString(), maxLat.toString(), minLon.toString(), maxLon.toString()),
                        ).use { c ->
                            val out = ArrayList<SpeedHint>()
                            while (c.moveToNext()) out += SpeedHint(c.getInt(0), decode(c.getBlob(1)))
                            out
                        }
                    }
                } catch (e: Exception) {
                    emptyList()
                }
            }
        }

    companion object {
        /** Points as little-endian int32 pairs lat, lon in 1e-6 degrees. */
        fun decode(b: ByteArray): List<RoutePoint> {
            val bb = ByteBuffer.wrap(b).order(ByteOrder.LITTLE_ENDIAN)
            val out = ArrayList<RoutePoint>(b.size / 8)
            while (bb.remaining() >= 8) out += RoutePoint(bb.int / 1e6, bb.int / 1e6)
            return out
        }
    }
}

/** The routing engine's limits with the bundled hints laid into the gaps. A failing hint lookup never loses the base limits. */
class HintedSpeedLimits(private val base: SpeedLimitProvider, private val hints: SpeedHintSource) : SpeedLimitProvider {
    override suspend fun speedLimits(route: Route): List<SpeedLimitSegment> {
        val limits = base.speedLimits(route)
        if (limits.isEmpty()) return limits
        return try {
            SpeedHints.fill(limits, route, hints)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            limits
        }
    }
}
