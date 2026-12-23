package com.smsoft.carnavigationhelper.ui.screen.player

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SessionUpdateRangesTest {
    @Test
    fun aThousandIndicesInFewRunsAreFewRanges() {
        // The playing song (300) is never in the list, so it splits a run
        val indices = ((2000 downTo 1801) + (900 downTo 501) + (400 downTo 1)).filter { it != 300 }
        val ranges = SessionUpdate.ranges(indices)
        assertEquals(listOf(1801 to 2001, 501 to 901, 301 to 401, 1 to 300), ranges)
        assertTrue(ranges.none { 300 in it.first until it.second })
    }

    @Test
    fun descendingAndEveryIndexIsCoveredOnce() {
        val indices = listOf(50, 49, 48, 30, 10, 9)
        val ranges = SessionUpdate.ranges(indices)
        assertEquals(listOf(48 to 51, 30 to 31, 9 to 11), ranges)
        assertEquals(indices.sorted(), ranges.flatMap { it.first until it.second }.sorted())
    }

    @Test
    fun emptyAndSingle() {
        assertEquals(emptyList<Pair<Int, Int>>(), SessionUpdate.ranges(emptyList()))
        assertEquals(listOf(4 to 5), SessionUpdate.ranges(listOf(4)))
    }

    @Test
    fun removingRangesInTheGivenOrderKeepsTheIndicesValid() {
        val list = (0..99).toMutableList()
        val indices = (80 downTo 70) + (40 downTo 40) + (5 downTo 2)
        SessionUpdate.ranges(indices).forEach { (from, to) -> list.subList(from, to).clear() }
        assertEquals((0..99).filter { it !in indices }, list)
    }
}
