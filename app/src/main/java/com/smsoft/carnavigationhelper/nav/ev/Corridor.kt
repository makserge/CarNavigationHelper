package com.smsoft.carnavigationhelper.nav.ev

import com.smsoft.carnavigationhelper.nav.RoutePoint
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min

data class Projection(val alongM: Double, val lateralM: Double)

/** Position of a point relative to a route shape: distance along it and sideways distance. Pure geometry. */
class RouteIndex(val shape: List<RoutePoint>) {
    val cumM: DoubleArray = DoubleArray(shape.size).also { a ->
        for (i in 1 until shape.size) a[i] = a[i - 1] + shape[i - 1].distanceTo(shape[i])
    }
    val totalM: Double get() = if (cumM.isEmpty()) 0.0 else cumM.last()

    fun project(p: RoutePoint): Projection {
        if (shape.isEmpty()) return Projection(0.0, Double.POSITIVE_INFINITY)
        if (shape.size == 1) return Projection(0.0, p.distanceTo(shape[0]))
        var bestD = Double.POSITIVE_INFINITY
        var bestAlong = 0.0
        for (i in 0 until shape.size - 1) {
            val a = shape[i]
            val b = shape[i + 1]
            val k = cos(Math.toRadians(a.lat)) * M_PER_DEG
            val bx = (b.lon - a.lon) * k
            val by = (b.lat - a.lat) * M_PER_DEG
            val px = (p.lon - a.lon) * k
            val py = (p.lat - a.lat) * M_PER_DEG
            val len2 = bx * bx + by * by
            val t = if (len2 <= 0.0) 0.0 else ((px * bx + py * by) / len2).coerceIn(0.0, 1.0)
            val d = hypot(px - t * bx, py - t * by)
            if (d < bestD) {
                bestD = d
                bestAlong = cumM[i] + t * (cumM[i + 1] - cumM[i])
            }
        }
        return Projection(bestAlong, bestD)
    }

    // Per segment: the cos(lat) factor and the box, for the cheap rejection of [projectWithin]
    private val segK = DoubleArray(maxOf(0, shape.size - 1)) { cos(Math.toRadians(shape[it].lat)) * M_PER_DEG }
    private val segMinLat = DoubleArray(segK.size) { minOf(shape[it].lat, shape[it + 1].lat) }
    private val segMaxLat = DoubleArray(segK.size) { maxOf(shape[it].lat, shape[it + 1].lat) }
    private val segMinLon = DoubleArray(segK.size) { minOf(shape[it].lon, shape[it + 1].lon) }
    private val segMaxLon = DoubleArray(segK.size) { maxOf(shape[it].lon, shape[it + 1].lon) }

    /**
     * [project], or null when the point is farther than [maxLateralM] from the shape. Segments whose box (widened by the limit) does
     * not hold the point are skipped without the trigonometry: thousands of chargers against thousands of shape points.
     */
    fun projectWithin(p: RoutePoint, maxLateralM: Double): Projection? {
        if (shape.size < 2) return project(p).takeIf { it.lateralM <= maxLateralM }
        val dLat = maxLateralM / M_PER_DEG
        var bestD = Double.POSITIVE_INFINITY
        var bestAlong = 0.0
        for (i in 0 until shape.size - 1) {
            if (p.lat < segMinLat[i] - dLat || p.lat > segMaxLat[i] + dLat) continue
            val k = segK[i]
            val dLon = maxLateralM / k
            if (p.lon < segMinLon[i] - dLon || p.lon > segMaxLon[i] + dLon) continue
            val a = shape[i]
            val b = shape[i + 1]
            val bx = (b.lon - a.lon) * k
            val by = (b.lat - a.lat) * M_PER_DEG
            val px = (p.lon - a.lon) * k
            val py = (p.lat - a.lat) * M_PER_DEG
            val len2 = bx * bx + by * by
            val t = if (len2 <= 0.0) 0.0 else ((px * bx + py * by) / len2).coerceIn(0.0, 1.0)
            val d = hypot(px - t * bx, py - t * by)
            if (d < bestD) {
                bestD = d
                bestAlong = cumM[i] + t * (cumM[i + 1] - cumM[i])
            }
        }
        return if (bestD <= maxLateralM) Projection(bestAlong, bestD) else null
    }


    /** Linear interpolation of a per-shape-point value at an along-route position. */
    fun interpolate(alongM: Double, valueAt: (Int) -> Double): Double {
        if (shape.size < 2) return if (shape.isEmpty()) 0.0 else valueAt(0)
        val x = alongM.coerceIn(0.0, totalM)
        var lo = 0
        var hi = shape.size - 1
        while (hi - lo > 1) {
            val mid = (lo + hi) ushr 1
            if (cumM[mid] <= x) lo = mid else hi = mid
        }
        val span = cumM[hi] - cumM[lo]
        val f = if (span <= 0.0) 0.0 else (x - cumM[lo]) / span
        return valueAt(lo) + f * (valueAt(hi) - valueAt(lo))
    }

    /** The point on the shape at an along-route position. */
    fun pointAt(alongM: Double): RoutePoint = RoutePoint(
        interpolate(alongM) { shape[it].lat },
        interpolate(alongM) { shape[it].lon },
    )

    companion object {
        /** Meters per degree of latitude on the sphere used by [RoutePoint.distanceTo]. */
        const val M_PER_DEG = 111_194.9266
    }
}

/** A charger projected onto the route, with the detour needed to reach it. */
data class CorridorCharger(
    val charger: Charger,
    val alongM: Double,
    val lateralM: Double,
    /** Extra distance for the round trip off the route, in meters. */
    val detourDistanceM: Double,
    /** Extra time for the round trip off the route, in seconds. */
    val detourSeconds: Double,
)

/** Extracts chargers near a route (design 5.2 steps 3 to 6). */
class Corridor(private val config: EvConfig = EvConfig()) {

    /**
     * Chargers within [widthKm] of the shape (and [sparseWidthKm] in 50 km bins that have fewer than
     * [EvConfig.sparseMinSitesPer50Km] sites), accepted by [accept], sorted by along-route position.
     */
    fun extract(
        index: RouteIndex,
        source: ChargerSource,
        accept: (Charger) -> Boolean = { true },
        widthKm: Double = config.corridorWidthKm,
        sparseWidthKm: Double = config.sparseWidthKm,
        cancel: () -> Unit = {},
    ): List<CorridorCharger> {
        if (index.shape.size < 2) return emptyList()
        val maxWidthKm = max(widthKm, sparseWidthKm)
        val box = boxAround(index.shape, maxWidthKm)
        val seen = HashSet<String>()
        val projected = ArrayList<CorridorCharger>()
        for ((n, c) in source.chargersIn(box).withIndex()) {
            if (n and 255 == 0) cancel()
            if (!seen.add(c.id) || !accept(c)) continue
            val pr = index.projectWithin(c.location, maxWidthKm * 1000.0) ?: continue
            val (dist, secs) = detour(c, pr.lateralM)
            projected.add(CorridorCharger(c, pr.alongM, pr.lateralM, dist, secs))
        }
        val binM = 50_000.0
        val core = HashMap<Int, Int>()
        for (p in projected) if (p.lateralM <= widthKm * 1000.0) core.merge(floor(p.alongM / binM).toInt(), 1, Int::plus)
        return projected
            .filter { p ->
                val bin = floor(p.alongM / binM).toInt()
                val limit = if ((core[bin] ?: 0) < config.sparseMinSitesPer50Km) maxWidthKm else widthKm
                p.lateralM <= limit * 1000.0
            }
            .sortedWith(compareBy({ it.alongM }, { it.charger.id }))
    }

    /** Detour model: on-motorway sites cost a fixed amount each way; others 2 x 1.4 x lateral distance at 50 km/h. */
    fun detour(c: Charger, lateralM: Double): Pair<Double, Double> {
        if (c.onMotorway) {
            return 2.0 * config.motorwayDetourKmOneWay * 1000.0 to 2.0 * config.motorwayDetourMinOneWay * 60.0
        }
        val dist = 2.0 * config.offRouteDetourFactor * lateralM
        return dist to dist / (config.detourSpeedKmh / 3.6)
    }

    /**
     * Merges sites closer than [EvConfig.mergeDistanceM] (keeps the better one), then keeps the best
     * [EvConfig.keepPerBin] per [EvConfig.binKm] of route. Input must be sorted by along-route position.
     */
    fun thin(list: List<CorridorCharger>, bonus: (Charger) -> Double = { 0.0 }): List<CorridorCharger> {
        val kept = ArrayList<CorridorCharger>()
        for (c in list) {
            var merged = false
            for (k in kept.indices.reversed()) {
                val other = kept[k]
                if (c.alongM - other.alongM > config.mergeDistanceM) break
                // Two operators on one site are two choices (the user may prefer one): only the same operator is merged
                if (OperatorPreferences.normalize(other.charger.operator.orEmpty()) == OperatorPreferences.normalize(c.charger.operator.orEmpty()) &&
                    other.charger.location.distanceTo(c.charger.location) < config.mergeDistanceM
                ) {
                    if (score(c, bonus) > score(other, bonus)) kept[k] = c
                    merged = true
                    break
                }
            }
            if (!merged) kept.add(c)
        }
        val binM = config.binKm * 1000.0
        return kept.groupBy { floor(it.alongM / binM).toInt() }
            .toSortedMap()
            .flatMap { (_, group) -> group.sortedByDescending { score(it, bonus) }.take(config.keepPerBin) }
            .sortedWith(compareBy({ it.alongM }, { it.charger.id }))
    }

    private fun score(c: CorridorCharger, bonus: (Charger) -> Double = { 0.0 }): Double {
        val ch = c.charger
        return bonus(ch) + min(1000.0, max(ch.maxDcKw, ch.maxAcKw)) * 1000.0 +
            min(50, ch.pointCount) * 10.0 +
            (if (ch.onMotorway) 5.0 else 0.0) +
            (if (ch.price != null) 1.0 else 0.0)
    }

    private fun boxAround(shape: List<RoutePoint>, km: Double): BoundingBox {
        val minLat = shape.minOf { it.lat }
        val maxLat = shape.maxOf { it.lat }
        val minLon = shape.minOf { it.lon }
        val maxLon = shape.maxOf { it.lon }
        val dLat = km * 1000.0 / RouteIndex.M_PER_DEG
        val worstLat = max(abs(minLat), abs(maxLat)).coerceAtMost(85.0)
        val dLon = dLat / cos(Math.toRadians(worstLat))
        return BoundingBox(minLat - dLat, minLon - dLon, maxLat + dLat, maxLon + dLon)
    }
}
