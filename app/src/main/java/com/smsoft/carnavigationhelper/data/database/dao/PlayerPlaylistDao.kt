package com.smsoft.carnavigationhelper.data.database.dao

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.Query
import androidx.room.Transaction
import com.smsoft.carnavigationhelper.data.database.entity.Song
import kotlinx.coroutines.flow.Flow

@Dao
interface PlayerPlaylistDao {
    // Playable songs only, blacklisted ones are never played
    @Query("SELECT * FROM ${Song.TABLE_NAME} WHERE isBlacklisted = 0 ORDER BY id")
    fun getAll(): Flow<List<Song>>

    // The list of the screen and the queue: the playable songs without the image column (a blob, unused) and with the flag
    // as a constant, so a row is a few bytes smaller and fewer CursorWindow refills are needed at 15,000 rows
    @Query(
        "SELECT id, fileName, artist, title, duration, contentUri, fileSize, loudness, peak, 0 AS isBlacklisted " +
            "FROM ${Song.TABLE_NAME} WHERE isBlacklisted = 0 ORDER BY id"
    )
    fun getPlaylist(): Flow<List<Song>>

    @Query("SELECT * FROM ${Song.TABLE_NAME} WHERE isBlacklisted = 1 ORDER BY artist, title")
    fun getBlacklisted(): Flow<List<Song>>

    @Query("SELECT * FROM ${Song.TABLE_NAME} WHERE id = :id")
    fun get(id: Long): Song?

    // What a rescan carries over per file, without the image blob
    @Query("SELECT id, contentUri, isBlacklisted, loudness, peak FROM ${Song.TABLE_NAME}")
    suspend fun getKept(): List<SongKeep>

    // Every file in the playlist, blacklisted ones included
    @Query("SELECT contentUri FROM ${Song.TABLE_NAME}")
    suspend fun getUris(): List<String>

    @Query("UPDATE ${Song.TABLE_NAME} SET isBlacklisted = :blacklisted WHERE id = :id")
    suspend fun setBlacklisted(id: Long, blacklisted: Boolean)

    @Query("UPDATE ${Song.TABLE_NAME} SET loudness = :loudness, peak = :peak WHERE id = :id")
    suspend fun setLoudness(id: Long, loudness: Double, peak: Double)

    @Insert
    suspend fun insertAll(entities: List<Song>)

    @Query("DELETE FROM ${Song.TABLE_NAME} WHERE contentUri = :uri")
    suspend fun deleteByUri(uri: String)

    @Query("DELETE FROM ${Song.TABLE_NAME}")
    suspend fun clear()

    // One transaction, so a failed insert keeps the old playlist instead of leaving it empty.
    // A file that is still there keeps its id, blacklist flag and loudness (by uri, PlaylistRules.carryOver), so a
    // rescan does not disturb the running player session; files that are gone lose their row
    @Transaction
    suspend fun replaceAll(entities: List<Song>) {
        val rows = PlaylistRules.carryOver(entities, getKept())
        clear()
        insertAll(rows)
    }
}
