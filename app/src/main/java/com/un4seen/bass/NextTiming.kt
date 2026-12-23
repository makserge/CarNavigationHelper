package com.un4seen.bass

import android.os.SystemClock
import android.util.Log

// Timing of one Next / song change for the freeze analysis (adb logcat -s NextTiming). Off in normal builds: the
// constant is false, so every call is dead code. Never throws: a logging error must not break the player
object NextTiming {
    const val ENABLED = false

    private var t0 = 0L

    private fun now() = SystemClock.elapsedRealtimeNanos()

    private fun ms(nanos: Long): String = (nanos / 1000L / 1000.0).toString().take(8)

    fun start(label: String) {
        if (!ENABLED) return
        try {
            t0 = now()
            Log.i("NextTiming", "+0.0ms $label")
        } catch (_: Throwable) {
        }
    }

    fun mark(label: String) {
        if (!ENABLED) return
        try {
            Log.i("NextTiming", "+${ms(now() - t0)}ms $label")
        } catch (_: Throwable) {
        }
    }

    // For getState: the start time of the call, 0 when off
    fun begin(): Long = if (ENABLED) now() else 0L

    fun end(label: String, since: Long) {
        if (!ENABLED) return
        try {
            Log.i("NextTiming", "$label took ${ms(now() - since)}ms (at +${ms(now() - t0)}ms)")
        } catch (_: Throwable) {
        }
    }
}
