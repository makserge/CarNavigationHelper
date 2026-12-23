package com.un4seen.bass

import java.io.Closeable

/**
 * One resource opened ahead for a key (the file descriptor of the song that comes next, opened off the main thread
 * while the current one plays). [offer] keeps the newest one and closes the one it replaces; [take] hands it over
 * only for the same key (else null: the caller opens it itself as before). Thread-safe. Pure, unit-tested.
 */
class PrefetchSlot<K : Any, V : Closeable> {
    private var key: K? = null
    private var value: V? = null

    @Synchronized
    fun offer(k: K, v: V) {
        val old = value
        key = k
        value = v
        if (old != null && old !== v) closeQuietly(old)
    }

    /** The resource opened ahead for [k], removed from the slot; null when there is none for it. */
    @Synchronized
    fun take(k: K): V? {
        if (key != k) return null
        val v = value
        key = null
        value = null
        return v
    }

    @Synchronized
    fun has(k: K): Boolean = key == k && value != null

    @Synchronized
    fun clear() {
        value?.let { closeQuietly(it) }
        key = null
        value = null
    }

    private fun closeQuietly(v: V) {
        try {
            v.close()
        } catch (_: Exception) {
        }
    }
}
