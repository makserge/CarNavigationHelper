package com.smsoft.carnavigationhelper.data.maps

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

// One install lane: at most one region downloads at any time, the others wait in a persistent first-in-first-out queue.
// Only the first region of the queue has a WorkManager work; when it ends the next one is started. No Android here
// (RegionQueueStore below keeps the list on the device).

// One request: the region and the network rule it was asked with
// order: the owner's installOrder (1 = first), 0 for installs that were not ordered by the owner (manual, periodic)
data class QueueEntry(val id: String, val mobile: Boolean, val owner: Boolean, val order: Int = 0)

// What the lane does next: start this entry, after the listed regions (waiting in a retry backoff) were put at the end
data class LanePlan(val start: QueueEntry?, val demote: List<String> = emptyList())

object RegionQueue {
    // A new request goes to the end; one with the owner's order goes in front of the unordered ones and of the ones with
    // a later order (so the queue follows installOrder, then the first-in-first-out list of manual installs). A region
    // that is queued already keeps its place (a resumed region is not sent back); only its network rule is updated
    fun request(queue: List<QueueEntry>, entry: QueueEntry): List<QueueEntry> {
        val at = queue.indexOfFirst { it.id == entry.id }
        if (at >= 0) return queue.mapIndexed { i, e -> if (i == at) entry.copy(order = e.order) else e }
        if (entry.order <= 0) return queue + entry
        val before = queue.indexOfFirst { it.order <= 0 || it.order > entry.order }
        return if (before < 0) queue + entry else queue.take(before) + entry + queue.drop(before)
    }

    // Finished, failed for good or cancelled (running or only queued): leaves the queue, the others move up
    fun remove(queue: List<QueueEntry>, id: String): List<QueueEntry> = queue.filter { it.id != id }

    // Goes to the end (it failed for a reason that may pass, the others get their turn)
    fun rotate(queue: List<QueueEntry>, id: String): List<QueueEntry> {
        val entry = queue.firstOrNull { it.id == id } ?: return queue
        return queue.filter { it.id != id } + entry
    }

    // "Queued (position N)": 1-based among the regions that are waiting (the running ones do not count)
    fun positions(queue: List<QueueEntry>, running: Set<String>): Map<String, Int> {
        val result = LinkedHashMap<String, Int>()
        for (entry in queue) if (entry.id !in running) result[entry.id] = result.size + 1
        return result
    }

    // active: regions that have a WorkManager work (running, or queued behind a backoff); backoff: the ones of them that
    // only wait for a retry delay. The lane is free when nothing is active. A region that only waits for its backoff
    // does not hold the lane while another region waits: it goes to the end and the next one starts
    fun plan(queue: List<QueueEntry>, active: Set<String>, backoff: Set<String>): LanePlan {
        if (queue.isEmpty()) return LanePlan(null)
        if (active.isEmpty()) return LanePlan(queue.first())
        if (!backoff.containsAll(active)) return LanePlan(null)
        val next = queue.firstOrNull { it.id !in active } ?: return LanePlan(null)
        return LanePlan(next, demote = queue.map { it.id }.filter { it in active })
    }

    // A server error (5xx, 408, 429) may pass while another region is served: that region is tried instead. A lost
    // connection is not handed over (everything needs the same network, the transfer waits for it)
    fun handsOver(error: RegionDownloadError): Boolean = error is RegionDownloadError.Http

    fun encode(queue: List<QueueEntry>): String =
        queue.joinToString(";") { it.id + "|" + (if (it.mobile) "1" else "0") + "|" + (if (it.owner) "1" else "0") + "|" + it.order }

    fun decode(text: String?): List<QueueEntry> {
        if (text.isNullOrBlank()) return emptyList()
        val result = ArrayList<QueueEntry>()
        for (part in text.split(';')) {
            val f = part.split('|')
            if (f.size !in 3..4 || !RegionNames.isValidId(f[0]) || result.any { it.id == f[0] }) continue
            result.add(QueueEntry(f[0], f[1] == "1", f[2] == "1", f.getOrNull(3)?.toIntOrNull()?.coerceAtLeast(0) ?: 0))
        }
        return result
    }
}

// The queue on the device: survives a restart of the process, the reboot and the sleep of the box
object RegionQueueStore {
    private const val PREFS = "region_queue"
    private const val KEY = "queue"
    private val state = MutableStateFlow<List<QueueEntry>>(emptyList())
    private var loaded = false

    @Synchronized
    private fun ensureLoaded(context: Context) {
        if (loaded) return
        loaded = true
        state.value = RegionQueue.decode(
            context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY, null),
        )
    }

    // The live queue (for the screen)
    fun flow(context: Context): StateFlow<List<QueueEntry>> {
        ensureLoaded(context)
        return state.asStateFlow()
    }

    fun load(context: Context): List<QueueEntry> {
        ensureLoaded(context)
        return state.value
    }

    @Synchronized
    fun update(context: Context, change: (List<QueueEntry>) -> List<QueueEntry>): List<QueueEntry> {
        ensureLoaded(context)
        val next = change(state.value)
        if (next != state.value) {
            state.value = next
            context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString(KEY, RegionQueue.encode(next)).apply()
        }
        return next
    }
}
