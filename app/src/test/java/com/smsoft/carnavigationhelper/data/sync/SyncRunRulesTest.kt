package com.smsoft.carnavigationhelper.data.sync

import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SyncRunRulesTest {
    private val minute = 60_000L
    private val absent = (1..30).map { "Album/$it.mp3" }

    private fun removal(automatic: Boolean, now: Long, previousKey: String, heldSince: Long) =
        SyncRules.absentRemoval(absent, 100, false, previousKey, heldSince, now, automatic)

    @Test
    fun firstHoldRecordsItsTime() {
        val first = removal(automatic = false, now = 5_000, previousKey = "", heldSince = 0)
        assertFalse(first.remove)
        assertEquals(5_000L, first.heldSince)
    }

    @Test
    fun automaticRunDoesNotConfirmAYoungHold() {
        val key = SyncRules.removalKey(absent)
        val second = removal(automatic = true, now = 10 * minute, previousKey = key, heldSince = 0 + minute)
        assertFalse(second.remove)
        // The hold keeps its first time, so it can still age
        assertEquals(minute, second.heldSince)
        assertEquals(key, second.pendingKey)
    }

    @Test
    fun automaticRunConfirmsAnOldHold() {
        val key = SyncRules.removalKey(absent)
        assertTrue(removal(automatic = true, now = 31 * minute, previousKey = key, heldSince = minute).remove)
        // A hold stored by an older version has no time and counts as old
        assertTrue(removal(automatic = true, now = minute, previousKey = key, heldSince = 0).remove)
    }

    @Test
    fun manualRunConfirmsAtAnyTime() {
        val key = SyncRules.removalKey(absent)
        assertTrue(removal(automatic = false, now = 2 * minute, previousKey = key, heldSince = minute).remove)
    }

    @Test
    fun clockSetBackDoesNotConfirmAutomatically() {
        val key = SyncRules.removalKey(absent)
        assertFalse(removal(automatic = true, now = minute, previousKey = key, heldSince = 100 * minute).remove)
    }

    @Test
    fun automaticRunsPauseAfterStop() {
        val stop = 1_000_000L
        assertFalse(SyncRules.automaticAllowed(stop + 9 * minute, stop))
        assertTrue(SyncRules.automaticAllowed(stop + 10 * minute, stop))
        assertTrue(SyncRules.automaticAllowed(stop, 0))
        // A stop time in the future (clock set back) does not block for good
        assertTrue(SyncRules.automaticAllowed(stop - minute, stop))
    }

    @Test
    fun folderChangeDecisions() {
        assertEquals(SyncRules.FolderChange.SAME, SyncRules.folderChange("content://a", "content://a"))
        assertEquals(SyncRules.FolderChange.CHANGED, SyncRules.folderChange("content://a", "content://b"))
        // Records of an older version have no folder stored: kept, and the folder is stored
        assertEquals(SyncRules.FolderChange.ADOPT, SyncRules.folderChange("", "content://a"))
    }

    @Test
    fun bookkeepingOfAnOlderVersionStillReads() {
        val old = """{"pendingRemovals":"k","pendingRemovalCount":3}"""
        val read = Json { ignoreUnknownKeys = true }.decodeFromString(SyncBookkeeping.serializer(), old)
        assertEquals(0L, read.pendingSince)
        assertEquals(0L, read.stoppedAt)
        assertEquals("", read.folderUri)
    }
}
