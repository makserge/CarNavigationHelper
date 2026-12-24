package com.smsoft.carnavigationhelper.nav

/** Which provider's positions count, and when a silent fused provider is asked again. Times are monotonic. */
class FixArbiter(startMs: Long) {
    private var lastFusedMs = startMs
    private var lastRequestMs = startMs

    fun onFused(nowMs: Long) {
        lastFusedMs = nowMs
    }

    fun onRequested(nowMs: Long) {
        lastRequestMs = nowMs
    }

    /** The plain GPS receiver only fills in while the fused provider is silent. */
    fun useGps(nowMs: Long): Boolean = nowMs - lastFusedMs >= GPS_AFTER_MS

    fun requestAgain(nowMs: Long): Boolean = nowMs - maxOf(lastFusedMs, lastRequestMs) >= REQUEST_AGAIN_MS

    companion object {
        const val GPS_AFTER_MS = 3_000L
        const val REQUEST_AGAIN_MS = 20_000L
    }
}
