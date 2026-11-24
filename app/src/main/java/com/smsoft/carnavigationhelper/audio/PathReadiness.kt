package com.smsoft.carnavigationhelper.audio

/**
 * Tells from a stream's play position whether the output really runs (pure, unit-tested). Feed
 * `(timeMs, positionBytes)` samples (positions of a playing BASS stream, polled every few ms); [isRunning] is true when
 * the position has advanced at about real-time speed for at least a given time. A stall longer than [stallMs], a step
 * back (restart) or a jump much faster than real time (the position catching up after a stop) starts the count again.
 * This only proves the Android side; whatever sits behind it (adapter, head unit) cannot be observed.
 */
class PathReadiness(
    /** Bytes of the stream per ms (rate * channels * bytes per sample / 1000), to tell a jump from real-time progress. */
    private val bytesPerMs: Double,
    private val stallMs: Long = DEFAULT_STALL_MS,
) {
    private var firstTimeMs = -1L
    private var firstPos = -1L
    private var anchorTimeMs = -1L
    private var anchorPos = -1L
    private var runStartMs = -1L
    private var lastAdvanceMs = -1L
    private var latestMs = -1L
    private var firstAdvanceAtMs = -1L

    // All samples (a few hundred at most), to tell when a position was first reached (diagnostics)
    private val samples = ArrayList<LongArray>()

    fun reset() {
        firstTimeMs = -1L; firstPos = -1L; anchorTimeMs = -1L; anchorPos = -1L
        runStartMs = -1L; lastAdvanceMs = -1L; latestMs = -1L; firstAdvanceAtMs = -1L
        samples.clear()
    }

    fun add(timeMs: Long, positionBytes: Long) {
        if (positionBytes < 0) return
        val prev = latestMs
        latestMs = timeMs
        samples.add(longArrayOf(timeMs, positionBytes))
        if (firstTimeMs < 0) {
            firstTimeMs = timeMs; firstPos = positionBytes
            anchorTimeMs = timeMs; anchorPos = positionBytes
            return
        }
        if (positionBytes < anchorPos) {
            // Back: the stream restarted
            anchorTimeMs = timeMs; anchorPos = positionBytes
            runStartMs = -1L; lastAdvanceMs = -1L
            return
        }
        if (positionBytes > anchorPos) {
            if (firstAdvanceAtMs < 0 && positionBytes > firstPos) firstAdvanceAtMs = timeMs
            val dt = (timeMs - anchorTimeMs).coerceAtLeast(1L)
            val delta = positionBytes - anchorPos
            val plausible = delta <= bytesPerMs * dt * JUMP_FACTOR + bytesPerMs * JUMP_SLACK_MS
            if (!plausible) {
                // A jump: this is no proof of running; the count starts from here
                runStartMs = timeMs
                lastAdvanceMs = timeMs
            } else {
                if (runStartMs < 0) runStartMs = if (prev >= 0) prev else anchorTimeMs
                lastAdvanceMs = timeMs
            }
            anchorTimeMs = timeMs; anchorPos = positionBytes
            return
        }
        // Same position: a stall once it lasts longer than allowed
        if (lastAdvanceMs >= 0 && timeMs - lastAdvanceMs > stallMs) {
            runStartMs = -1L; lastAdvanceMs = -1L
        }
    }

    /** True when the position advanced steadily for at least [minMs] up to the latest sample. */
    fun isRunning(minMs: Long): Boolean =
        runStartMs >= 0 && lastAdvanceMs >= 0 && latestMs - lastAdvanceMs <= stallMs && lastAdvanceMs - runStartMs >= minMs

    /** Ms from the first sample to the first sample whose position was beyond the first one, null when it never moved. */
    fun firstAdvanceMs(): Long? = if (firstAdvanceAtMs < 0) null else firstAdvanceAtMs - firstTimeMs

    /** Ms from the first sample until the position first reached [bytes], null when not (yet). */
    fun reachedMs(bytes: Long): Long? {
        val hit = samples.firstOrNull { it[1] >= bytes } ?: return null
        return hit[0] - firstTimeMs
    }

    companion object {
        const val DEFAULT_STALL_MS = 150L
        const val JUMP_FACTOR = 3.0
        const val JUMP_SLACK_MS = 20.0
    }
}
