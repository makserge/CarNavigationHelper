package com.smsoft.carnavigationhelper.nav

import com.smsoft.carnavigationhelper.audio.PathReadiness
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PromptStartRuleTest {
    private val warm = AnnouncementPlan(AnnouncementRoute.MIX_ALONE, false, AnnouncementPlanner.LEAD_IN_MS, 0, waitForReady = false)
    private val cold = AnnouncementPlan(AnnouncementRoute.MIX_ALONE, false, AnnouncementPlanner.COLD_LEAD_IN_MS, 0, waitForReady = true)
    private val withMusic = AnnouncementPlan(AnnouncementRoute.MIX_WITH_MUSIC, false, 0, MusicDuck.DOWN_MS)

    private fun decide(
        plan: AnnouncementPlan,
        first: Boolean,
        own: Boolean = false,
        system: Boolean = false,
        keeperMs: Long? = null,
        sinceEnd: Long? = null,
        cut: Boolean = false,
    ) = PromptStartRule.decide(plan, first, own, system, keeperMs, sinceEnd, cut)

    @Test
    fun theFirstPromptOfABurstUsesThePlan() {
        assertEquals(PromptStartRule.Start(150, 0, false), decide(warm, true))
        assertEquals(PromptStartRule.Start(500, 0, true), decide(cold, true))
        assertEquals(PromptStartRule.Start(0, MusicDuck.DOWN_MS, false), decide(withMusic, true, own = true))
    }

    @Test
    fun anUrgentPromptThatReplacesAColdWaitingPromptWaitsForThePathToo() {
        // The keep-alive was started 100 ms ago for the cut prompt: not settled, nothing ended by itself
        val s = decide(cold, first = false, keeperMs = 100, sinceEnd = null, cut = true)
        assertTrue(s.waitForReady)
        assertEquals(AnnouncementPlanner.COLD_LEAD_IN_MS, s.leadMs)
        assertEquals(0, s.padMs)
        // Never lead 0 on a path that only just started
        assertTrue(s.leadMs > 0)
    }

    @Test
    fun theKeepAliveJustBeforeSettledStillCountsAsCold() {
        assertTrue(decide(cold, false, keeperMs = AudioPathPolicy.SETTLE_MS - 1, cut = true).waitForReady)
        assertFalse(decide(cold, false, keeperMs = AudioPathPolicy.SETTLE_MS, cut = true).waitForReady)
    }

    @Test
    fun aCutWithASettledPathGetsTheShortSafetyLead() {
        val s = decide(warm, false, keeperMs = 30_000, cut = true)
        assertEquals(PromptStartRule.Start(AnnouncementPlanner.LEAD_IN_MS, 0, false), s)
    }

    @Test
    fun aPromptThatFollowsOneEndedByItselfStartsAtOnce() {
        assertEquals(PromptStartRule.Start(0, 0, false), decide(cold, false, keeperMs = 2_000, sinceEnd = 5))
        // Even without a keep-alive: the path was in use a moment ago
        assertEquals(PromptStartRule.Start(0, 0, false), decide(cold, false, keeperMs = null, sinceEnd = 200))
    }

    @Test
    fun theSoundOfALongGoneEndDoesNotKeepThePathWarm() {
        val s = decide(cold, false, keeperMs = null, sinceEnd = PromptStartRule.RECENT_SOUND_MS)
        assertTrue(s.waitForReady)
        assertEquals(AnnouncementPlanner.COLD_LEAD_IN_MS, s.leadMs)
    }

    @Test
    fun aCutPromptDoesNotCountAsRecentSound() {
        // The previous prompt was cut 50 ms after it started, and nothing else runs
        val s = decide(cold, false, keeperMs = null, sinceEnd = 50, cut = true)
        assertTrue(s.waitForReady)
    }

    @Test
    fun ownMusicNeedsNothing() {
        assertEquals(PromptStartRule.Start(0, 0, false), decide(withMusic, false, own = true, keeperMs = null, cut = true))
        assertEquals(PromptStartRule.Start(0, 0, false), decide(cold, false, own = true, keeperMs = 10, cut = true))
    }

    @Test
    fun theSystemVoiceAfterACutUsesTheColdPrimerEvenOnAWarmPath() {
        val s = decide(warm, false, system = true, keeperMs = 30_000, cut = true)
        assertEquals(AnnouncementPlanner.COLD_LEAD_IN_MS, s.leadMs)
        assertFalse(s.waitForReady)
        // Without a cut it follows at once, as before
        assertEquals(0, decide(warm, false, system = true, keeperMs = 30_000).leadMs)
    }

    // ---- the wait itself ----

    private val bytesPerMs = 352.8

    private fun position(ms: Long) = (ms * bytesPerMs).toLong()

    @Test
    fun theWaitEndsReadyWhenThePositionAdvancedLongEnough() {
        val wait = ReadyWait(PathReadiness(bytesPerMs), beginMs = 1000)
        var outcome = ReadyWait.Outcome.WAIT
        var t = 1000L
        while (outcome == ReadyWait.Outcome.WAIT && t < 3000) {
            outcome = wait.poll(t, position(t - 1000))
            t += 10
        }
        assertEquals(ReadyWait.Outcome.READY, outcome)
        assertTrue("waited ${wait.waitedMs}", wait.waitedMs in AudioPathPolicy.READY_MIN_MS..(AudioPathPolicy.READY_MIN_MS + 30))
    }

    @Test
    fun aStalledPositionEndsWithTheTimeoutAndNeverEarlier() {
        val wait = ReadyWait(PathReadiness(bytesPerMs), beginMs = 0)
        var t = 0L
        var outcome = wait.poll(t, 0)
        while (outcome == ReadyWait.Outcome.WAIT) {
            t += 10
            outcome = wait.poll(t, 0)
        }
        assertEquals(ReadyWait.Outcome.TIMEOUT, outcome)
        assertEquals(AudioPathPolicy.READY_TIMEOUT_MS, wait.waitedMs)
    }

    @Test
    fun aPositionThatBeginsToMoveLateIsReadyBeforeTheTimeout() {
        val wait = ReadyWait(PathReadiness(bytesPerMs), beginMs = 0)
        var t = 0L
        var outcome = ReadyWait.Outcome.WAIT
        while (outcome == ReadyWait.Outcome.WAIT && t <= AudioPathPolicy.READY_TIMEOUT_MS + 100) {
            outcome = wait.poll(t, if (t < 500) 0 else position(t - 500))
            t += 10
        }
        assertEquals(ReadyWait.Outcome.READY, outcome)
        assertTrue(wait.waitedMs < AudioPathPolicy.READY_TIMEOUT_MS)
    }

    @Test
    fun primerTimingFollowsTheEngineAndNeverReleasesBeforeSpeak() {
        assertNull(PrimerRule.releaseDelayMs(PrimerRule.Event.ENGINE_STARTED, speakCalled = false))
        assertNull(PrimerRule.safetyDelayMs(speakCalled = false))
        assertEquals(PrimerRule.OVERLAP_MS, PrimerRule.releaseDelayMs(PrimerRule.Event.ENGINE_STARTED, true))
        assertEquals(PrimerRule.SAFETY_MS, PrimerRule.safetyDelayMs(true))
        assertEquals(0L, PrimerRule.releaseDelayMs(PrimerRule.Event.ENGINE_ERROR, true))
        assertEquals(0L, PrimerRule.releaseDelayMs(PrimerRule.Event.CANCELLED, false))
        assertNull(PrimerRule.releaseDelayMs(PrimerRule.Event.LEAD_ELAPSED, true))
    }
}
