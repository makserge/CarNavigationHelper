package com.un4seen.bass

import java.util.concurrent.Executor
import java.util.concurrent.RejectedExecutionException

/**
 * The stream of the song that comes next, created ahead off the main thread while the current one plays (creating it
 * reads the file header and the tags, about 0.3 s on the box). [prefetch] asks for it: [open] runs on [executor] and
 * gives a handle (0 = failed). [take] hands the ready handle over for the same key and never opens anything itself: 0
 * means the caller opens the song as before, which also reports an unreadable one. A handle nobody takes (another
 * song was asked for, the result came too late, [close]) goes to [free]. A handle that [isValid] no longer accepts is
 * freed and not handed over. Thread-safe. Pure, unit-tested.
 */
class StreamPrefetcher<K : Any>(
    private val executor: Executor,
    private val open: (K) -> Int,
    private val free: (Int) -> Unit,
    private val isValid: (Int) -> Boolean = { true },
) {
    private val lock = Any()
    // The key that is being opened or is ready
    private var wanted: K? = null
    private var readyKey: K? = null
    private var readyHandle = 0
    private var closed = false

    /** Opens the stream for [k] ahead, unless it is ready or on its way already. One for another key is given up. */
    fun prefetch(k: K) {
        synchronized(lock) {
            if (closed || wanted == k) return
            dropReady()
            wanted = k
        }
        try {
            executor.execute { run(k) }
        } catch (_: RejectedExecutionException) {
            synchronized(lock) { if (wanted == k) wanted = null }
        }
    }

    private fun run(k: K) {
        val handle = try {
            open(k)
        } catch (_: Exception) {
            0
        }
        if (handle == 0) return
        synchronized(lock) {
            if (!closed && wanted == k && readyHandle == 0) {
                readyKey = k
                readyHandle = handle
            } else {
                free(handle)
            }
        }
    }

    /** The handle opened ahead for [k], or 0 when there is none (not asked for, not ready yet, failed, not valid any more). */
    fun take(k: K): Int = synchronized(lock) {
        if (readyHandle != 0 && readyKey == k) {
            val handle = readyHandle
            readyKey = null
            readyHandle = 0
            wanted = null
            if (isValid(handle)) handle else {
                free(handle)
                0
            }
        } else {
            // Still on its way: the caller opens the song itself now, so the late result is freed
            if (wanted == k) wanted = null
            0
        }
    }

    /** Nothing is wanted any more: the ready handle is freed, and one that is on its way when it arrives. */
    fun clear() = synchronized(lock) {
        dropReady()
        wanted = null
    }

    /** Like [clear], and nothing is opened from now on. */
    fun close() = synchronized(lock) {
        closed = true
        dropReady()
        wanted = null
    }

    private fun dropReady() {
        if (readyHandle != 0) free(readyHandle)
        readyKey = null
        readyHandle = 0
    }
}
