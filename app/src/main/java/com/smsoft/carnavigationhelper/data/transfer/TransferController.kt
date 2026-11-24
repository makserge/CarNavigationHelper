package com.smsoft.carnavigationhelper.data.transfer

import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow

// The bandwidth controller: decides how many parallel streams (1..kMax) a transfer uses, one decision per window
// (default 3 s). Pure Kotlin, no clock and no Android types: call onWindow with what the last window measured.
//
// Hill climbing: after the start (or a probe) it adds a stream per window while the goodput grows by 5 %, goes back one
// stream and holds for 5 windows when it does not, tries one more stream every 60 s, and tries one fewer when the
// goodput stays below 60 % of the best seen for 3 windows (too many streams can thrash Wi-Fi or the SD card).
// Errors, a 503, a hot device, navigation or driving halve the streams and hold for 2 windows.
class TransferController(
    kMax: Int = 8,
    initialStreams: Int = 1,
    // Climb a stream per window from the start (no probe result known)
    startRamp: Boolean = true,
    private val windowSeconds: Double = 3.0,
) {
    var kMax: Int = kMax.coerceAtLeast(1)
        private set

    var streams: Int = initialStreams.coerceIn(1, this.kMax)
        private set

    // Best window goodput seen (bytes per second), decayed by 2 % a minute so an old good moment does not count for ever
    var best: Double = 0.0
        private set

    // Ceiling measured by the probe (bytes per second); null = not known
    var ceiling: Double? = null

    private enum class Action { NONE, UP, DOWN, HOLD }

    private var last = Action.NONE
    private var gPrev = 0.0
    private var hold = 0
    private var sinceProbe = 0
    private var lowWindows = 0
    private var ramping = startRamp
    private val decayPerWindow = 0.98.pow(windowSeconds / 60.0)

    // The streams the transfer really starts with (a probe or the caller chose them)
    fun startAt(k: Int) {
        streams = k.coerceIn(1, kMax)
    }

    // The server limits the streams (X-Max-Streams)
    fun setKMax(value: Int) {
        kMax = value.coerceAtLeast(1)
        if (streams > kMax) streams = kMax
    }

    // The most streams the signals allow now
    fun cap(signals: TransferSignals): Int = when {
        signals.restricted -> 1
        signals.thermalStatus >= TransferSignals.THERMAL_SEVERE -> 1
        signals.hot -> max(1, kMax / 2)
        else -> kMax
    }

    // goodput: bytes per second handed to the writer in the window; errors: failed requests or connections in it
    fun onWindow(goodput: Double, errors: Int, server503: Boolean, signals: TransferSignals = TransferSignals()): Int {
        best = max(best * decayPerWindow, goodput)
        val cap = cap(signals)
        val bad = errors > 0 || server503 || signals.hot || signals.restricted
        if (bad) {
            streams = min(max(1, streams / 2), cap)
            hold = HOLD_AFTER_BAD
            last = Action.HOLD
            gPrev = goodput
            sinceProbe = 0
            lowWindows = 0
            ramping = false
            return streams
        }
        if (streams > cap) streams = cap
        if (hold > 0) {
            hold--
            gPrev = goodput
            lowWindows = 0
            return streams
        }
        val reached = ceiling?.let { goodput >= 0.95 * it } == true
        when (last) {
            Action.UP -> {
                if (goodput >= gPrev * UP_GAIN) {
                    gPrev = goodput
                    if (streams < cap && !reached) {
                        streams++
                    } else {
                        last = Action.NONE
                        ramping = false
                    }
                } else {
                    streams = max(1, streams - 1)
                    last = Action.HOLD
                    hold = HOLD_AFTER_FAILED_UP
                    gPrev = goodput
                    ramping = false
                    sinceProbe = 0
                }
            }
            Action.DOWN -> {
                if (goodput < gPrev * DOWN_LOSS) {
                    streams = min(cap, streams + 1)
                    last = Action.HOLD
                    hold = HOLD_AFTER_FAILED_UP
                } else {
                    last = Action.NONE
                }
                gPrev = goodput
            }
            else -> {
                sinceProbe++
                if ((ramping || sinceProbe >= REPROBE_WINDOWS) && streams < cap && !reached) {
                    gPrev = goodput
                    streams++
                    last = Action.UP
                    sinceProbe = 0
                } else {
                    if (goodput < LOW_FRACTION * best) lowWindows++ else lowWindows = 0
                    if (lowWindows >= LOW_WINDOWS && streams > 1) {
                        gPrev = goodput
                        streams--
                        last = Action.DOWN
                        lowWindows = 0
                    } else {
                        gPrev = goodput
                        if (ramping && (streams >= cap || reached)) ramping = false
                    }
                }
            }
        }
        return streams
    }

    companion object {
        const val HOLD_AFTER_BAD = 2
        const val HOLD_AFTER_FAILED_UP = 5
        const val REPROBE_WINDOWS = 20
        const val LOW_WINDOWS = 3
        const val UP_GAIN = 1.05
        const val DOWN_LOSS = 0.97
        const val LOW_FRACTION = 0.6
    }
}
