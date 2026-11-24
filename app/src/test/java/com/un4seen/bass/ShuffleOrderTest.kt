package com.un4seen.bass

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

class ShuffleOrderTest {
    private val ids = (1..10).map { it.toString() }

    private fun on(seed: Int = 1, current: String? = "4"): ShuffleOrder =
        ShuffleOrder(Random(seed)).also { it.setEnabled(true, ids, current) }

    @Test
    fun offByDefaultAndNothingToPlay() {
        val order = ShuffleOrder(Random(1))
        assertFalse(order.enabled)
        assertNull(order.next(ids, wrapAround = true))
        assertNull(order.previous())
    }

    @Test
    fun switchingOnKeepsTheCurrentSongFirstAndUsesEverySongOnce() {
        val order = on()
        assertEquals("4", order.currentId)
        assertEquals("4", order.snapshot().first())
        assertEquals(ids.toSet(), order.snapshot().toSet())
        assertEquals(ids.size, order.snapshot().size)
    }

    @Test
    fun orderIsReallyShuffled() {
        val orders = (1..5).map { on(it, "1").snapshot() }
        assertTrue(orders.any { it != ids })
    }

    @Test
    fun nextWalksTheOrderWithoutRepeatsThenStops() {
        val order = on()
        val played = mutableListOf(order.currentId!!)
        while (true) played.add(order.next(ids, wrapAround = false) ?: break)
        assertEquals(ids.size, played.size)
        assertEquals(ids.toSet(), played.toSet())
        // The end of the queue is the end, like without shuffle
        assertNull(order.next(ids, wrapAround = false))
        assertEquals(played.last(), order.currentId)
    }

    @Test
    fun wrapAroundReshufflesAndDoesNotStartWithTheLastSong() {
        for (seed in 1..30) {
            val order = on(seed)
            repeat(ids.size - 1) { order.next(ids, false) }
            val last = order.currentId
            val first = order.next(ids, wrapAround = true)
            assertTrue(first != last)
            assertEquals(ids.toSet(), order.snapshot().toSet())
        }
    }

    @Test
    fun wrapAroundWithOneSongPlaysItAgain() {
        val order = ShuffleOrder(Random(1))
        order.setEnabled(true, listOf("a"), "a")
        assertEquals("a", order.next(listOf("a"), wrapAround = true))
    }

    @Test
    fun previousGoesBackThroughThePlayedSongsAndForwardAgainOnTheSameOrder() {
        val order = on()
        val a = order.next(ids, false)
        val b = order.next(ids, false)
        val c = order.next(ids, false)
        assertEquals(b, order.previous())
        assertEquals(a, order.previous())
        assertEquals("4", order.previous())
        // Start of the history
        assertNull(order.previous())
        assertEquals("4", order.currentId)
        assertEquals(a, order.next(ids, false))
        assertEquals(b, order.next(ids, false))
        assertEquals(c, order.next(ids, false))
    }

    @Test
    fun switchingOffDropsTheOrder() {
        val order = on()
        order.setEnabled(false, ids, "4")
        assertFalse(order.enabled)
        assertTrue(order.snapshot().isEmpty())
        assertNull(order.next(ids, true))
    }

    @Test
    fun switchingOnAgainStartsFromTheCurrentSong() {
        val order = on()
        order.next(ids, false)
        order.setEnabled(false, ids, "7")
        order.setEnabled(true, ids, "7")
        assertEquals("7", order.currentId)
    }

    @Test
    fun queueChangeKeepsTheCurrentSongAndThePlayedPart() {
        val order = on()
        val a = order.next(ids, false)!!
        val b = order.next(ids, false)!!
        val before = order.snapshot()
        val newIds = ids + listOf("11", "12")
        order.sync(newIds, b)
        assertEquals(b, order.currentId)
        val after = order.snapshot()
        // history unchanged, the new songs only in the part that is not played yet
        assertEquals(before.subList(0, 3), after.subList(0, 3))
        assertEquals(listOf("4", a, b), after.subList(0, 3))
        assertEquals(newIds.toSet(), after.toSet())
        assertEquals(newIds.size, after.size)
    }

    @Test
    fun removedSongsLeaveTheOrderAndTheCurrentOneStays() {
        val order = on()
        order.next(ids, false)
        val current = order.next(ids, false)!!
        val remaining = ids.filter { it == current || it !in listOf("1", "2", "3") }
        order.sync(remaining, current)
        assertEquals(current, order.currentId)
        assertEquals(remaining.toSet(), order.snapshot().toSet())
    }

    @Test
    fun replacedQueueWithTheSameCurrentIdDoesNotJump() {
        val order = on()
        order.next(ids, false)
        val current = order.currentId!!
        // A rescan: other songs, the playing one is still there
        val newIds = listOf("20", "21", current, "22")
        order.sync(newIds, current)
        assertEquals(current, order.currentId)
        assertEquals(newIds.toSet(), order.snapshot().toSet())
        assertEquals(current, order.snapshot()[order.snapshot().indexOf(current)])
    }

    @Test
    fun replacedQueueWithAnotherCurrentSongStartsANewOrderFromIt() {
        val order = on()
        order.sync(listOf("20", "21", "22"), "21")
        assertEquals("21", order.currentId)
        assertEquals("21", order.snapshot().first())
        assertEquals(setOf("20", "21", "22"), order.snapshot().toSet())
    }

    @Test
    fun syncOnAnOffOrderDoesNothing() {
        val order = ShuffleOrder(Random(1))
        order.sync(ids, "1")
        assertTrue(order.snapshot().isEmpty())
    }

    @Test
    fun focusOnAFutureSongPutsItNextAndKeepsEveryoneElse() {
        val order = on()
        val target = order.snapshot().last()
        order.focus(target)
        assertEquals(target, order.currentId)
        assertEquals(ids.toSet(), order.snapshot().toSet())
        assertEquals(ids.size, order.snapshot().size)
        // The song after it is a not yet played one
        val next = order.next(ids, false)
        assertTrue(next != null && next != "4" && next != target)
    }

    @Test
    fun focusOnAPlayedSongStepsBack() {
        val order = on()
        val a = order.next(ids, false)!!
        order.next(ids, false)
        order.focus(a)
        assertEquals(a, order.currentId)
    }

    @Test
    fun skippingEverySongOnceCoversAllOfThem() {
        val order = on(7, "1")
        val seen = mutableListOf("1")
        repeat(ids.size - 1) { seen.add(order.next(ids, false)!!) }
        assertEquals(ids.toSet(), seen.toSet())
    }

    @Test
    fun emptyQueue() {
        val order = ShuffleOrder(Random(1))
        order.setEnabled(true, emptyList(), null)
        assertNull(order.currentId)
        assertNull(order.next(emptyList(), true))
    }

    @Test
    fun storedSettingDefaultsToOff() {
        assertFalse(ShuffleSetting.fromStored(null))
        assertTrue(ShuffleSetting.fromStored(true))
        assertFalse(ShuffleSetting.fromStored(false))
    }
}
