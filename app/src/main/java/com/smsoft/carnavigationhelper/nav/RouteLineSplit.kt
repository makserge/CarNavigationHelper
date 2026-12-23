package com.smsoft.carnavigationhelper.nav

/**
 * The route line on the map in two parts (pure, unit-tested; 17a).
 *
 * The line behind the car is cut away every 2 seconds. With one source that meant the whole rest of the route each time:
 * the text of a long motorway route (some ten thousand points, half a megabyte) was built on the main thread, and the map
 * parsed and tiled it again, every 2 seconds for the whole trip, on the same worker threads that make the map tiles.
 *
 * Now the "near" part (from the car to at most [chunkMeters] ahead, a few hundred points) is the one that is set every
 * 2 seconds; the "far" part (from there to the destination) only when the car comes within [minAheadMeters] of its start,
 * every few kilometers. The near part is extended FIRST and the far part is cut one update later, so the two always
 * overlap and no gap can show whatever order the map finishes them in.
 */
class RouteLineSplit(
    private val chunkMeters: Double = CHUNK_M,
    private val minAheadMeters: Double = MIN_AHEAD_M,
) {
    /** What to set now, in meters along the route: the near part always, the far part ([farFrom] to the end) only when not null. */
    data class Update(val nearFrom: Double, val nearTo: Double, val farFrom: Double?)

    /** Start of the far part as it was last set, NaN when nothing is drawn. */
    var farStart = Double.NaN
        private set

    /** End of the near part as it was last set (without the overlap). */
    var nearEnd = Double.NaN
        private set

    /** No route is drawn. */
    fun clear() {
        farStart = Double.NaN
        nearEnd = Double.NaN
    }

    /** A new route, or both sources are made anew (style load): both parts are set. */
    fun reset(progressMeters: Double, totalMeters: Double): Update {
        val total = totalMeters.coerceAtLeast(0.0)
        val p = progressMeters.takeIf { it.isFinite() }?.coerceIn(0.0, total) ?: 0.0
        farStart = minOf(total, p + chunkMeters)
        nearEnd = farStart
        return Update(p, minOf(total, nearEnd + OVERLAP_M), farStart)
    }

    /** The car is at [progressMeters]: the near part from there, and the far part when it is its turn. */
    fun advance(progressMeters: Double, totalMeters: Double): Update {
        if (farStart.isNaN() || nearEnd.isNaN()) return reset(progressMeters, totalMeters)
        val total = totalMeters.coerceAtLeast(0.0)
        val p = progressMeters.takeIf { it.isFinite() }?.coerceIn(0.0, total) ?: 0.0
        var far: Double? = null
        // The near part of the update before already reaches past the start of the far part: the far part follows now
        if (nearEnd > farStart) {
            farStart = nearEnd
            far = farStart
        }
        // The car comes close to the far part (or is past its start): the near part is extended, the far part is cut next time
        if (farStart < total && farStart - p < minAheadMeters) nearEnd = minOf(total, p + chunkMeters)
        return Update(p, maxOf(p, minOf(total, nearEnd + OVERLAP_M)), far)
    }

    companion object {
        /** Length of the near part when it was just extended. */
        const val CHUNK_M = 5_000.0

        /** The near part always reaches at least this far ahead of the car before the far part takes over (the motorway zoom shows 1.9 km). */
        const val MIN_AHEAD_M = 2_000.0

        /** The near part reaches this much into the far part: the round ends of the two lines lie on each other. */
        const val OVERLAP_M = 20.0
    }
}
