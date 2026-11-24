package com.smsoft.carnavigationhelper.nav

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AudioPathPolicyTest {
    private val grace = AudioPathPolicy.GRACE_MS

    @Test
    fun keepsAwakeWhileNavigating() {
        val d = AudioPathPolicy.decide(enabled = true, navigating = true, tripEndedAtMs = null, nowMs = 1000)
        assertTrue(d.keepAlive)
        assertNull(d.recheckInMs)
    }

    @Test
    fun graceStartsWhenTheTripEndsAndRunsOut() {
        val ended = 10_000L
        val during = AudioPathPolicy.decide(true, false, ended, nowMs = ended + 1)
        assertTrue(during.keepAlive)
        assertEquals(grace - 1, during.recheckInMs)
        val last = AudioPathPolicy.decide(true, false, ended, nowMs = ended + grace - 1)
        assertTrue(last.keepAlive)
        assertEquals(1L, last.recheckInMs)
        val after = AudioPathPolicy.decide(true, false, ended, nowMs = ended + grace)
        assertFalse(after.keepAlive)
        assertNull(after.recheckInMs)
    }

    @Test
    fun theGraceIsTwoMinutes() {
        assertEquals(120_000L, grace)
    }

    @Test
    fun noTripNoKeepAlive() {
        assertFalse(AudioPathPolicy.decide(true, false, null, 5000).keepAlive)
    }

    @Test
    fun settingOffMeansNoTripKeepAlive() {
        assertFalse(AudioPathPolicy.decide(false, true, null, 5000).keepAlive)
        assertFalse(AudioPathPolicy.decide(false, false, 1000, 2000).keepAlive)
    }

    @Test
    fun aPromptHoldKeepsItAliveWithoutATripOnlyWithTheSettingOn() {
        val d = AudioPathPolicy.decide(true, false, null, nowMs = 1000, promptHoldUntilMs = 1000 + AudioPathPolicy.PROMPT_HOLD_MS)
        assertTrue(d.keepAlive)
        assertEquals(AudioPathPolicy.PROMPT_HOLD_MS, d.recheckInMs)
        val over = AudioPathPolicy.decide(true, false, null, nowMs = 1000 + AudioPathPolicy.PROMPT_HOLD_MS, promptHoldUntilMs = 1000 + AudioPathPolicy.PROMPT_HOLD_MS)
        assertFalse(over.keepAlive)
        // Setting off: no dither around prompts beyond the primer of an open prompt
        val off = AudioPathPolicy.decide(false, false, null, nowMs = 1000, promptHoldUntilMs = 1000 + AudioPathPolicy.PROMPT_HOLD_MS)
        assertFalse(off.keepAlive)
        assertNull(off.recheckInMs)
    }

    @Test
    fun anOpenPromptKeepsThePrimerWhateverTheSettingSaysAndHoweverLongItTakes() {
        for (enabled in listOf(true, false)) {
            val d = AudioPathPolicy.decide(enabled, false, null, nowMs = 10 * AudioPathPolicy.PROMPT_HOLD_MS, promptHoldUntilMs = 1, promptActive = true)
            assertTrue("enabled=$enabled", d.keepAlive)
        }
        assertFalse(AudioPathPolicy.decide(true, false, null, nowMs = 10 * AudioPathPolicy.PROMPT_HOLD_MS, promptHoldUntilMs = 1, promptActive = false).keepAlive)
    }

    @Test
    fun theNextCheckIsTheNearerOfGraceAndHold() {
        val d = AudioPathPolicy.decide(true, false, tripEndedAtMs = 0, nowMs = grace - 5000, promptHoldUntilMs = grace - 2000)
        assertTrue(d.keepAlive)
        assertEquals(3000L, d.recheckInMs)
    }

    @Test
    fun aNewTripCancelsTheGrace() {
        // Ended long ago, but a trip runs again
        assertTrue(AudioPathPolicy.decide(true, true, null, nowMs = 10 * grace).keepAlive)
    }

    // ---- warm / cold ----

    @Test
    fun ownMusicIsWarm() {
        assertTrue(AudioPathPolicy.isWarm(ownMusic = true, keeperRunningMs = null))
    }

    @Test
    fun keeperIsWarmOnlyAfterItSettled() {
        assertFalse(AudioPathPolicy.isWarm(false, null))
        assertFalse(AudioPathPolicy.isWarm(false, AudioPathPolicy.SETTLE_MS - 1))
        assertTrue(AudioPathPolicy.isWarm(false, AudioPathPolicy.SETTLE_MS))
        assertTrue(AudioPathPolicy.isWarm(false, 60_000))
    }

    @Test
    fun coldWaitIsAlwaysBounded() {
        assertFalse(AudioPathPolicy.readyToStart(ready = false, waitedMs = 0))
        assertFalse(AudioPathPolicy.readyToStart(false, AudioPathPolicy.READY_TIMEOUT_MS - 1))
        assertTrue(AudioPathPolicy.readyToStart(false, AudioPathPolicy.READY_TIMEOUT_MS))
        assertTrue(AudioPathPolicy.readyToStart(true, 0))
        // Never an unbounded wait, and well under the render deadline of urgent prompts plus lead-in
        assertTrue(AudioPathPolicy.READY_TIMEOUT_MS <= 1500)
    }

    @Test
    fun neverAFixedSecond() {
        assertTrue(AnnouncementPlanner.LEAD_IN_MS < 1000)
        assertTrue(AnnouncementPlanner.COLD_LEAD_IN_MS < 1000)
        assertEquals(150, AnnouncementPlanner.LEAD_IN_MS)
    }

    // ---- other music ----

    @Test
    fun withoutOurOutputAndroidSaysIt() {
        assertTrue(OtherMusic.active(musicActive = true, ownMusic = false, keeperRunning = false, activeMediaPlayers = null))
        assertFalse(OtherMusic.active(false, false, false, null))
    }

    @Test
    fun ourKeepAliveIsNotAnotherAppsMusic() {
        // isMusicActive is true because of the keep-alive: one player in the list is ours
        assertFalse(OtherMusic.active(musicActive = true, ownMusic = false, keeperRunning = true, activeMediaPlayers = 1))
        assertFalse(OtherMusic.active(true, false, true, 0))
        // Unknown count: not taken for another app
        assertFalse(OtherMusic.active(true, false, true, null))
    }

    @Test
    fun aSecondPlayerWhileTheKeepAliveRunsIsAnotherAppWithoutABaseline() {
        assertTrue(OtherMusic.active(true, false, true, 2))
    }

    @Test
    fun aPlayerThatWasListedBeforeTheKeepAliveStartedIsNotMusicNow() {
        // A paused app was registered when the keep-alive started: isMusicActive was false then
        assertFalse(OtherMusic.active(true, false, true, activeMediaPlayers = 2, baselineMusicActive = false, baselineMedia = 1))
        // Nothing new
        assertFalse(OtherMusic.active(true, false, true, 3, baselineMusicActive = false, baselineMedia = 2))
        // A player that appeared after the start (ours + one more above the baseline)
        assertTrue(OtherMusic.active(true, false, true, 3, baselineMusicActive = false, baselineMedia = 1))
        // Nothing registered before, a new player after the start
        assertTrue(OtherMusic.active(true, false, true, 2, baselineMusicActive = false, baselineMedia = 0))
        assertFalse(OtherMusic.active(true, false, true, 1, baselineMusicActive = false, baselineMedia = 0))
    }

    @Test
    fun anAppThatWasReallyPlayingWhenTheKeepAliveStartedIsStillOtherMusic() {
        // isMusicActive was truthful then (the keep-alive did not run yet)
        assertTrue(OtherMusic.active(true, false, true, activeMediaPlayers = 2, baselineMusicActive = true, baselineMedia = 1))
        // The player count unknown now: no decision from it
        assertFalse(OtherMusic.active(true, false, true, null, baselineMusicActive = true, baselineMedia = 1))
    }

    @Test
    fun withoutOurKeepAliveTheBaselineIsNotUsed() {
        assertTrue(OtherMusic.active(true, false, false, 5, baselineMusicActive = false, baselineMedia = 5))
        assertFalse(OtherMusic.active(false, false, false, 5, baselineMusicActive = true, baselineMedia = 0))
    }

    @Test
    fun onlyMediaPlayersAreCounted() {
        val configs = listOf(
            android.media.AudioAttributes.USAGE_MEDIA to android.media.AudioAttributes.CONTENT_TYPE_MUSIC,
            android.media.AudioAttributes.USAGE_MEDIA to android.media.AudioAttributes.CONTENT_TYPE_MOVIE,
            android.media.AudioAttributes.USAGE_MEDIA to android.media.AudioAttributes.CONTENT_TYPE_SPEECH,
            android.media.AudioAttributes.USAGE_MEDIA to android.media.AudioAttributes.CONTENT_TYPE_SONIFICATION,
            android.media.AudioAttributes.USAGE_GAME to android.media.AudioAttributes.CONTENT_TYPE_UNKNOWN,
            android.media.AudioAttributes.USAGE_UNKNOWN to android.media.AudioAttributes.CONTENT_TYPE_UNKNOWN,
            android.media.AudioAttributes.USAGE_ASSISTANCE_NAVIGATION_GUIDANCE to android.media.AudioAttributes.CONTENT_TYPE_SPEECH,
        )
        val c = PlayerCount.of(configs)
        assertEquals(2, c.media)
        assertEquals(2, c.mediaSpeech)
        assertEquals(1, c.game)
        assertEquals(1, c.unknown)
        assertEquals(1, c.other)
        assertEquals(7, c.total)
        assertEquals("media=2 speech=2 game=1 unknown=1 other=1", c.text())
        assertEquals(0, PlayerCount.of(emptyList()).total)
    }

    @Test
    fun ownMusicIsNeverOtherMusic() {
        assertFalse(OtherMusic.active(true, true, true, 3))
        assertFalse(OtherMusic.active(true, true, false, null))
    }

    // ---- primer ----

    @Test
    fun primerIsNeverReleasedBeforeSpeak() {
        for (e in listOf(PrimerRule.Event.ENGINE_STARTED, PrimerRule.Event.ENGINE_ENDED, PrimerRule.Event.ENGINE_ERROR, PrimerRule.Event.SAFETY_TIMEOUT)) {
            assertFalse(e.toString(), PrimerRule.shouldRelease(e, speakCalled = false))
        }
        assertFalse(PrimerRule.shouldRelease(PrimerRule.Event.LEAD_ELAPSED, speakCalled = false))
        // The lead-in ending is not a reason either: the engine has not produced sound yet
        assertFalse(PrimerRule.shouldRelease(PrimerRule.Event.LEAD_ELAPSED, speakCalled = true))
    }

    @Test
    fun primerIsReleasedOnStartErrorEndAndWatchdogAfterSpeak() {
        assertTrue(PrimerRule.shouldRelease(PrimerRule.Event.ENGINE_STARTED, true))
        assertTrue(PrimerRule.shouldRelease(PrimerRule.Event.ENGINE_ERROR, true))
        assertTrue(PrimerRule.shouldRelease(PrimerRule.Event.ENGINE_ENDED, true))
        assertTrue(PrimerRule.shouldRelease(PrimerRule.Event.SAFETY_TIMEOUT, true))
    }

    @Test
    fun aCutPromptAlwaysReleasesThePrimer() {
        assertTrue(PrimerRule.shouldRelease(PrimerRule.Event.CANCELLED, false))
        assertTrue(PrimerRule.shouldRelease(PrimerRule.Event.CANCELLED, true))
    }

    @Test
    fun theSafetyTimeoutIsBoundedAndLongerThanTheOverlap() {
        assertTrue(PrimerRule.SAFETY_MS in 1000..5000)
        assertTrue(PrimerRule.OVERLAP_MS < PrimerRule.SAFETY_MS)
    }
}
