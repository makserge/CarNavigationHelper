package com.smsoft.carnavigationhelper.data.sync

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

// Rules added for the fixes of the Android fast-sync review (M3, M7)
class SyncFastSyncRulesTest {
    private val mb = 1024L * 1024

    @Test
    fun aBigFileOnTheSameVolumeNeedsItsSizeTwiceMinusWhatTheDownloadAlreadyHolds() {
        assertEquals(2000 * mb, SyncRules.reserveBytes(1000 * mb, large = true, tmpSharesVolume = true, resumedBytes = 0))
        assertEquals(1600 * mb, SyncRules.reserveBytes(1000 * mb, large = true, tmpSharesVolume = true, resumedBytes = 400 * mb))
        // Complete part, only the copy is left: the size once
        assertEquals(1000 * mb, SyncRules.reserveBytes(1000 * mb, large = true, tmpSharesVolume = true, resumedBytes = 1000 * mb))
        // Nonsense input stays inside the bounds
        assertEquals(1000 * mb, SyncRules.reserveBytes(1000 * mb, large = true, tmpSharesVolume = true, resumedBytes = 5000 * mb))
        assertEquals(2000 * mb, SyncRules.reserveBytes(1000 * mb, large = true, tmpSharesVolume = true, resumedBytes = -5))
    }

    @Test
    fun smallFilesAndFilesWhosePartLivesOnAnotherVolumeNeedTheirSizeOnce() {
        assertEquals(5 * mb, SyncRules.reserveBytes(5 * mb, large = false, tmpSharesVolume = true, resumedBytes = 0))
        assertEquals(1000 * mb, SyncRules.reserveBytes(1000 * mb, large = true, tmpSharesVolume = false, resumedBytes = 0))
        assertEquals(0L, SyncRules.reserveBytes(-1, large = false, tmpSharesVolume = true, resumedBytes = 0))
    }

    @Test
    fun theAppFolderSharesTheStorageOfThePrimaryVolumeButNotOfACard() {
        assertTrue(SyncRules.tmpSharesVolume("primary"))
        // Not known: the safe answer
        assertTrue(SyncRules.tmpSharesVolume(""))
        assertFalse(SyncRules.tmpSharesVolume("1A2B-3C4D"))
    }

    @Test
    fun theFullDiskCaseIsRefusedAtAdmissionNotAfterTheDownload() {
        // 1.2 GB file, 1.5 GB free with the 300 MB reserve: the old check (size once) admitted it, the real peak is 2.4 GB
        val reserve = 300 * mb
        val free = 1500 * mb
        val size = 1200 * mb
        assertTrue(SyncRules.hasRoom(free, SyncRules.reserveBytes(size, large = false, tmpSharesVolume = true, resumedBytes = 0), reserve))
        assertFalse(SyncRules.hasRoom(free, SyncRules.reserveBytes(size, large = true, tmpSharesVolume = true, resumedBytes = 0), reserve))
    }

    @Test
    fun theProbeRuleIsTheTransferPackagesRule() {
        assertFalse(SyncRules.shouldProbe(150 * mb, metered = false, restricted = false))
        assertTrue(SyncRules.shouldProbe(500 * mb, metered = false, restricted = false))
        assertFalse(SyncRules.shouldProbe(500 * mb, metered = true, restricted = false))
    }
}
