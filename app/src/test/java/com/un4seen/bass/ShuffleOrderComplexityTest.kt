package com.un4seen.bass

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

// The shuffle order was quadratic (a list lookup per song), which froze Next for seconds with 15,000 songs. These tests
// count equals calls instead of measuring time, so they cannot be flaky and a quadratic version fails them for sure
class ShuffleOrderComplexityTest {
    private var equalsCalls = 0L

    private inner class Key(val v: Int) {
        override fun hashCode() = v
        override fun equals(other: Any?): Boolean {
            equalsCalls++
            return other is Key && other.v == v
        }
    }

    private fun keys(n: Int) = (1..n).map { Key(it) }

    private fun newOrder(n: Int): Pair<KeyedShuffleOrder<Key>, List<Key>> {
        val ids = keys(n)
        val order = KeyedShuffleOrder<Key>(Random(7))
        order.setEnabled(true, ids, ids[n / 2])
        return order to ids
    }

    private fun run(name: String, op: (KeyedShuffleOrder<Key>, List<Key>) -> Unit) {
        val sizes = listOf(2_000, 20_000)
        val calls = sizes.map { n ->
            val (order, ids) = newOrder(n)
            equalsCalls = 0
            op(order, ids)
            equalsCalls
        }
        for (i in sizes.indices) {
            assertTrue("$name n=${sizes[i]}: ${calls[i]} equals calls", calls[i] <= 8L * sizes[i])
        }
        // Linear: ten times the songs, about ten times the calls (the quadratic code gives a hundred times)
        assertTrue("$name: ${calls[0]} -> ${calls[1]}", calls[1] <= 12L * maxOf(calls[0], sizes[0].toLong()))
    }

    @Test
    fun setEnabledIsLinear() = run("setEnabled") { order, ids -> order.setEnabled(true, ids, ids[3]) }

    @Test
    fun syncAfterOneRemovalIsLinear() = run("sync") { order, ids ->
        val rest = ids.filter { it.v != 10 }
        order.sync(rest, order.currentId)
    }

    @Test
    fun syncAfterOneAdditionIsLinear() = run("sync add") { order, ids ->
        order.sync(ids + Key(ids.size + 1), order.currentId)
    }

    @Test
    fun removeIsLinear() = run("remove") { order, ids -> order.remove(ids[10]) }

    @Test
    fun removeAllIsLinear() = run("removeAll") { order, ids -> order.removeAll(ids.filter { it.v % 100 == 0 }.toHashSet()) }

    @Test
    fun nextIsLinear() = run("next") { order, ids ->
        repeat(5) { assertNotNull(order.next(ids, wrapAround = true)) }
    }

    @Test
    fun nextWithAWrapIsLinear() = run("next wrap") { order, ids ->
        // Walk to the end of the order, then wrap around
        var guard = 0
        while (guard++ < ids.size + 2) {
            if (order.next({ ids }, wrapAround = false) == null) break
        }
        assertNotNull(order.next({ ids }, wrapAround = true))
    }

    @Test
    fun focusIsLinear() = run("focus") { order, ids -> order.focus(ids.last()) }

    @Test
    fun nextAsksForTheIdsOnlyWhenTheOrderWraps() {
        val ids = (1..6).map { it.toString() }
        val order = ShuffleOrder(Random(3))
        order.setEnabled(true, ids, "1")
        var asked = 0
        repeat(ids.size - 1) {
            assertNotNull(order.next({ asked++; ids }, wrapAround = true))
        }
        assertEquals("not asked for ids - 1 Nexts", 0, asked)
        assertNotNull(order.next({ asked++; ids }, wrapAround = true))
        assertEquals("asked once on the wrap", 1, asked)
    }

    @Test
    fun nextWithoutWrapOrWhenOffNeverAsksForTheIds() {
        val order = ShuffleOrder(Random(3))
        var asked = 0
        assertNull(order.next({ asked++; listOf("1") }, wrapAround = true))
        order.setEnabled(true, listOf("1"), "1")
        assertNull(order.next({ asked++; listOf("1") }, wrapAround = false))
        assertEquals(0, asked)
    }

    @Test
    fun removeKeepsTheCurrentSongAndTheHistory() {
        val ids = (1..8).map { it.toString() }
        val order = ShuffleOrder(Random(5))
        order.setEnabled(true, ids, "3")
        val first = order.currentId
        val second = order.next(ids, wrapAround = true)!!
        val third = order.next(ids, wrapAround = true)!!
        // The first song is in the history: it leaves, the current one stays, Previous still reaches the second
        order.remove(first!!)
        assertEquals(third, order.currentId)
        assertEquals(second, order.previous())
        assertFalse(first in order.snapshot())
        assertEquals(7, order.snapshot().size)
    }

    @Test
    fun removeOfAnUnplayedSongKeepsThePositionAndNothingIsPlayedTwice() {
        val ids = (1..8).map { it.toString() }
        val order = ShuffleOrder(Random(5))
        order.setEnabled(true, ids, "3")
        val current = order.currentId
        val upcoming = order.snapshot()[3]
        order.remove(upcoming)
        assertEquals(current, order.currentId)
        val played = mutableListOf(current!!)
        while (true) played.add(order.next(ids, wrapAround = false) ?: break)
        assertEquals(played.distinct(), played)
        assertEquals(ids.toSet() - upcoming, played.toSet())
    }

    @Test
    fun removingTheCurrentSongLeavesTheOrderAtTheFollowingOne() {
        val ids = (1..5).map { it.toString() }
        val order = ShuffleOrder(Random(2))
        order.setEnabled(true, ids, "1")
        val following = order.snapshot()[1]
        order.remove("1")
        assertEquals(following, order.currentId)
    }

    @Test
    fun removeAllIsTheSameAsOneRemovalAfterTheOther() {
        val ids = (1..30).map { it.toString() }
        fun fresh(): ShuffleOrder {
            val order = ShuffleOrder(Random(11))
            order.setEnabled(true, ids, "7")
            repeat(4) { order.next(ids, true) }
            return order
        }
        val a = fresh()
        val b = fresh()
        val gone = listOf("2", "9", "21", "30")
        gone.forEach { a.remove(it) }
        b.removeAll(gone)
        assertEquals(a.snapshot(), b.snapshot())
        assertEquals(a.currentId, b.currentId)
    }

    @Test
    fun removeDoesNothingWhenOffOrUnknown() {
        val order = ShuffleOrder(Random(1))
        order.remove("x")
        order.setEnabled(true, listOf("1", "2"), "1")
        order.remove("zz")
        assertEquals(2, order.snapshot().size)
    }
}
