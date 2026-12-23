package com.smsoft.carnavigationhelper.vehicle

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

/** One remembered value: the vehicle clock time it arrived at and the physical value. */
data class HistoryPoint(val tMs: Long, val value: Double)

/** Exact running aggregate of everything recorded since the process started ("session"). */
data class SessionAggregate(val count: Long, val min: Double, val max: Double, val sum: Double, val firstMs: Long) {
    val avg: Double get() = if (count == 0L) 0.0 else sum / count
}

/**
 * Bounded memory of the vehicle signal values for the stats sheet of the tiles: per signal a ring of at most [capacity] points, thinned to
 * one point per [minSpacingMs] (1000 points at 5 s = 83 minutes, the 1 h window is always covered), plus an exact running aggregate for the
 * session. Mock, invalid and lost-link values are never recorded. Thread-safe. Times are the vehicle (monotonic) clock.
 */
class SignalHistory(
    private val capacity: Int = DEFAULT_CAPACITY,
    private val minSpacingMs: Long = MIN_SPACING_MS,
) {
    private class Ring(capacity: Int) {
        val t = LongArray(capacity)
        val v = DoubleArray(capacity)
        var start = 0
        var size = 0
        var lastT = Long.MIN_VALUE
        var agg: SessionAggregate? = null
    }

    private val rings = HashMap<Int, Ring>()
    private val lastReceived = HashMap<Int, Long>()

    /** Records a value if it is at least [minSpacingMs] after the previous point of this signal. Returns true when it was kept. */
    @Synchronized
    fun record(id: Int, tMs: Long, value: Double): Boolean {
        if (value.isNaN() || value.isInfinite()) return false
        val r = rings.getOrPut(id) { Ring(capacity) }
        if (r.lastT != Long.MIN_VALUE && tMs - r.lastT < minSpacingMs) return false
        r.lastT = tMs
        val idx = (r.start + r.size) % capacity
        if (r.size == capacity) {
            r.start = (r.start + 1) % capacity
        } else {
            r.size++
        }
        r.t[idx] = tMs
        r.v[idx] = value
        val a = r.agg
        r.agg = if (a == null) SessionAggregate(1, value, value, value, tMs)
        else SessionAggregate(a.count + 1, minOf(a.min, value), maxOf(a.max, value), a.sum + value, a.firstMs)
        return true
    }

    /** Takes the signals of the link: every record that arrived since the last call is recorded (valid, not mock, link not lost). */
    @Synchronized
    fun onSignals(signals: Map<Int, SignalState>) {
        for ((id, s) in signals) {
            if (lastReceived[id] == s.receivedAtMs) continue
            lastReceived[id] = s.receivedAtMs
            if (s.state != QualityState.VALID || s.linkLost || s.isMock) continue
            val def = s.def ?: continue
            if (def.isEnum) continue
            val v = s.physical ?: continue
            record(id, s.receivedAtMs, v)
        }
    }

    /** The points of [id], oldest first (a copy). */
    @Synchronized
    fun points(id: Int): List<HistoryPoint> {
        val r = rings[id] ?: return emptyList()
        return List(r.size) { i -> val k = (r.start + i) % capacity; HistoryPoint(r.t[k], r.v[k]) }
    }

    @Synchronized
    fun session(id: Int): SessionAggregate? = rings[id]?.agg

    /** Number of points held over all signals (memory bound check). */
    @Synchronized
    fun totalPoints(): Int = rings.values.sumOf { it.size }

    @Synchronized
    fun clear() {
        rings.clear()
        lastReceived.clear()
    }

    companion object {
        const val DEFAULT_CAPACITY = 1000
        const val MIN_SPACING_MS = 5_000L
    }
}

/** Keeps a [SignalHistory] fed from the link for the life of the process. */
class SignalHistoryRecorder(
    private val link: VehicleLink,
    private val history: SignalHistory,
    private val scope: CoroutineScope,
) {
    private var started = false

    @Synchronized
    fun start() {
        if (started) return
        started = true
        scope.launch { link.signals.collect { history.onSignals(it) } }
    }
}
