package com.smsoft.carnavigationhelper.nav

/**
 * When a speech engine that did not start is tried again (pure, unit-tested). Right after a cold boot the engine may
 * not be ready yet: one failed start must not silence the prompts until the app is restarted.
 */
class EngineRetry {
    var failures = 0
        private set

    /** How long a start may take before it counts as failed. Longer after each failure: a slow engine gets its time. */
    val initTimeoutMs: Long get() = minOf(INIT_TIMEOUT_MS shl minOf(failures, 8), MAX_INIT_TIMEOUT_MS)

    /** The start failed: the pause before the next one. */
    fun failed(): Long = DELAYS_MS[minOf(failures++, DELAYS_MS.lastIndex)]

    fun reset() {
        failures = 0
    }

    /**
     * A prompt that waited [waitedMs] for the engine is still worth speaking. After a failed start the car has moved on:
     * a late "turn right" would be wrong.
     */
    fun stillUseful(waitedMs: Long): Boolean = failures == 0 || waitedMs <= MAX_PROMPT_WAIT_MS

    companion object {
        val DELAYS_MS = listOf(2_000L, 5_000L, 15_000L, 60_000L)
        const val INIT_TIMEOUT_MS = 20_000L
        const val MAX_INIT_TIMEOUT_MS = 60_000L
        const val MAX_PROMPT_WAIT_MS = 3_000L
    }
}
