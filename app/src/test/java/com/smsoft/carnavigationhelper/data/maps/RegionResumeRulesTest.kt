package com.smsoft.carnavigationhelper.data.maps

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

// Resumable installs: which runs count as failed attempts, what a resume does with a partial file
class RegionResumeRulesTest {
    private val net = RegionDownloadError.Network
    private val sha = "b".repeat(64)
    private val mb = 1024L * 1024

    // ---- attempts ----

    @Test
    fun aRunThatMovedBytesOrFinishedAFileIsProgress() {
        assertTrue(RegionAttemptRules.progressed(100, 101, 0))
        assertTrue(RegionAttemptRules.progressed(100, 100, 1))
        assertFalse(RegionAttemptRules.progressed(100, 100, 0))
        assertFalse(RegionAttemptRules.progressed(100, 90, 0))
    }

    @Test
    fun progressNeverCountsAsAFailedAttemptAndResetsTheCounter() {
        for (before in 0..20) {
            assertEquals(RetryDecision.RETRY, RegionAttemptRules.decide(net, before, progressed = true, networkUp = true))
            assertEquals(0, RegionAttemptRules.attemptsAfter(before, net, progressed = true, networkUp = true))
        }
    }

    @Test
    fun runsWithoutProgressCountAndEventuallyFail() {
        assertTrue(RegionAttemptRules.countsAsFailure(net, false, true))
        var attempts = 0
        var rounds = 0
        while (RegionAttemptRules.decide(net, attempts, false, true) == RetryDecision.RETRY) {
            attempts = RegionAttemptRules.attemptsAfter(attempts, net, false, true)
            rounds++
        }
        assertEquals(RegionDlRules.MAX_ATTEMPTS, rounds + 1)
    }

    @Test
    fun noNetworkAtAllIsNotAFailure() {
        assertFalse(RegionAttemptRules.countsAsFailure(net, false, networkUp = false))
        assertEquals(RetryDecision.RETRY, RegionAttemptRules.decide(net, 50, false, networkUp = false))
        assertEquals(3, RegionAttemptRules.attemptsAfter(3, net, false, false))
        // A server error without a network check still counts
        assertTrue(RegionAttemptRules.countsAsFailure(RegionDownloadError.Http(503), false, false))
    }

    @Test
    fun nonRetryableErrorsFailEvenWithProgress() {
        assertEquals(RetryDecision.FAIL, RegionAttemptRules.decide(RegionDownloadError.HashMismatch, 0, true, true))
        assertEquals(RetryDecision.FAIL, RegionAttemptRules.decide(RegionDownloadError.Http(404), 0, true, true))
    }

    @Test
    fun aLostConnectionBypassesTheOwnerBackoffButServerErrorsDoNot() {
        assertFalse(RegionAttemptRules.recordsOwnerBackoff(net))
        assertTrue(RegionAttemptRules.recordsOwnerBackoff(RegionDownloadError.Http(500)))
        assertTrue(RegionAttemptRules.recordsOwnerBackoff(RegionDownloadError.HashMismatch))
        assertTrue(RegionAttemptRules.isInterruption(net))
    }

    @Test
    fun inProcessContinueOnlyAfterProgressWithNetworkAndWithinTheLimit() {
        assertTrue(RegionAttemptRules.continueInProcess(net, true, true, 0))
        assertFalse(RegionAttemptRules.continueInProcess(net, false, true, 0))
        assertFalse(RegionAttemptRules.continueInProcess(net, true, false, 0))
        assertFalse(RegionAttemptRules.continueInProcess(net, true, true, RegionAttemptRules.MAX_PASSES))
        assertFalse(RegionAttemptRules.continueInProcess(RegionDownloadError.Http(500), true, true, 0))
    }

    // ---- suspend detection ----

    @Test
    fun clockJumpWithoutMonotonicJumpMeansSuspend() {
        assertTrue(SuspendDetector.jumped(1_000, 1_000, 61_000, 2_000))
        assertFalse(SuspendDetector.jumped(1_000, 1_000, 2_050, 2_000))
        // The clock set back is not a suspend
        assertFalse(SuspendDetector.jumped(10_000, 1_000, 5_000, 2_000))
    }

    // ---- resume decision ----

    private fun meta(synced: Long? = null) = PartMeta(sha, 100 * mb, "\"e\"", null, synced)

    @Test
    fun missingMetaResumesBehindASafetyMarginOrRestartsSmallFiles() {
        assertEquals(ResumeDecision.Fresh, ResumeRules.decide(5 * mb, 100 * mb, null, sha))
        assertEquals(ResumeDecision.Resume(42 * mb, null), ResumeRules.decide(50 * mb, 100 * mb, null, sha))
        // As long as the whole file and no meta file: a preallocated (sparse) part of a parallel transfer that ended before its
        // first meta file was saved. Its bytes are zeros: started again (L3 of the fast-sync review)
        assertEquals(ResumeDecision.Fresh, ResumeRules.decide(100 * mb, 100 * mb, null, sha))
        // One byte short of the whole file: still the heuristic resume behind the margin
        assertEquals(ResumeDecision.Resume(92 * mb - 1, null), ResumeRules.decide(100 * mb - 1, 100 * mb, null, sha))
    }

    @Test
    fun aCatalogueEntryWhoseServerFileIsReallyShorterStopsRetryingAfterTheAttemptLimit() {
        // A short body is a lost connection (Network) that keeps the part for a resume. Without any progress the attempts
        // count, and the eighth one fails for good
        val network = RegionDownloadError.Network
        assertEquals(RetryDecision.RETRY, RegionAttemptRules.decide(network, RegionDlRules.MAX_ATTEMPTS - 2, progressed = false, networkUp = true))
        assertEquals(RetryDecision.FAIL, RegionAttemptRules.decide(network, RegionDlRules.MAX_ATTEMPTS - 1, progressed = false, networkUp = true))
    }

    @Test
    fun partLongerThanTheMetaSaysIsCutAtTheSyncedLength() {
        assertEquals(ResumeDecision.Resume(40 * mb, "\"e\""), ResumeRules.decide(50 * mb, 100 * mb, meta(40 * mb), sha))
        assertEquals(ResumeDecision.Resume(50 * mb, "\"e\""), ResumeRules.decide(50 * mb, 100 * mb, meta(null), sha))
        assertEquals(ResumeDecision.Fresh, ResumeRules.decide(50 * mb, 100 * mb, meta(0), sha))
        // Complete on the disk but only partly synced
        assertEquals(ResumeDecision.Resume(90 * mb, "\"e\""), ResumeRules.decide(100 * mb, 100 * mb, meta(90 * mb), sha))
        assertEquals(ResumeDecision.Complete, ResumeRules.decide(100 * mb, 100 * mb, meta(100 * mb), sha))
    }

    @Test
    fun partLongerThanTheCatalogueIsStartedAgain() {
        assertEquals(ResumeDecision.Fresh, ResumeRules.decide(101 * mb, 100 * mb, meta(), sha))
        assertEquals(ResumeDecision.Fresh, ResumeRules.decide(101 * mb, 100 * mb, null, sha))
    }

    @Test
    fun syncedLengthSurvivesTheMetaFile() {
        val m = meta(123)
        assertEquals(m, PartMeta.decode(m.encode()))
        assertEquals(null, PartMeta.decode(meta(null).encode())!!.synced)
    }

    // ---- what the screen shows ----

    @Test
    fun queuedPackWithBytesIsShownAsInterruptedWithItsProgress() {
        val s = RegionDlRules.merge(RegionDlState.Idle, WorkPhase.QUEUED, true, 1000, partBytes = 400)
        assertEquals(RegionDlState.Waiting(false, interrupted = true, bytesDone = 400, totalBytes = 1000), s)
        // Nothing here yet: plainly queued
        assertEquals(RegionDlState.Waiting(false), RegionDlRules.merge(RegionDlState.Idle, WorkPhase.QUEUED, true, 1000, 0))
    }

    @Test
    fun runningAfterRestartShowsBytesOnTheDiskNotZero() {
        assertEquals(
            RegionDlState.Downloading(400, 1000),
            RegionDlRules.merge(RegionDlState.Idle, WorkPhase.RUNNING, false, 1000, partBytes = 400),
        )
    }
}
