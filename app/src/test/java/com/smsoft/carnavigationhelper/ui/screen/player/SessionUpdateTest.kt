package com.smsoft.carnavigationhelper.ui.screen.player

import org.junit.Assert.assertEquals
import org.junit.Test

class SessionUpdateTest {

    private fun stored(vararg ids: String) = ids.map { it to "uri-$it" }

    @Test
    fun unchangedPlaylistLeavesTheSessionAlone() {
        assertEquals(
            SessionUpdate.None,
            SessionUpdate.plan(listOf("1", "2", "3"), 1, "uri-2", stored("3", "1", "2"))
        )
    }

    @Test
    fun syncedAndUnblacklistedSongsAreAppended() {
        assertEquals(
            SessionUpdate.Patch(removeIndices = emptyList(), addIds = listOf("4", "5")),
            SessionUpdate.plan(listOf("1", "2"), 0, "uri-1", stored("1", "2", "4", "5"))
        )
    }

    @Test
    fun goneSongsLeaveTheQueueButNeverThePlayingOne() {
        // 2 (playing) and 4 are gone from the table; only 4 is removed, highest index first
        assertEquals(
            SessionUpdate.Patch(removeIndices = listOf(3), addIds = emptyList()),
            SessionUpdate.plan(listOf("1", "2", "3", "4"), 1, "uri-2", stored("1", "3"))
        )
        assertEquals(
            SessionUpdate.Patch(removeIndices = listOf(2, 0), addIds = listOf("9")),
            SessionUpdate.plan(listOf("1", "2", "3"), 1, "uri-2", stored("2", "9"))
        )
    }

    @Test
    fun replacedRowsKeepThePlayingSongByItsFile() {
        // All ids are new (another scan), the playing file is still there under id 12
        val update = SessionUpdate.plan(
            listOf("1", "2"), 1, "uri-b",
            listOf("11" to "uri-a", "12" to "uri-b", "13" to "uri-c")
        )
        assertEquals(SessionUpdate.Replace(startId = "12"), update)
        assertEquals(
            SessionUpdate.Replace(startId = null),
            SessionUpdate.plan(listOf("1"), 0, "uri-x", stored("11"))
        )
        assertEquals(
            SessionUpdate.Replace(startId = null),
            SessionUpdate.plan(listOf("1"), 0, null, stored("11"))
        )
    }

    @Test
    fun emptySessionGetsTheTable() {
        assertEquals(SessionUpdate.Replace(startId = null), SessionUpdate.plan(emptyList(), -1, null, stored("1")))
    }

    @Test
    fun emptyTableNeverEmptiesThePlayer() {
        assertEquals(SessionUpdate.None, SessionUpdate.plan(listOf("1", "2"), 0, "uri-1", emptyList()))
    }
}
