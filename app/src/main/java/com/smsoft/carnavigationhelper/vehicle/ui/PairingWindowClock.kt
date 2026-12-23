package com.smsoft.carnavigationhelper.vehicle.ui

import com.smsoft.carnavigationhelper.vehicle.ble.AdvCompat
import com.smsoft.carnavigationhelper.vehicle.ble.ScannedDevice

enum class WindowMode {
    /** Nothing known: no number. */
    NONE,

    /** The app saw the window open: [WindowView.secondsLeft] of [WindowView.total] are left. */
    TIME,

    /** Open, but the app cannot say for how long: full ring, no number. */
    OPEN,
}

data class WindowView(val mode: WindowMode, val secondsLeft: Int = 0, val total: Int = 0, val lowBelowS: Int = 60) {
    /** Under one minute left (confirm countdown: under 10 s): the ring turns to the warning colour. */
    val low: Boolean get() = mode == WindowMode.TIME && secondsLeft < lowBelowS
}

// The confirm countdown: Android abandons a pairing nobody confirmed after 30 s, counted from the bonding request
object PairingCountdown {
    const val TOTAL_S = 30

    /** Whole seconds left (rounded up, 30 .. 0); without a start time the full time. */
    fun secondsLeft(startedAtMs: Long?, nowMs: Long): Int {
        if (startedAtMs == null) return TOTAL_S
        val leftMs = TOTAL_S * 1000L - (nowMs - startedAtMs)
        return ((leftMs + 999) / 1000).toInt().coerceIn(0, TOTAL_S)
    }

    fun window(startedAtMs: Long?, nowMs: Long) = WindowView(WindowMode.TIME, secondsLeft(startedAtMs, nowMs), TOTAL_S, lowBelowS = 10)
}

// The advertisement carries flags and a generation, no remaining time. The ring therefore counts only what the app has seen
// itself: an adapter that appears or switches to "open" while the screen is open starts a countdown from the shortest
// window that flag allows (no bond: 10 min, replace: 3 min); one that was open when the screen opened shows a full ring
// without a number. A number is never wrong (it may be too small, never too large).
class PairingWindowClock(startMs: Long = 0L, private val graceMs: Long = GRACE_MS) {
    private enum class Kind { CLOSED, COUNTING, UNNUMBERED }

    private class Entry(var kind: Kind, var since: Long = 0L, var total: Int = 0)

    private var startedAt = startMs
    private val entries = HashMap<String, Entry>()

    /** A new session (screen opened, search started again): everything seen so far is forgotten. */
    fun reset(nowMs: Long) {
        startedAt = nowMs
        entries.clear()
    }

    fun observe(nowMs: Long, devices: List<ScannedDevice>) {
        for (d in devices) {
            val adv = d.adv?.takeIf { it.compat == AdvCompat.OK } ?: continue
            val open = adv.windowOpen || adv.replaceOpen
            val total = if (adv.bonded && adv.replaceOpen) REPLACE_S else WINDOW_S
            val e = entries[d.address]
            when {
                e == null -> entries[d.address] = when {
                    !open -> Entry(Kind.CLOSED)
                    // Open from the first scan results on: it was open before the screen was, nothing says for how long
                    nowMs - startedAt <= graceMs -> Entry(Kind.UNNUMBERED)
                    else -> Entry(Kind.COUNTING, nowMs, total)
                }
                !open -> { e.kind = Kind.CLOSED }
                e.kind == Kind.CLOSED -> { e.kind = Kind.COUNTING; e.since = nowMs; e.total = total }
            }
        }
    }

    fun view(nowMs: Long, address: String?): WindowView {
        val e = address?.let { entries[it] } ?: return WindowView(WindowMode.NONE)
        return when (e.kind) {
            Kind.CLOSED -> WindowView(WindowMode.NONE)
            Kind.UNNUMBERED -> WindowView(WindowMode.OPEN)
            Kind.COUNTING -> {
                val left = e.total - ((nowMs - e.since) / 1000).toInt()
                if (left > 0) WindowView(WindowMode.TIME, left, e.total) else WindowView(WindowMode.OPEN)
            }
        }
    }

    companion object {
        const val WINDOW_S = 600
        const val REPLACE_S = 180
        // The scan reports an adapter that is advertising within a few seconds (a restart of an empty scan comes after 8 s)
        const val GRACE_MS = 12_000L
    }
}
