package com.smsoft.carnavigationhelper.ui.viz

/**
 * Picks the vsyncs to draw so that the average rate is one frame per [intervalNanos], also when the interval is
 * not a whole number of vsync periods.
 */
internal class FramePacer(private val intervalNanos: Long) {
    private var next = 0L
    private var started = false

    fun reset() {
        started = false
    }

    fun due(nanos: Long): Boolean {
        if (started && nanos < next - SLACK_NANOS) return false
        // After a long gap the schedule starts again, without a burst of frames to catch up
        next = if (started && nanos - next < intervalNanos) next + intervalNanos else nanos + intervalNanos
        started = true
        return true
    }

    private companion object {
        /** Vsync times jitter a little */
        const val SLACK_NANOS = 2_000_000L
    }
}
