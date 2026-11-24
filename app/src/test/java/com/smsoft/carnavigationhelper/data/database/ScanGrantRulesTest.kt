package com.smsoft.carnavigationhelper.data.database

import com.smsoft.carnavigationhelper.data.database.repository.ScanRules
import com.smsoft.carnavigationhelper.data.database.repository.ScanState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

class ScanGrantRulesTest {
    private val old = "content://auth/tree/old"
    private val new = "content://auth/tree/new"

    @Test
    fun releasesOldFolderOnceNoSongUsesIt() {
        val songs = listOf("$new/document/new%3Aa.mp3")
        assertEquals(setOf(old), ScanRules.releasable(setOf(old), new, songs))
    }

    @Test
    fun keepsGrantWhileOldRowsRemain() {
        val songs = listOf("$old/document/old%3Aa.mp3")
        assertEquals(emptySet<String>(), ScanRules.releasable(setOf(old), new, songs))
    }

    @Test
    fun keepsGrantWhenScanFoundNothing() {
        assertEquals(emptySet<String>(), ScanRules.releasable(setOf(old), new, emptyList()))
    }

    @Test
    fun neverReleasesCurrentFolder() {
        val songs = listOf("$new/document/new%3Aa.mp3")
        assertEquals(emptySet<String>(), ScanRules.releasable(setOf(new), new, songs))
    }

    @Test
    fun stoppedClearsRunning() {
        assertFalse(ScanRules.stopped(ScanState(running = true)).running)
    }
}
