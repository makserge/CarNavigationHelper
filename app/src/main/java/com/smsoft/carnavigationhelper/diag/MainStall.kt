package com.smsoft.carnavigationhelper.diag

import android.os.Debug
import android.os.Handler
import android.os.Looper
import android.os.SystemClock

/**
 * Finds the moments the main thread does not answer (pure, unit-tested; 17a). The navigation loop, the prompt queue and
 * the camera all run on the main thread: while it is busy nothing on the screen moves, no prompt is decided and no
 * prompt starts. A watchdog thread calls [tick] every [StallWatch.TICK_MS]; a tick with no question open asks the main
 * thread one ([tick] returns true: post a Runnable that calls [answered]). A question that is open longer than
 * [thresholdMs] has the stack of the main thread sampled once (what it is busy with), and when the answer comes the
 * line of the stall is returned: how long, and where it was.
 */
class StallTracker(
    private val thresholdMs: Long = THRESHOLD_MS,
    private val maxPerMinute: Int = 20,
) {
    private var askedAt = -1L
    private var sample: String? = null
    private var sampleAfterMs = 0L
    private var extraAtAsk: String? = null
    private var minuteStart = 0L
    private var minuteLines = 0
    private var suppressed = 0

    /** Watchdog thread. True: ask the main thread now. [stack] is read at most once per stall. [extra]: counters read when asking (e.g. GC). */
    @Synchronized
    fun tick(nowMs: Long, stack: () -> String, extra: () -> String? = { null }): Boolean {
        if (askedAt < 0) {
            askedAt = nowMs
            sample = null
            extraAtAsk = extra()
            return true
        }
        if (sample == null && nowMs - askedAt >= thresholdMs) {
            sample = stack()
            sampleAfterMs = nowMs - askedAt
        }
        return false
    }

    /** Main thread: it got to the question at [nowMs]. Returns the line of a stall of [thresholdMs] or more, else null. [extra]: the counters now. */
    @Synchronized
    fun answered(nowMs: Long, extra: String? = null): String? {
        val asked = askedAt
        if (asked < 0) return null
        askedAt = -1L
        val took = nowMs - asked
        if (took < thresholdMs) return null
        if (nowMs - minuteStart >= 60_000L) {
            minuteStart = nowMs
            minuteLines = 0
        }
        if (minuteLines >= maxPerMinute) {
            suppressed++
            return null
        }
        minuteLines++
        val more = if (suppressed > 0) " suppressed=$suppressed" else ""
        suppressed = 0
        val counters = if (extraAtAsk != null || extra != null) " before=[${extraAtAsk ?: "-"}] after=[${extra ?: "-"}]" else ""
        // The answer came before the next tick could look at the stack: the stall is known, its place is not
        return "stall main=${took}ms$more$counters at(+${if (sample == null) "-" else sampleAfterMs.toString()}ms)=${sample ?: "not sampled"}"
    }

    companion object {
        const val THRESHOLD_MS = 200L

        /** The top [max] frames of a stack as one line: "Class.method:line < Class.method:line", without package names. */
        fun frames(stack: Array<StackTraceElement>, max: Int = 14): String {
            if (stack.isEmpty()) return "no stack"
            return stack.take(max).joinToString(" < ") { e ->
                "${e.className.substringAfterLast('.')}.${e.methodName}:${e.lineNumber}"
            }
        }
    }
}

/**
 * The watchdog of [StallTracker] on Android: a daemon thread that runs only while a trip is on ([start] / [stop]) and
 * writes each stall of the main thread as one line to the announce log ("stall main=1240ms ... at(+210ms)=..."). The
 * cost is one empty Runnable on the main thread every [TICK_MS].
 */
class StallWatch(private val sink: (String) -> Unit) {
    private val tracker = StallTracker()
    private val main = Handler(Looper.getMainLooper())
    @Volatile
    private var thread: Thread? = null

    private val answer = Runnable {
        val line = tracker.answered(SystemClock.uptimeMillis(), counters())
        if (line != null) sink(line)
    }

    @Synchronized
    fun start() {
        if (thread != null) return
        val t = Thread({
            val self = Thread.currentThread()
            while (thread === self) {
                try {
                    val ask = tracker.tick(
                        SystemClock.uptimeMillis(),
                        { StallTracker.frames(Looper.getMainLooper().thread.stackTrace) },
                        { counters() },
                    )
                    if (ask) main.post(answer)
                    Thread.sleep(TICK_MS)
                } catch (_: InterruptedException) {
                    break
                } catch (_: Throwable) {
                    // never take the app down for a diagnostic
                }
            }
        }, "MainStallWatch")
        t.isDaemon = true
        thread = t
        t.start()
    }

    @Synchronized
    fun stop() {
        val t = thread ?: return
        thread = null
        t.interrupt()
    }

    // Garbage collections so far and the time they blocked the app: a stall with a jump here was the collector
    private fun counters(): String? = try {
        "gc=${Debug.getRuntimeStat("art.gc.gc-count")} gcMs=${Debug.getRuntimeStat("art.gc.gc-time")} blockGc=${Debug.getRuntimeStat("art.gc.blocking-gc-count")} blockGcMs=${Debug.getRuntimeStat("art.gc.blocking-gc-time")}"
    } catch (_: Throwable) {
        null
    }

    companion object {
        const val TICK_MS = 100L
    }
}
