package com.smsoft.carnavigationhelper.data.maps

import org.junit.Assert.assertEquals
import org.junit.Test

// A cancel is final: nothing of the resume logic (app start, network, periodic check, retry queue) may start the
// region again until the owner's request changes
class RegionCancelTest {
    private val sha = "a".repeat(64)
    private val now = 1_000_000_000L

    private fun pack(rev: String, install: Boolean = true, id: String = "bayern") = RegionPack(
        id, "Name $id",
        listOf(RegionFile(RegionFileKind.MAP, "$id.pmtiles", "$id.pmtiles", 100, sha)),
        version = "v2", source = RegionSource.HOME_ASSISTANT, install = install, installRevision = rev,
    )

    private fun facts(
        p: RegionPack,
        declined: String? = null,
        work: Boolean = false,
        backoff: Boolean = false,
        owner: Boolean = true,
        retry: RetryState? = null,
    ) = RegionFacts(p, null, emptySet(), null, work, retry, false, declinedKey = declined, inBackoff = backoff, ownerWork = owner)

    private fun decide(f: RegionFacts) = HaAutoInstallPolicy.decide(f, now)

    @Test
    fun cancelWhileDownloadingStopsTheWorkAndThenStaysCancelled() {
        val p = pack("R1")
        val key = RequestRevision.key(p)
        // The cancel marked the request but the work is still there: it is stopped
        assertEquals(AutoAction.CancelWork, decide(facts(p, declined = key, work = true)))
        // Stopped: nothing starts it
        assertEquals(AutoAction.Declined, decide(facts(p, declined = key)))
    }

    @Test
    fun cancelWhileWaitingForNetworkOrBackoffIsNotResumed() {
        val p = pack("R1")
        val key = RequestRevision.key(p)
        // A queued retry in its backoff must be cancelled, not queued again by the resume logic
        assertEquals(AutoAction.CancelWork, decide(facts(p, declined = key, work = true, backoff = true)))
        // Without the cancel mark the same queued retry is resumed
        assertEquals(AutoAction.Resume, decide(facts(p, work = true, backoff = true)))
    }

    @Test
    fun cancelThenAppRestartDoesNotInstallAgain() {
        // After a restart the work is gone, the mark is stored: every check says declined (also with an old failure record)
        val p = pack("R1")
        val key = RequestRevision.key(p)
        val old = RetryState(RequestRevision.retryKey(p), 2, now - 10, "x")
        repeat(3) { assertEquals(AutoAction.Declined, decide(facts(p, declined = key, retry = old))) }
    }

    @Test
    fun cancelThenPeriodicCheckDoesNotInstallAgain() {
        val p = pack("R1")
        val key = RequestRevision.key(p)
        val plan = HaAutoInstallPolicy.plan(listOf(facts(p, declined = key), facts(pack("R9", id = "hessen"))), now)
        assertEquals(AutoAction.Declined, plan["bayern"])
        // Another region of the queue is not touched by the cancel
        assertEquals(AutoAction.Install, plan["hessen"])
    }

    @Test
    fun cancelThenNewInstallRequestWorksAgain() {
        val key = RequestRevision.key(pack("R1"))
        assertEquals(AutoAction.Install, decide(facts(pack("R2"), declined = key)))
        // A running work of the old request does not block the new one being judged: it is just left alone
        assertEquals(AutoAction.Nothing, decide(facts(pack("R2"), declined = key, work = true)))
    }

    @Test
    fun withdrawnRequestStopsOwnerWorkButNotTheUsersOwnDownload() {
        val off = pack("R1", install = false)
        assertEquals(AutoAction.CancelWork, decide(facts(off, work = true, owner = true)))
        assertEquals(AutoAction.Nothing, decide(facts(off, work = true, owner = false)))
        assertEquals(AutoAction.Nothing, decide(facts(off, work = false)))
    }

    @Test
    fun aFailureBackoffDoesNotReviveACancelledRequest() {
        val p = pack("R1")
        val key = RequestRevision.key(p)
        val wait = RetryState(RequestRevision.retryKey(p), 1, now, "x")
        assertEquals(AutoAction.Declined, decide(facts(p, declined = key, retry = wait)))
    }
}
