package com.smsoft.carnavigationhelper.data.maps

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

// The install lane: one region at a time, the others wait in a persistent first-in-first-out queue
class RegionQueueTest {
    private fun e(id: String, mobile: Boolean = false, owner: Boolean = true) = QueueEntry(id, mobile, owner)
    private fun ids(q: List<QueueEntry>) = q.map { it.id }

    private fun queueOf(vararg id: String): List<QueueEntry> = id.fold(emptyList()) { q, i -> RegionQueue.request(q, e(i)) }

    @Test
    fun requestsKeepTheirOrderAndNewOnesGoToTheEnd() {
        val q = queueOf("aa", "bb", "cc")
        assertEquals(listOf("aa", "bb", "cc"), ids(q))
        assertEquals(listOf("aa", "bb", "cc", "dd"), ids(RegionQueue.request(q, e("dd"))))
    }

    @Test
    fun aRegionIsQueuedOnlyOnceAndKeepsItsPlace() {
        val q = queueOf("aa", "bb", "cc")
        // The same region asked again (resume, periodic check, a second tap): same place, new network rule
        val again = RegionQueue.request(q, e("aa", mobile = true))
        assertEquals(listOf("aa", "bb", "cc"), ids(again))
        assertEquals(true, again.first().mobile)
        assertEquals(listOf("aa", "bb", "cc"), ids(RegionQueue.request(again, e("bb"))))
    }

    @Test
    fun laneStartsTheFirstOnlyWhenNothingIsActive() {
        val q = queueOf("aa", "bb")
        assertEquals("aa", RegionQueue.plan(q, emptySet(), emptySet()).start?.id)
        assertNull(RegionQueue.plan(q, setOf("aa"), emptySet()).start)
        assertNull(RegionQueue.plan(emptyList(), emptySet(), emptySet()).start)
    }

    @Test
    fun finishedRunningRegionStartsTheNext() {
        var q = queueOf("aa", "bb", "cc")
        q = RegionQueue.remove(q, "aa")
        assertEquals("bb", RegionQueue.plan(q, emptySet(), emptySet()).start?.id)
    }

    @Test
    fun cancelOfARunningRegionStartsTheNextAndCancelOfAQueuedOneOnlyRemovesIt() {
        val q = queueOf("aa", "bb", "cc")
        val queuedCancelled = RegionQueue.remove(q, "bb")
        assertEquals(listOf("aa", "cc"), ids(queuedCancelled))
        // The running one is still the running one
        assertNull(RegionQueue.plan(queuedCancelled, setOf("aa"), emptySet()).start)
        val runningCancelled = RegionQueue.remove(q, "aa")
        assertEquals("bb", RegionQueue.plan(runningCancelled, emptySet(), emptySet()).start?.id)
        // A cancel of something that is not queued changes nothing
        assertEquals(q, RegionQueue.remove(q, "zzz"))
    }

    @Test
    fun failureMovesOnAndTheFailedRegionGoesToTheEnd() {
        val q = RegionQueue.rotate(queueOf("aa", "bb", "cc"), "aa")
        assertEquals(listOf("bb", "cc", "aa"), ids(q))
        assertEquals("bb", RegionQueue.plan(q, emptySet(), emptySet()).start?.id)
        assertEquals(queueOf("aa"), RegionQueue.rotate(queueOf("aa"), "aa"))
        // A failure for good just leaves the queue
        assertEquals(listOf("bb", "cc"), ids(RegionQueue.remove(queueOf("aa", "bb", "cc"), "aa")))
    }

    @Test
    fun aRegionInItsRetryBackoffDoesNotHoldTheLaneWhileOthersWait() {
        val q = queueOf("aa", "bb", "cc")
        val plan = RegionQueue.plan(q, active = setOf("aa"), backoff = setOf("aa"))
        assertEquals("bb", plan.start?.id)
        assertEquals(listOf("aa"), plan.demote)
        // Alone in the queue it keeps its backoff
        val alone = RegionQueue.plan(queueOf("aa"), setOf("aa"), setOf("aa"))
        assertNull(alone.start)
        // A running region is never demoted
        assertNull(RegionQueue.plan(q, setOf("aa"), emptySet()).start)
        assertNull(RegionQueue.plan(q, setOf("aa", "bb"), setOf("aa")).start)
    }

    @Test
    fun restartRestoresTheQueueAndContinuesWithTheFirst() {
        val q = listOf(e("aa", mobile = true), e("bb", owner = false), e("cc"))
        val restored = RegionQueue.decode(RegionQueue.encode(q))
        assertEquals(q, restored)
        // After the restart nothing is active: the first region goes on
        assertEquals("aa", RegionQueue.plan(restored, emptySet(), emptySet()).start?.id)
        // Broken or duplicate entries are dropped
        assertEquals(listOf("aa"), ids(RegionQueue.decode("aa|0|1;aa|1|1;B!|0|0;xx|9")))
        assertEquals(emptyList<QueueEntry>(), RegionQueue.decode(null))
        assertEquals(emptyList<QueueEntry>(), RegionQueue.decode(""))
    }

    @Test
    fun aResumedRegionKeepsItsPlaceAfterTheRestart() {
        val restored = RegionQueue.decode(RegionQueue.encode(queueOf("aa", "bb", "cc")))
        // The periodic check or the resume asks for a again and for a new region
        var q = RegionQueue.request(restored, e("aa"))
        q = RegionQueue.request(q, e("dd"))
        assertEquals(listOf("aa", "bb", "cc", "dd"), ids(q))
    }

    @Test
    fun twentyRegionsRunOneAfterAnother() {
        var q = (1..20).map { e("r$it") }
        val order = ArrayList<String>()
        while (true) {
            val next = RegionQueue.plan(q, emptySet(), emptySet()).start ?: break
            order.add(next.id)
            q = RegionQueue.remove(q, next.id)
        }
        assertEquals((1..20).map { "r$it" }, order)
    }

    @Test
    fun positionsCountTheWaitingRegionsBehindTheRunningOne() {
        val q = queueOf("aa", "bb", "cc")
        assertEquals(mapOf("bb" to 1, "cc" to 2), RegionQueue.positions(q, setOf("aa")))
        // Nothing runs yet (the first has no work): all wait, the first is next
        assertEquals(mapOf("aa" to 1, "bb" to 2, "cc" to 3), RegionQueue.positions(q, emptySet()))
    }

    @Test
    fun onlyServerErrorsAreHandedOver() {
        assertEquals(true, RegionQueue.handsOver(RegionDownloadError.Http(503)))
        assertEquals(false, RegionQueue.handsOver(RegionDownloadError.Network))
    }

    @Test
    fun queuedRegionShowsItsPositionWithoutProgress() {
        val s = RegionDlRules.merge(RegionDlState.Idle, WorkPhase.NONE, false, 1000, partBytes = 400, queuePosition = 2)
        assertEquals(RegionDlState.Waiting(true, bytesDone = 400, totalBytes = 1000, queuePosition = 2), s)
        // The running region shows its progress whatever the queue says
        assertEquals(
            RegionDlState.Downloading(400, 1000),
            RegionDlRules.merge(RegionDlState.Idle, WorkPhase.RUNNING, false, 1000, partBytes = 400, queuePosition = 0),
        )
    }

    @Test
    fun queuedRegionIsReportedAsQueuedWithItsPosition() {
        val pack = RegionPack(
            "aa", "A", listOf(RegionFile(RegionFileKind.MAP, "a.pmtiles", "a.pmtiles", 100, "aa".repeat(64))),
            version = "v1", source = RegionSource.HOME_ASSISTANT, install = true,
        )
        val r = ReportState.of("aa", pack, emptySet(), null, RegionDlState.Waiting(true, queuePosition = 3), null, waitingMessage = "Queued until Wi-Fi")
        assertEquals(ReportState.QUEUED, r.state)
        assertEquals(0, r.progress)
        assertEquals("Queued (position 3)", r.message)
    }

    @Test
    fun queueFollowsTheOwnersInstallOrderThenTheManualFifo() {
        var q = emptyList<QueueEntry>()
        q = RegionQueue.request(q, e("manual1", owner = false))
        q = RegionQueue.request(q, QueueEntry("ownerc", false, true, 3))
        q = RegionQueue.request(q, QueueEntry("ownera", false, true, 1))
        q = RegionQueue.request(q, e("manual2", owner = false))
        q = RegionQueue.request(q, QueueEntry("ownerb", false, true, 2))
        assertEquals(listOf("ownera", "ownerb", "ownerc", "manual1", "manual2"), ids(q))
        // Asking again keeps the place, also with another order
        assertEquals(ids(q), ids(RegionQueue.request(q, QueueEntry("ownerc", true, true, 1))))
        // Order survives the restart
        assertEquals(q, RegionQueue.decode(RegionQueue.encode(q)))
    }
}
