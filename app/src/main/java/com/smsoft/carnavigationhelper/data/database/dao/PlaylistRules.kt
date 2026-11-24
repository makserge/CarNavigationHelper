package com.smsoft.carnavigationhelper.data.database.dao

import com.smsoft.carnavigationhelper.data.database.entity.Song

// What a rescan keeps of a row whose file is still in the folder (same contentUri)
data class SongKeep(
    val id: Long,
    val contentUri: String,
    val isBlacklisted: Boolean,
    val loudness: Double?,
    val peak: Double?,
)

// Pure decisions of PlayerPlaylistDao.replaceAll, kept apart so they can be unit-tested without Room
object PlaylistRules {
    // A scanned song takes over the id, the blacklist flag and the measured loudness of the old row with the same
    // contentUri. The id is the player's mediaId, so the running session, Next/dislike (which blacklist by id) and the
    // loudness measurements keep working after a rescan, and blacklisted songs stay blacklisted.
    // New files get id 0 (generated on insert). A uri scanned twice keeps the old id only once, ids must stay unique
    fun carryOver(scanned: List<Song>, previous: List<SongKeep>): List<Song> {
        val byUri = previous.associateBy { it.contentUri }
        val usedIds = HashSet<Long>()
        return scanned.map { song ->
            val old = byUri[song.contentUri]
            if (old == null || !usedIds.add(old.id)) {
                song.copy(id = 0)
            } else {
                val measured = old.loudness != null && old.peak != null
                song.copy(
                    id = old.id,
                    isBlacklisted = old.isBlacklisted,
                    loudness = if (measured) old.loudness else song.loudness,
                    peak = if (measured) old.peak else song.peak,
                )
            }
        }
    }
}
