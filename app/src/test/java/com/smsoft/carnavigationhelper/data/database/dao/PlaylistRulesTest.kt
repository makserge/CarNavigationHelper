package com.smsoft.carnavigationhelper.data.database.dao

import com.smsoft.carnavigationhelper.data.database.entity.Song
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PlaylistRulesTest {

    private fun scanned(uri: String) = Song(fileName = uri, duration = 1000, contentUri = uri, fileSize = 10)

    @Test
    fun keptFilesKeepIdBlacklistAndLoudness() {
        val previous = listOf(
            SongKeep(id = 7, contentUri = "a", isBlacklisted = true, loudness = -12.0, peak = 0.9),
            SongKeep(id = 3, contentUri = "b", isBlacklisted = false, loudness = null, peak = null),
            SongKeep(id = 9, contentUri = "gone", isBlacklisted = true, loudness = -8.0, peak = 1.0),
        )
        val rows = PlaylistRules.carryOver(listOf(scanned("a"), scanned("b"), scanned("new")), previous)

        assertEquals(listOf(7L, 3L, 0L), rows.map { it.id })
        assertEquals(listOf(true, false, false), rows.map { it.isBlacklisted })
        assertEquals(-12.0, rows[0].loudness!!, 0.0)
        assertEquals(0.9, rows[0].peak!!, 0.0)
        assertNull(rows[1].loudness)
        // A file that is gone does not come back
        assertFalse(rows.any { it.contentUri == "gone" })
    }

    @Test
    fun loudnessIsCarriedOnlyWhenComplete() {
        val previous = listOf(SongKeep(id = 1, contentUri = "a", isBlacklisted = false, loudness = -10.0, peak = null))
        val row = PlaylistRules.carryOver(listOf(scanned("a")), previous).single()
        assertEquals(1L, row.id)
        assertNull(row.loudness)
    }

    @Test
    fun aUriScannedTwiceKeepsTheOldIdOnce() {
        val previous = listOf(SongKeep(id = 5, contentUri = "a", isBlacklisted = true, loudness = null, peak = null))
        val rows = PlaylistRules.carryOver(listOf(scanned("a"), scanned("a")), previous)
        assertEquals(listOf(5L, 0L), rows.map { it.id })
        assertTrue(rows[0].isBlacklisted)
        assertFalse(rows[1].isBlacklisted)
    }

    @Test
    fun firstScanGetsNewIds() {
        val rows = PlaylistRules.carryOver(listOf(scanned("a"), scanned("b")), emptyList())
        assertEquals(listOf(0L, 0L), rows.map { it.id })
    }
}
