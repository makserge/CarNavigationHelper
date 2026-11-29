package com.smsoft.carnavigationhelper.nav.events

import com.smsoft.carnavigationhelper.nav.RoutePoint
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.hypot

/** Places events on the route line and keeps those near it and ahead of the car. Pure logic, no Android. */
object EventFilter {
    /** A point event (no geometry) must lie this close to the line. */
    const val MAX_OFFSET_METERS = 40.0

    /** Events with a geometry are matched along it, so they must lie much closer to the line (the carriageways are 20 to 40 m apart). */
    const val GEOMETRY_OFFSET_METERS = 20.0

    /** An event whose carriageway runs more than this against the route direction is ignored. */
    const val MAX_BEARING_DIFF_DEGREES = 45.0

    /** At least this many samples must hit, over a length of at least min([MIN_MATCH_METERS], half the event). */
    const val MIN_HITS = 2
    const val MIN_MATCH_METERS = 100.0

    /** A ramp event counts only when the route really drives the ramp: this share of its samples hits. */
    const val RAMP_COVERAGE = 0.7

    /** Hit samples with fewer than this many misses between them belong to one run. */
    const val MAX_GAP_SAMPLES = 3

    /** Spacing of the points taken along an event stretch, so that a long roadwork is matched along its whole length. */
    const val SAMPLE_METERS = 225.0
    const val MAX_SAMPLES = 150

    private const val METERS_PER_DEGREE = 6_371_000.0 * Math.PI / 180.0
    private const val CELL_DEGREES = 0.008

    /**
     * Events within [maxOffsetMeters] of the [shape], each with its distance along the route, sorted by that distance.
     * Duplicates (same identifier) are collapsed, the first one wins. Future events are left out unless [includeFuture].
     * Events whose bounding box is far from the route are skipped at once, the others are matched with a grid index of
     * the route segments. This is CPU work: call it off the main thread for long routes.
     */
    fun project(
        events: List<RoadEvent>,
        shape: List<RoutePoint>,
        maxOffsetMeters: Double = MAX_OFFSET_METERS,
        includeFuture: Boolean = false,
        nowMs: Long? = null,
    ): List<RouteEvent> {
        if (shape.size < 2 || events.isEmpty()) return emptyList()
        val index = RouteIndex(shape)
        val result = ArrayList<RouteEvent>()
        for (e in events.distinctBy { it.identifier }) {
            if (e.future && !includeFuture) continue
            if (nowMs != null && !e.future && !EventSchedule.activeAt(e, nowMs)) continue
            if (nowMs != null && EventSchedule.isStale(e, nowMs)) continue
            if (!index.mayReach(e, maxOffsetMeters)) continue
            projectOne(e, index, maxOffsetMeters)?.let { result += it }
        }
        return result.sortedBy { it.distanceAlongMeters }
    }

    /** The events that are not behind [progressMeters] (a stretch the car is inside still counts), keeps the order. */
    fun ahead(events: List<RouteEvent>, progressMeters: Double): List<RouteEvent> =
        events.filter { it.endAlongMeters >= progressMeters }

    /**
     * The event the driver is told about next (the notice pill): the one whose next point of interest is nearest, which
     * is its BEGINNING while that lies ahead and its end only once the car is inside the stretch. So inside a stretch
     * of many kilometres (short-term works are published for 25 km at a time) the roadworks that begin in 3 km are
     * shown as "in 3 km" instead of staying hidden behind "22 km left" until the long stretch is over. Events behind
     * the car are skipped; of two equally near ones a beginning wins.
     */
    fun next(events: List<RouteEvent>, progressMeters: Double): RouteEvent? {
        var best: RouteEvent? = null
        var bestMeters = Double.MAX_VALUE
        var bestInside = false
        for (e in events) {
            if (e.endAlongMeters < progressMeters) continue
            val inside = e.distanceAlongMeters < progressMeters
            val meters = if (inside) e.endAlongMeters - progressMeters else e.distanceAlongMeters - progressMeters
            if (meters < bestMeters || (meters == bestMeters && bestInside && !inside)) {
                best = e
                bestMeters = meters
                bestInside = inside
            }
        }
        return best
    }

    /**
     * The distance that ranks the road event notice against the other notices (the next charging stop, a replan): 0
     * while the car is inside any stretch, whichever event [next] shows (the works are here, as before [next] existed),
     * else the distance to the beginning of [next]. Null without an event that is not behind the car.
     */
    fun noticeMeters(events: List<RouteEvent>, progressMeters: Double): Double? {
        val next = next(events, progressMeters) ?: return null
        val inside = events.any {
            it.endAlongMeters > it.distanceAlongMeters && progressMeters >= it.distanceAlongMeters && progressMeters <= it.endAlongMeters
        }
        return if (inside) 0.0 else (next.distanceAlongMeters - progressMeters).coerceAtLeast(0.0)
    }

    fun filter(
        events: List<RoadEvent>,
        shape: List<RoutePoint>,
        progressMeters: Double,
        maxOffsetMeters: Double = MAX_OFFSET_METERS,
    ): List<RouteEvent> = ahead(project(events, shape, maxOffsetMeters), progressMeters)

    /** A point of an event stretch; [bearing] is the driving direction of the geometry there (degrees), NaN when unknown. */
    private class Sample(val lat: Double, val lon: Double, val bearing: Double)

    private fun projectOne(e: RoadEvent, index: RouteIndex, maxOffset: Double): RouteEvent? {
        val samples = samples(e)
        val isPoint = samples.size == 1
        val offsetLimit = if (isPoint) maxOffset else minOf(maxOffset, GEOMETRY_OFFSET_METERS)
        val hits = arrayOfNulls<Hit>(samples.size)
        for ((i, p) in samples.withIndex()) {
            val hit = index.project(p.lat, p.lon, offsetLimit) ?: continue
            // The other carriageway: the event runs against the direction of the route here
            if (!p.bearing.isNaN() && !hit.bearing.isNaN() && angleDiff(p.bearing, hit.bearing) > MAX_BEARING_DIFF_DEGREES) continue
            hits[i] = hit
        }
        if (isPoint) {
            val h = hits[0] ?: return null
            return RouteEvent(e, h.along, h.dist, h.along)
        }
        // The longest run of hit samples, misses between them (up to MAX_GAP_SAMPLES - 1) do not break it
        var bestFrom = -1
        var bestTo = -1
        var bestSpan = -1.0
        var from = -1
        var last = -1
        fun close() {
            if (from < 0) return
            val span = abs(hits[last]!!.along - hits[from]!!.along)
            if (span > bestSpan) {
                bestSpan = span
                bestFrom = from
                bestTo = last
            }
        }
        for (i in samples.indices) {
            if (hits[i] == null) continue
            if (from >= 0 && i - last >= MAX_GAP_SAMPLES) {
                close()
                from = -1
            }
            if (from < 0) from = i
            last = i
        }
        close()
        if (bestFrom < 0) return null
        var count = 0
        var minAlong = Double.MAX_VALUE
        var maxAlong = -1.0
        var bestDist = Double.MAX_VALUE
        for (i in bestFrom..bestTo) {
            val h = hits[i] ?: continue
            count++
            minAlong = minOf(minAlong, h.along)
            maxAlong = maxOf(maxAlong, h.along)
            if (h.dist < bestDist) bestDist = h.dist
        }
        if (count < MIN_HITS) return null
        val eventLength = e.geometry.zipWithNext { a, b -> a.distanceTo(b) }.sum()
        if (maxAlong - minAlong < minOf(MIN_MATCH_METERS, 0.5 * eventLength)) return null
        if (e.kind == EventKind.RAMP && count.toDouble() / samples.size < RAMP_COVERAGE) return null
        return RouteEvent(e, minAlong, bestDist, maxAlong)
    }

    /**
     * The start point for an event without a usable geometry; otherwise points every [SAMPLE_METERS] along the geometry
     * (at most [MAX_SAMPLES], first and last included), each with the local direction.
     */
    private fun samples(e: RoadEvent): List<Sample> {
        val g = e.geometry
        if (g.size < 2) return listOf(Sample(e.lat, e.lon, Double.NaN))
        val seg = DoubleArray(g.size - 1) { g[it].distanceTo(g[it + 1]) }
        val total = seg.sum()
        if (total < 1.0) return listOf(Sample(g[0].lat, g[0].lon, Double.NaN))
        val bearings = DoubleArray(g.size - 1) { bearing(g[it], g[it + 1]) }
        val step = maxOf(minOf(SAMPLE_METERS, total / 2), total / (MAX_SAMPLES - 1))
        val result = ArrayList<Sample>()
        var i = 0
        var segStart = 0.0
        var d = 0.0
        while (d < total && result.size < MAX_SAMPLES - 1) {
            while (i < seg.size - 1 && segStart + seg[i] < d) {
                segStart += seg[i]
                i++
            }
            val t = if (seg[i] > 0.0) ((d - segStart) / seg[i]).coerceIn(0.0, 1.0) else 0.0
            val a = g[i]
            val b = g[i + 1]
            result += Sample(a.lat + (b.lat - a.lat) * t, a.lon + (b.lon - a.lon) * t, bearings[i])
            d += step
        }
        val last = g.last()
        result += Sample(last.lat, last.lon, bearings.last())
        return result
    }

    /** Compass bearing from [a] to [b] in degrees (0..360), NaN when the points are under 1 m apart. */
    private fun bearing(a: RoutePoint, b: RoutePoint): Double {
        val dy = (b.lat - a.lat) * METERS_PER_DEGREE
        val dx = (b.lon - a.lon) * METERS_PER_DEGREE * cos(Math.toRadians(a.lat))
        if (hypot(dx, dy) < 1.0) return Double.NaN
        return (Math.toDegrees(atan2(dx, dy)) + 360.0) % 360.0
    }

    private fun angleDiff(a: Double, b: Double): Double {
        val d = abs(a - b) % 360.0
        return if (d > 180.0) 360.0 - d else d
    }

    private class Hit(val dist: Double, val along: Double, val bearing: Double)

    /** The route line with its bounding box and a grid of segment indices, so a point only looks at nearby segments. */
    private class RouteIndex(val shape: List<RoutePoint>) {
        val cum = DoubleArray(shape.size)
        private val minLat: Double
        private val maxLat: Double
        private val minLon: Double
        private val maxLon: Double
        private val cells = HashMap<Long, IntList>()

        init {
            for (i in 1 until shape.size) cum[i] = cum[i - 1] + shape[i - 1].distanceTo(shape[i])
            var a = Double.MAX_VALUE
            var b = -Double.MAX_VALUE
            var c = Double.MAX_VALUE
            var d = -Double.MAX_VALUE
            for (p in shape) {
                a = minOf(a, p.lat); b = maxOf(b, p.lat); c = minOf(c, p.lon); d = maxOf(d, p.lon)
            }
            minLat = a; maxLat = b; minLon = c; maxLon = d
            for (i in 0 until shape.size - 1) {
                val p = shape[i]
                val q = shape[i + 1]
                val r0 = cell(minOf(p.lat, q.lat))
                val r1 = cell(maxOf(p.lat, q.lat))
                val c0 = cell(minOf(p.lon, q.lon))
                val c1 = cell(maxOf(p.lon, q.lon))
                // A bad, very long segment must not fill millions of cells
                if ((r1 - r0 + 1) * (c1 - c0 + 1) > 10_000L) continue
                for (r in r0..r1) for (cc in c0..c1) cells.getOrPut(key(r, cc)) { IntList() }.add(i)
            }
        }

        private fun cell(v: Double): Long = floor(v / CELL_DEGREES).toLong()
        private fun key(r: Long, c: Long): Long = r * 1_000_003L + c

        /** False when the bounding box of the event cannot come within [maxOffset] of the bounding box of the route. */
        fun mayReach(e: RoadEvent, maxOffset: Double): Boolean {
            var a = e.lat
            var b = e.lat
            var c = e.lon
            var d = e.lon
            for (p in e.geometry) {
                a = minOf(a, p.lat); b = maxOf(b, p.lat); c = minOf(c, p.lon); d = maxOf(d, p.lon)
            }
            val latMargin = maxOffset / METERS_PER_DEGREE
            val worstLat = maxOf(abs(minLat), abs(maxLat))
            val lonMargin = maxOffset / (METERS_PER_DEGREE * cos(Math.toRadians(worstLat)).coerceAtLeast(0.01))
            return b >= minLat - latMargin && a <= maxLat + latMargin && d >= minLon - lonMargin && c <= maxLon + lonMargin
        }

        /** Nearest route point within [maxOffset] of the point, or null. */
        fun project(lat: Double, lon: Double, maxOffset: Double): Hit? {
            val mLat = METERS_PER_DEGREE
            val mLon = METERS_PER_DEGREE * cos(Math.toRadians(lat))
            val latMargin = maxOffset / mLat
            val lonMargin = maxOffset / mLon.coerceAtLeast(1.0)
            var bestDist = Double.MAX_VALUE
            var bestAlong = 0.0
            var bestSeg = -1
            val r0 = cell(lat - latMargin)
            val r1 = cell(lat + latMargin)
            val c0 = cell(lon - lonMargin)
            val c1 = cell(lon + lonMargin)
            if ((r1 - r0 + 1) * (c1 - c0 + 1) > 100L) return null
            for (r in r0..r1) for (cc in c0..c1) {
                val list = cells[key(r, cc)] ?: continue
                for (n in 0 until list.size) {
                    val i = list[n]
                    val a = shape[i]
                    val b = shape[i + 1]
                    val ax = (a.lon - lon) * mLon
                    val ay = (a.lat - lat) * mLat
                    val dx = (b.lon - lon) * mLon - ax
                    val dy = (b.lat - lat) * mLat - ay
                    val len2 = dx * dx + dy * dy
                    val t = if (len2 > 0.0) (-(ax * dx + ay * dy) / len2).coerceIn(0.0, 1.0) else 0.0
                    val dist = hypot(ax + t * dx, ay + t * dy)
                    if (dist < bestDist) {
                        bestDist = dist
                        bestAlong = cum[i] + t * (cum[i + 1] - cum[i])
                        bestSeg = i
                    }
                }
            }
            if (bestSeg < 0 || bestDist > maxOffset) return null
            return Hit(bestDist, bestAlong, bearing(shape[bestSeg], shape[bestSeg + 1]))
        }
    }

    private class IntList {
        var data = IntArray(4)
        var size = 0

        fun add(v: Int) {
            if (size == data.size) data = data.copyOf(size * 2)
            data[size++] = v
        }

        operator fun get(i: Int) = data[i]
    }
}
