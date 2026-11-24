package com.smsoft.carnavigationhelper.data.transfer

import java.net.URI
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit

// The streams the add-on allows one client at once (X-Max-Streams, 8) are shared by everything this app runs against that
// host: a region pack with three files, a music sync, the probe, a charger download. Each engine honours the limit only for
// itself, so together they could ask for more and be answered 503. This is the one budget of a host: every request takes a
// permit before it is sent and gives it back when its reply is closed. Fair, so a new transfer is not starved by the
// workers of a bigger one.
class HostStreamBudget(capacity: Int = DEFAULT_CAPACITY) {
    private class Permits(n: Int) : Semaphore(n, true) {
        fun shrink(n: Int) = reducePermits(n)
    }

    private val semaphore = Permits(capacity)
    private val lock = Any()
    private var capacityNow = capacity

    val capacity: Int get() = synchronized(lock) { capacityNow }

    // Permits taken now
    val inUse: Int get() = synchronized(lock) { capacityNow - semaphore.availablePermits() }

    // The server said how many streams it allows (X-Max-Streams). Only ever follows the server, up or down
    fun setCapacity(value: Int) {
        val wanted = value.coerceIn(1, MAX_CAPACITY)
        synchronized(lock) {
            if (wanted > capacityNow) semaphore.release(wanted - capacityNow)
            if (wanted < capacityNow) semaphore.shrink(capacityNow - wanted)
            capacityNow = wanted
        }
    }

    // Waits for a permit; CancellationException when the cancel fires first. Every acquire must be paired with release()
    fun acquire(cancel: TransferCancel?) {
        while (true) {
            cancel?.throwIfCancelled()
            if (semaphore.tryAcquire(100, TimeUnit.MILLISECONDS)) return
        }
    }

    fun release() {
        semaphore.release()
    }

    companion object {
        const val DEFAULT_CAPACITY = 8
        private const val MAX_CAPACITY = 64

        private val budgets = ConcurrentHashMap<String, HostStreamBudget>()

        // host:port of the url; the same budget for every client of that server
        fun forUrl(url: String): HostStreamBudget {
            val key = runCatching {
                val uri = URI(url)
                val port = if (uri.port >= 0) uri.port else if (uri.scheme == "https") 443 else 80
                "${uri.host?.lowercase()}:$port"
            }.getOrDefault(url)
            return budgets.getOrPut(key) { HostStreamBudget() }
        }
    }
}
