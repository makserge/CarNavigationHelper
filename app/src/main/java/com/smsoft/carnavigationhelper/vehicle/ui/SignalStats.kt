package com.smsoft.carnavigationhelper.vehicle.ui

import com.smsoft.carnavigationhelper.vehicle.HistoryPoint
import com.smsoft.carnavigationhelper.vehicle.SessionAggregate
import com.smsoft.carnavigationhelper.vehicle.SignalCatalogue
import com.smsoft.carnavigationhelper.vehicle.SignalDef
import com.smsoft.carnavigationhelper.vehicle.SignalHistory
import com.smsoft.carnavigationhelper.vehicle.SignalState
import com.smsoft.carnavigationhelper.vehicle.QualityState

/** Min / max / mean and number of samples of one window. */
data class WindowStats(val count: Int, val min: Double, val max: Double, val avg: Double)

/** Everything the stats sheet of one value shows. Times are ages in ms; null = unknown. */
data class SignalStatsUi(
    val id: Int,
    val unit: String,
    val decimals: Int,
    val current: Double?,
    val last10Min: WindowStats?,
    val last1h: WindowStats?,
    val session: WindowStats?,
    val count: Long,
    val lastUpdateAgeMs: Long?,
    /** The plot: the last hour (or what exists), time as "ms before now" and the value, oldest first. */
    val plot: List<HistoryPoint>,
    val plotSpanMs: Long,
)

/** Pure math of the stats sheet (unit-tested). */
object SignalStatsMath {
    const val WINDOW_SHORT_MS = 10 * 60_000L
    const val WINDOW_LONG_MS = 60 * 60_000L
    const val PLOT_MAX_POINTS = 120

    /** Stats of the points of the last [windowMs] up to [nowMs] (a point exactly at the edge counts); null when there is none. */
    fun window(points: List<HistoryPoint>, nowMs: Long, windowMs: Long): WindowStats? {
        var n = 0
        var min = Double.POSITIVE_INFINITY
        var max = Double.NEGATIVE_INFINITY
        var sum = 0.0
        for (p in points) {
            if (p.tMs > nowMs || nowMs - p.tMs > windowMs) continue
            n++
            if (p.value < min) min = p.value
            if (p.value > max) max = p.value
            sum += p.value
        }
        return if (n == 0) null else WindowStats(n, min, max, sum / n)
    }

    fun session(a: SessionAggregate?): WindowStats? = a?.takeIf { it.count > 0 }?.let { WindowStats(it.count.coerceAtMost(Int.MAX_VALUE.toLong()).toInt(), it.min, it.max, it.avg) }

    /** At most [maxPoints] points of the window, evenly picked (first and last kept), with the time turned into "ms before now". */
    fun plot(points: List<HistoryPoint>, nowMs: Long, windowMs: Long, maxPoints: Int = PLOT_MAX_POINTS): List<HistoryPoint> {
        val inWindow = points.filter { it.tMs <= nowMs && nowMs - it.tMs <= windowMs }
        val picked = if (inWindow.size <= maxPoints || maxPoints < 2) inWindow else List(maxPoints) { i ->
            inWindow[(i.toLong() * (inWindow.size - 1) / (maxPoints - 1)).toInt()]
        }
        return picked.map { HistoryPoint(nowMs - it.tMs, it.value) }
    }

    /** Decimals of the stats numbers: what the catalogue scale carries, but at most 2 (and 1 for a 0.01 scale, like the tiles). */
    fun decimals(def: SignalDef): Int = minOf(def.decimals, if (def.divisor >= 1000) 2 else 1)

    fun build(id: Int, state: SignalState?, history: SignalHistory, nowMs: Long): SignalStatsUi {
        val def = SignalCatalogue.byId(id)
        val points = history.points(id)
        val last = points.lastOrNull()
        val current = state?.takeIf { it.state == QualityState.VALID }?.physical ?: last?.value
        val age = state?.ageMs(nowMs) ?: last?.let { maxOf(0L, nowMs - it.tMs) }
        val sess = history.session(id)
        return SignalStatsUi(
            id = id,
            unit = def?.unit ?: "",
            decimals = def?.let { decimals(it) } ?: 1,
            current = current,
            last10Min = window(points, nowMs, WINDOW_SHORT_MS),
            last1h = window(points, nowMs, WINDOW_LONG_MS),
            session = session(sess),
            count = sess?.count ?: 0L,
            lastUpdateAgeMs = age,
            plot = plot(points, nowMs, WINDOW_LONG_MS),
            plotSpanMs = WINDOW_LONG_MS,
        )
    }

    /** "12 s", "4 min", "2 h": the age as the sheet shows it (units are the app's short ones, see the strings of the tiles). */
    fun ageParts(ageMs: Long): Pair<Long, Char> = when {
        ageMs < 60_000L -> (ageMs / 1000) to 's'
        ageMs < 3_600_000L -> (ageMs / 60_000L) to 'm'
        else -> (ageMs / 3_600_000L) to 'h'
    }
}
