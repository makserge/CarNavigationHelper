package com.smsoft.carnavigationhelper.data.maps

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class RegionDownloadRulesTest {
    private val pack = RegionPack(
        "r", "R",
        listOf(
            RegionFile(RegionFileKind.MAP, "r.pmtiles", "r.pmtiles", 600, "aa"),
            RegionFile(RegionFileKind.ROUTING, "r.tar", "r.tar", 300, "bb"),
            RegionFile(RegionFileKind.PLACES, "r.sqlite", "r.sqlite", 100, "cc"),
        ),
    )

    // Network decision

    @Test
    fun `wifi only unless mobile data is allowed`() {
        assertEquals(NetworkRequirement.UNMETERED, RegionDlRules.requirement(mobileDataAllowed = false))
        assertEquals(NetworkRequirement.ANY, RegionDlRules.requirement(mobileDataAllowed = true))
        // Owner-requested regions: with the mobile setting a validated network that is not roaming (hotspot case)
        assertEquals(NetworkRequirement.UNMETERED, RegionDlRules.ownerRequirement(mobileDataAllowed = false))
        assertEquals(NetworkRequirement.NOT_ROAMING, RegionDlRules.ownerRequirement(mobileDataAllowed = true))
    }

    // Error classification

    @Test
    fun `network and server errors are retried`() {
        assertTrue(RegionDlRules.isRetryable(RegionDownloadError.Network))
        assertTrue(RegionDlRules.isRetryable(RegionDownloadError.Http(500)))
        assertTrue(RegionDlRules.isRetryable(RegionDownloadError.Http(503)))
        assertTrue(RegionDlRules.isRetryable(RegionDownloadError.Http(429)))
        assertTrue(RegionDlRules.isRetryable(RegionDownloadError.Http(408)))
    }

    @Test
    fun `checksum size space and client errors are not retried`() {
        assertFalse(RegionDlRules.isRetryable(RegionDownloadError.HashMismatch))
        assertFalse(RegionDlRules.isRetryable(RegionDownloadError.SizeMismatch))
        assertFalse(RegionDlRules.isRetryable(RegionDownloadError.NotEnoughSpace(10)))
        assertFalse(RegionDlRules.isRetryable(RegionDownloadError.InvalidServerUrl))
        assertFalse(RegionDlRules.isRetryable(RegionDownloadError.Storage))
        assertFalse(RegionDlRules.isRetryable(RegionDownloadError.Http(404)))
        assertFalse(RegionDlRules.isRetryable(RegionDownloadError.Http(403)))
    }

    @Test
    fun `retry stops after the maximum attempts`() {
        assertEquals(RetryDecision.RETRY, RegionDlRules.decide(RegionDownloadError.Network, 0))
        assertEquals(
            RetryDecision.RETRY,
            RegionDlRules.decide(RegionDownloadError.Network, RegionDlRules.MAX_ATTEMPTS - 2),
        )
        assertEquals(
            RetryDecision.FAIL,
            RegionDlRules.decide(RegionDownloadError.Network, RegionDlRules.MAX_ATTEMPTS - 1),
        )
        assertEquals(RetryDecision.FAIL, RegionDlRules.decide(RegionDownloadError.HashMismatch, 0))
    }

    // State transitions

    @Test
    fun `progress verifying and done`() {
        var state: RegionDlState = RegionDlState.Idle
        state = RegionDlRules.reduce(state, PackDownloadState.Progress(250, 1000, RegionFileKind.MAP))
        assertEquals(RegionDlState.Downloading(250, 1000), state)
        state = RegionDlRules.reduce(state, PackDownloadState.Verifying(RegionFileKind.MAP))
        assertEquals(RegionDlState.Downloading(250, 1000, verifying = true), state)
        state = RegionDlRules.reduce(state, PackDownloadState.Done)
        assertEquals(RegionDlState.Complete, state)
    }

    @Test
    fun `failure carries the error`() {
        val state = RegionDlRules.reduce(
            RegionDlState.Downloading(1, 2),
            PackDownloadState.Failed(RegionFileKind.ROUTING, RegionDownloadError.HashMismatch),
        )
        assertEquals(RegionDlState.Failed(RegionDownloadError.HashMismatch), state)
    }

    @Test
    fun `progress across files keeps rising and ends at the total`() {
        // The pack downloader reports bytes of the whole pack: installed files first, then the file in progress
        val events = listOf(
            PackDownloadState.Progress(300, 1000, RegionFileKind.MAP),
            PackDownloadState.Progress(600, 1000, RegionFileKind.MAP),
            PackDownloadState.Progress(750, 1000, RegionFileKind.ROUTING),
            PackDownloadState.Progress(900, 1000, RegionFileKind.ROUTING),
            PackDownloadState.Progress(1000, 1000, RegionFileKind.PLACES),
        )
        var state: RegionDlState = RegionDlState.Idle
        var last = -1
        for (event in events) {
            state = RegionDlRules.reduce(state, event)
            val percent = RegionDlRules.percent(state as RegionDlState.Downloading)
            assertTrue(percent >= last)
            last = percent
        }
        assertEquals(100, last)
        assertEquals(30, RegionDlRules.percent(RegionDlState.Downloading(300, 1000)))
    }

    @Test
    fun `percent is safe for an empty or overshooting total`() {
        assertEquals(0, RegionDlRules.percent(RegionDlState.Downloading(5, 0)))
        assertEquals(100, RegionDlRules.percent(RegionDlState.Downloading(2000, 1000)))
    }

    // Cancel

    @Test
    fun `cancel returns a running or waiting download to idle and keeps results`() {
        assertEquals(RegionDlState.Idle, RegionDlRules.cancelled(RegionDlState.Downloading(1, 2)))
        assertEquals(RegionDlState.Idle, RegionDlRules.cancelled(RegionDlState.Waiting(true)))
        assertEquals(RegionDlState.Complete, RegionDlRules.cancelled(RegionDlState.Complete))
        val failed = RegionDlState.Failed(RegionDownloadError.Network)
        assertEquals(failed, RegionDlRules.cancelled(failed))
    }

    @Test
    fun `holder keeps state per region and survives a new observer`() {
        val holder = RegionDownloadHolder()
        holder.onEvent("a", PackDownloadState.Progress(10, 100, RegionFileKind.MAP))
        holder.onEvent("b", PackDownloadState.Done)
        // Another screen instance reads the same flow
        assertEquals(RegionDlState.Downloading(10, 100), holder.states.value["a"])
        assertEquals(RegionDlState.Complete, holder.state("b"))
        assertEquals(RegionDlState.Idle, holder.state("zz"))
        holder.onCancelled("a")
        assertEquals(RegionDlState.Idle, holder.state("a"))
        holder.clear("b")
        assertFalse(holder.states.value.containsKey("b"))
    }

    // What the screen shows

    @Test
    fun `queued work shows waiting for wifi or network`() {
        assertEquals(
            RegionDlState.Waiting(needsUnmetered = true),
            RegionDlRules.merge(RegionDlState.Idle, WorkPhase.QUEUED, mobileDataAllowed = false, totalBytes = 10),
        )
        assertEquals(
            RegionDlState.Waiting(needsUnmetered = false),
            RegionDlRules.merge(RegionDlState.Idle, WorkPhase.QUEUED, mobileDataAllowed = true, totalBytes = 10),
        )
    }

    @Test
    fun `running work without holder state after a restart shows downloading`() {
        assertEquals(
            RegionDlState.Downloading(0, 10),
            RegionDlRules.merge(RegionDlState.Idle, WorkPhase.RUNNING, false, 10),
        )
        val live = RegionDlState.Downloading(4, 10)
        assertEquals(live, RegionDlRules.merge(live, WorkPhase.RUNNING, false, 10))
    }

    @Test
    fun `state of a job that is gone does not stay`() {
        assertEquals(
            RegionDlState.Idle,
            RegionDlRules.merge(RegionDlState.Downloading(4, 10), WorkPhase.NONE, false, 10),
        )
        assertEquals(RegionDlState.Idle, RegionDlRules.merge(RegionDlState.Waiting(true), WorkPhase.NONE, false, 10))
        val failed = RegionDlState.Failed(RegionDownloadError.SizeMismatch)
        assertEquals(failed, RegionDlRules.merge(failed, WorkPhase.NONE, false, 10))
    }

    @Test
    fun `only downloading and waiting count as active`() {
        assertTrue(RegionDlRules.isActive(RegionDlState.Downloading(0, 1)))
        assertTrue(RegionDlRules.isActive(RegionDlState.Waiting(false)))
        assertFalse(RegionDlRules.isActive(RegionDlState.Idle))
        assertFalse(RegionDlRules.isActive(RegionDlState.Complete))
        assertFalse(RegionDlRules.isActive(RegionDlState.Failed(RegionDownloadError.Network)))
    }

    // Resume: partial files count as already downloaded, installed files are not fetched again

    @Test
    fun `resume counts partial and installed files`() {
        val root = Files.createTempDirectory("dl-rules").toFile()
        try {
            val dirs: KindDirs = { File(root, it.dirName).also { d -> d.mkdirs() } }
            assertEquals(1000L, RegionPackDownloader.remainingBytes(pack, dirs))
            File(dirs(RegionFileKind.MAP), "r.pmtiles").writeBytes(ByteArray(600))
            File(dirs(RegionFileKind.ROUTING), "r.tar" + RegionStore.PART_EXTENSION).writeBytes(ByteArray(120))
            assertEquals(180L + 100L, RegionPackDownloader.remainingBytes(pack, dirs))
        } finally {
            root.deleteRecursively()
        }
    }

    // Throttle

    @Test
    fun `throttle lets one update through per interval`() {
        val throttle = UpdateThrottle(1000)
        assertTrue(throttle.allow(0))
        assertFalse(throttle.allow(500))
        assertTrue(throttle.allow(1000))
        assertTrue(throttle.allow(1100, force = true))
        assertFalse(throttle.allow(1500))
    }
}
