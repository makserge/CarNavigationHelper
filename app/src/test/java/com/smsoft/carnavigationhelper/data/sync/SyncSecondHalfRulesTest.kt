package com.smsoft.carnavigationhelper.data.sync

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SyncSecondHalfRulesTest {

    private fun file(name: String) = RemoteFile(name, 1, 0)

    @Test
    fun unreadableSpaceIsNotUsable() {
        assertNull(SyncRules.usableSpace(null, 100))
        assertNull(SyncRules.usableSpace(100, null))
        assertNull(SyncRules.usableSpace(0, 0))
        assertNull(SyncRules.usableSpace(100, -1))
        assertEquals(100L to 40L, SyncRules.usableSpace(100, 40))
    }

    @Test
    fun reserveMustStayFree() {
        assertTrue(SyncRules.hasRoom(free = 1000, bytes = 600, reserve = 400))
        assertFalse(SyncRules.hasRoom(free = 1000, bytes = 601, reserve = 400))
    }

    @Test
    fun everyInterruptedFileGoesLastLeastInterruptedFirst() {
        val missing = listOf(file("a"), file("b"), file("c"), file("d"), file("e"))
        val order = SyncRules.copyOrder(missing, mapOf("a" to 3, "c" to 1, "d" to 1)).map { it.name }
        assertEquals(listOf("b", "e", "c", "d", "a"), order)
    }

    @Test
    fun twoInterruptedFilesDoNotTakeTurnsAndBlockOlderOnes() {
        val missing = listOf(file("A"), file("B"), file("old"))
        // A and B were each cut once: the older file that was never cut is reached first
        val order = SyncRules.copyOrder(missing, mapOf("A" to 1, "B" to 1)).map { it.name }
        assertEquals("old", order.first())
    }

    @Test
    fun legacySingleNameCountsAsOneAndGoneNamesAreDropped() {
        val remote = listOf(file("x"), file("y"))
        assertEquals(mapOf("x" to 1, "y" to 2), SyncRules.interruptedCounts(mapOf("y" to 2), "x", remote))
        // The stored count of the same name wins over the legacy one
        assertEquals(mapOf("x" to 4), SyncRules.interruptedCounts(mapOf("x" to 4), "x", remote))
        assertTrue(SyncRules.interruptedCounts(mapOf("gone" to 2), "gone2", remote).isEmpty())
    }

    @Test
    fun bookkeepingWithoutCountsStillReads() {
        val json = kotlinx.serialization.json.Json { ignoreUnknownKeys = true }
        val read = json.decodeFromString(SyncBookkeeping.serializer(), """{"interrupted":"x.mp3"}""")
        assertEquals("x.mp3", read.interrupted)
        assertTrue(read.interruptedCounts.isEmpty())
        val withCounts = json.decodeFromString(
            SyncBookkeeping.serializer(), """{"interruptedCounts":{"a.mp3":2}}"""
        )
        assertEquals(mapOf("a.mp3" to 2), withCounts.interruptedCounts)
    }

    @Test
    fun foldersToTryAreAncestorsDeepestFirstAndNeverTheRoot() {
        val dirs = SyncRules.foldersToTry(listOf("Album/CD 1/01.mp3", "Single/a.mp3", "top.mp3"))
        assertEquals(listOf("Album/CD 1", "Album", "Single"), dirs)
        assertTrue(SyncRules.foldersToTry(listOf("top.mp3")).isEmpty())
    }
}
