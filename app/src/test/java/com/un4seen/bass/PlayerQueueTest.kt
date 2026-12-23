package com.un4seen.bass

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

// The queue of the player must not rebuild its per-item data per call and must not report a timeline change for a plain
// song change: with 15,000 songs every timeline change meant about a second of work on the main thread
class PlayerQueueTest {
    private data class Item(val id: String, val storedMs: Long)
    private data class Data(val id: String, val durationMs: Long?)

    private fun queue() = PlayerQueue<Item, Data>({ it.id }, { it.storedMs }) { item, ms -> Data(item.id, ms) }

    private fun items(n: Int, storedMs: Long = 1000) = (1..n).map { Item(it.toString(), storedMs) }

    @Test
    fun factoryRunsOncePerItem() {
        val q = queue()
        q.set(items(1000))
        assertEquals(1000, q.factoryCalls)
        repeat(50) { q.data(it, 5000) }
        assertEquals("getState calls build nothing", 1000, q.factoryCalls)
        q.add(5, items(3).map { it.copy(id = "n" + it.id) })
        assertEquals(1003, q.factoryCalls)
        q.removeRange(10, 11)
        assertEquals("a removal builds nothing", 1003, q.factoryCalls)
        q.removeRange(0, 20)
        assertEquals(1003, q.factoryCalls)
    }

    @Test
    fun advancingChangesNoTimeline() {
        val q = queue()
        q.set(items(100))
        q.data(0, 4000)
        val version = q.timelineVersion
        for (index in listOf(1, 2, 3, 50, 49, 0)) q.data(index, 4000L + index)
        assertEquals(version, q.timelineVersion)
    }

    @Test
    fun theDurationIsTheSameBeforeAndAfterTheSongBecomesCurrent() {
        val q = queue()
        q.set(items(5, storedMs = 123_000))
        val before = q.data(0, 999_000).toList()
        val after = q.data(3, 777_000).toList()
        assertEquals(before, after)
        assertEquals(123_000L, after[3].durationMs)
    }

    @Test
    fun oneRemovalIsOneTimelineChangeAndARangeIsOne() {
        val q = queue()
        q.set(items(200))
        val v = q.timelineVersion
        q.removeRange(7, 8)
        assertEquals(v + 1, q.timelineVersion)
        q.removeRange(20, 120)
        assertEquals(v + 2, q.timelineVersion)
        q.removeRange(5, 5)
        assertEquals("an empty range is nothing", v + 2, q.timelineVersion)
        assertEquals(99, q.items.size)
    }

    @Test
    fun aNextIsOnePublish() {
        // What Next does: the removal of the playing song, then the new song is loaded (current index and stream), then
        // one getState. The Media3 timeline changes once
        val q = queue()
        q.set(items(300))
        q.data(10, 5000)
        val v = q.timelineVersion
        q.removeRange(10, 11)
        q.data(10, 6000)
        assertEquals(v + 1, q.timelineVersion)
    }

    @Test
    fun anAutoAdvanceIsNoTimelineChange() {
        val q = queue()
        q.set(items(300))
        q.data(10, 5000)
        val v = q.timelineVersion
        q.data(11, 6000)
        assertEquals(v, q.timelineVersion)
    }

    @Test
    fun aSongWithoutStoredDurationShowsTheStreamDurationOnlyWhileLoaded() {
        val q = queue()
        q.set(listOf(Item("a", 0), Item("b", 2000), Item("c", 0)))
        assertNull(q.data(0, null)[0].durationMs)
        val v = q.timelineVersion
        assertEquals(9000L, q.data(0, 9000)[0].durationMs)
        assertEquals(v + 1, q.timelineVersion)
        // Same stream, same state: nothing changes
        q.data(0, 9000)
        assertEquals(v + 1, q.timelineVersion)
        // The next song: the old one goes back to unknown, the new one shows its stream
        val d = q.data(2, 4000)
        assertNull(d[0].durationMs)
        assertEquals(2000L, d[1].durationMs)
        assertEquals(4000L, d[2].durationMs)
    }

    @Test
    fun theOverriddenItemFollowsRemovalsBeforeIt() {
        val q = queue()
        q.set(listOf(Item("a", 1), Item("b", 1), Item("c", 0)))
        q.data(2, 7000)
        q.removeRange(0, 1)
        // c is at index 1 now; asking for it again is no further change except the removal itself
        val v = q.timelineVersion
        assertEquals(7000L, q.data(1, 7000)[1].durationMs)
        assertEquals(v, q.timelineVersion)
    }
}
