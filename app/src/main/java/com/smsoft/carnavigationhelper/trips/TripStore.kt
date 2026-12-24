package com.smsoft.carnavigationhelper.trips

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.io.File

/**
 * A queued trip: the JSON as sent to the add-on, and how often the add-on rejected it. [trackOwed]: the add-on has the trip, but
 * it was sent without its track ("Include the driven route" was off); the entry keeps the track so that it can be sent later.
 */
data class StoredTrip(
    val id: String,
    val json: JsonObject,
    val rejections: Int = 0,
    val uploaded: Boolean = false,
    val trackOwed: Boolean = false,
)

/**
 * Finished trips waiting for the upload: JSON lines (one entry per line) in one file, newest last. An entry is
 * pending or uploaded; uploaded ones are removed ("trimmed") as soon as the upload is confirmed. At most [cap]
 * entries are kept, the oldest go first (uploaded ones before pending ones). Thread safe.
 */
class TripStore(
    private val file: File,
    private val cap: Int = 500,
    private val readLines: (File) -> List<String> = { it.readLines(Charsets.UTF_8) },
) {
    private val lock = Any()
    private val mutablePending = MutableStateFlow(0)

    /** Number of trips waiting for the upload. */
    val pendingCount: StateFlow<Int> = mutablePending.asStateFlow()

    /** Reads the queue file for the pending count. Disk access: call it off the main thread (the app does it at start). */
    fun refresh() {
        mutablePending.value = pending().size
    }

    /** True when the trip is in the queue file (also when it already was). False: invalid trip, or the file could not be read or written. */
    fun add(trip: Trip): Boolean {
        val problem = TripSerializer.validate(trip)
        if (problem != null) return false
        return synchronized(lock) {
            // Unreadable is not empty: saving now would drop every trip that still waits. The journal keeps this one
            val all = load() ?: return@synchronized false
            val id = trip.id.lowercase()
            if (all.any { it.id == id }) return@synchronized true
            all += StoredTrip(id, TripSerializer.toJson(trip))
            save(trim(all))
        }
    }

    fun pending(): List<StoredTrip> = synchronized(lock) { load().orEmpty().filter { !it.uploaded && !it.trackOwed } }

    /** Trips the add-on has without their track (uploaded while the track was switched off), oldest first. */
    fun owedTracks(): List<StoredTrip> = synchronized(lock) { load().orEmpty().filter { it.trackOwed && !it.uploaded } }

    /**
     * The add-on stored these: they leave the queue. Those in [withoutTrack] were sent without their track: an entry that has a track
     * stays (as [StoredTrip.trackOwed]) so the track can still be sent when the user switches it on; it never counts as pending.
     */
    fun markUploaded(ids: Collection<String>, withoutTrack: Collection<String> = emptyList()) {
        if (ids.isEmpty()) return
        synchronized(lock) {
            val set = ids.toSet()
            val owed = withoutTrack.toSet()
            // Unreadable is not empty: nothing is written over it
            val all = (load() ?: return).mapNotNull {
                when {
                    it.id !in set -> it
                    it.id in owed && "shape" in it.json -> it.copy(trackOwed = true, rejections = 0)
                    else -> null
                }
            }.toMutableList()
            // At most MAX_OWED trips wait for their track (each holds up to ~16 KB of shape): the oldest go first
            var extra = all.count { it.trackOwed } - MAX_OWED
            if (extra > 0) all.removeAll { o -> o.trackOwed && extra-- > 0 }
            save(all)
        }
    }

    /** The add-on rejected this trip. It stays for another try and goes after [maxRejections]. Returns true if dropped. */
    fun markRejected(id: String, maxRejections: Int = MAX_REJECTIONS): Boolean = synchronized(lock) {
        val all = load() ?: return false
        val item = all.firstOrNull { it.id == id } ?: return false
        val n = item.rejections + 1
        val drop = n >= maxRejections
        save(all.mapNotNull { if (it.id != id) it else if (drop) null else it.copy(rejections = n) })
        drop
    }

    private fun trim(all: MutableList<StoredTrip>): List<StoredTrip> {
        while (all.size > cap) {
            // Uploaded ones first, then those that only owe their track, the oldest pending last
            val i = all.indexOfFirst { it.uploaded }.takeIf { it >= 0 }
                ?: all.indexOfFirst { it.trackOwed }.takeIf { it >= 0 } ?: 0
            all.removeAt(i)
        }
        return all
    }

    // Null when the file is there but can not be read
    private fun load(): MutableList<StoredTrip>? {
        val out = ArrayList<StoredTrip>()
        if (!file.exists()) return out
        val lines = runCatching { readLines(file) }.getOrNull() ?: return null
        for (line in lines) {
            if (line.isBlank()) continue
            // A damaged line (cut by a kill) is skipped
            val item = runCatching {
                val o = Json.parseToJsonElement(line).jsonObject
                val trip = o.getValue("trip").jsonObject
                StoredTrip(
                    id = trip.getValue("id").jsonPrimitive.content,
                    json = trip,
                    rejections = o["n"]?.jsonPrimitive?.intOrNull ?: 0,
                    uploaded = o["s"]?.jsonPrimitive?.contentOrNull == STATE_UPLOADED,
                    trackOwed = o["s"]?.jsonPrimitive?.contentOrNull == STATE_TRACK_OWED,
                )
            }.getOrNull()
            if (item != null) out += item
        }
        return out
    }

    /** True when the queue file was written. On false the file is unchanged and the in-memory count is not updated. */
    private fun save(items: List<StoredTrip>): Boolean {
        val text = items.joinToString("") { item ->
            buildJsonObject {
                put("s", if (item.uploaded) STATE_UPLOADED else if (item.trackOwed) STATE_TRACK_OWED else STATE_PENDING)
                put("n", item.rejections)
                put("trip", item.json)
            }.toString() + "\n"
        }
        if (!AtomicFiles.write(file, text)) return false
        mutablePending.value = items.count { !it.uploaded && !it.trackOwed }
        return true
    }

    companion object {
        const val STATE_PENDING = "pending"
        const val STATE_UPLOADED = "uploaded"
        /** In the add-on without its track; the entry keeps the track for a later upload. */
        const val STATE_TRACK_OWED = "track_owed"
        const val MAX_OWED = 200
        const val MAX_REJECTIONS = 3
    }
}
