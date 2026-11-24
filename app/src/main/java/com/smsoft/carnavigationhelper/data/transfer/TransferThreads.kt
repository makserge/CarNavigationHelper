package com.smsoft.carnavigationhelper.data.transfer

import java.util.concurrent.ThreadFactory
import java.util.concurrent.atomic.AtomicInteger

// Transfer threads run at background priority, so a sync never competes with the map, the routing or the audio for the CPU
object TransferThreads {
    // Linux nice value of THREAD_PRIORITY_BACKGROUND
    private const val ANDROID_BACKGROUND = 10

    // Before start(): the Java priority (a hint on Android)
    fun background(thread: Thread) {
        runCatching { thread.priority = Thread.MIN_PRIORITY }
    }

    // On the thread itself: the Android scheduler priority. Not available in unit tests (the stubs throw)
    fun applyBackgroundPriority() {
        try {
            android.os.Process.setThreadPriority(ANDROID_BACKGROUND)
        } catch (_: Throwable) {
        }
    }

    fun factory(prefix: String): ThreadFactory {
        val counter = AtomicInteger()
        return ThreadFactory { runnable ->
            Thread(
                {
                    applyBackgroundPriority()
                    runnable.run()
                },
                "$prefix-${counter.incrementAndGet()}",
            ).also {
                it.isDaemon = true
                background(it)
            }
        }
    }
}
