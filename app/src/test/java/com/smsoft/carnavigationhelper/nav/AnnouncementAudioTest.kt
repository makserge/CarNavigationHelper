package com.smsoft.carnavigationhelper.nav

import com.smsoft.carnavigationhelper.nav.InterruptRule.Decision
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AnnouncementAudioTest {

    // ---- Interrupt rule ----

    @Test
    fun nothingOpenMeansQueue() {
        assertEquals(Decision.QUEUE, InterruptRule.decide(emptyList(), PromptPriority.ROUTINE))
        assertEquals(Decision.QUEUE, InterruptRule.decide(emptyList(), PromptPriority.URGENT))
    }

    @Test
    fun aRoutineFollowUpNeverCutsARunningPrompt() {
        assertEquals(Decision.QUEUE, InterruptRule.decide(listOf(PromptPriority.ROUTINE), PromptPriority.ROUTINE))
        assertEquals(Decision.QUEUE, InterruptRule.decide(listOf(PromptPriority.URGENT), PromptPriority.ROUTINE))
    }

    @Test
    fun onlyAMoreUrgentPromptInterrupts() {
        assertEquals(Decision.INTERRUPT, InterruptRule.decide(listOf(PromptPriority.ROUTINE), PromptPriority.URGENT))
        assertEquals(Decision.INTERRUPT, InterruptRule.decide(listOf(PromptPriority.ROUTINE, PromptPriority.ROUTINE), PromptPriority.URGENT))
        // An urgent one that is open or waiting is not cut by another urgent one
        assertEquals(Decision.QUEUE, InterruptRule.decide(listOf(PromptPriority.URGENT), PromptPriority.URGENT))
        assertEquals(Decision.QUEUE, InterruptRule.decide(listOf(PromptPriority.ROUTINE, PromptPriority.URGENT), PromptPriority.URGENT))
    }

    // ---- Music duck ----

    @Test
    fun theMusicDropsToThirtyPercentByDefault() {
        assertEquals(30, MusicDuck.DEFAULT_PERCENT)
        assertEquals(0.3f, MusicDuck.factor(MusicDuck.DEFAULT_PERCENT), 1e-6f)
        assertEquals(0f, MusicDuck.factor(0), 0f)
        assertEquals(0.8f, MusicDuck.factor(80), 1e-6f)
        // Clamped to 0..100 %
        assertEquals(1f, MusicDuck.factor(100), 1e-6f)
        assertEquals(0f, MusicDuck.factor(-10), 0f)
        assertTrue(MusicDuck.DOWN_MS in 100..200)
        assertTrue(MusicDuck.UP_MS in 250..400)
        // The first word waits until the music is down and has been down for at least 100 ms
        assertTrue(MusicDuck.PAD_MS - MusicDuck.DOWN_MS >= 100)
        assertTrue(MusicDuck.PAD_MS <= 300)
    }

    @Test
    fun ownAnnouncementSignal() {
        OwnAnnouncement.set(true)
        assertTrue(OwnAnnouncement.active.value)
        OwnAnnouncement.set(false)
        assertFalse(OwnAnnouncement.active.value)
    }

    @Test
    fun theMusicPlayerIsToldAboutAnAnnouncementInTheSameCall() {
        // The ramp of the music must start with the prompt, not when a collector gets its turn on the main thread
        val seen = ArrayList<Boolean>()
        val old = OwnAnnouncement.onChange
        try {
            OwnAnnouncement.set(false)
            OwnAnnouncement.onChange = { seen.add(it) }
            OwnAnnouncement.set(true)
            assertEquals(listOf(true), seen)
            // Told once per change: the next prompt of the same burst does not start the ramp again
            OwnAnnouncement.set(true)
            assertEquals(listOf(true), seen)
            OwnAnnouncement.set(false)
            assertEquals(listOf(true, false), seen)
        } finally {
            OwnAnnouncement.onChange = old
            OwnAnnouncement.set(false)
        }
    }

    // ---- Voice gain ----

    @Test
    fun voiceGainLimits() {
        assertEquals(0.0, VoiceGain.clamp(-1.0), 0.0)
        assertEquals(12.0, VoiceGain.clamp(30.0), 0.0)
        assertEquals(6.5, VoiceGain.clamp(6.4), 0.0)
        assertEquals(VoiceGain.DEFAULT_DB, VoiceGain.clamp(Double.NaN), 0.0)
        assertEquals(600, VoiceGain.millibel(6.0))
        assertEquals(1200, VoiceGain.millibel(99.0))
    }

    // ---- Tracker priorities ----

    @Test
    fun trackerKeepsThePrioritiesOfTheOpenUtterances() {
        val t = UtteranceTracker()
        t.begin("a")
        t.begin("b", PromptPriority.URGENT)
        assertEquals(listOf(PromptPriority.ROUTINE, PromptPriority.URGENT), t.priorities.toList())
        assertFalse(t.finish("b"))
        assertEquals(listOf(PromptPriority.ROUTINE), t.priorities.toList())
        assertTrue(t.finish("a"))
        assertTrue(t.priorities.isEmpty())
    }

    // ---- Prompts: priority and the lead-in in the distances ----

    private fun maneuver(i: Int) = Maneuver(
        type = 1, instruction = "Turn $i.", verbalPre = "Turn $i onto Road $i.", verbalPost = null, verbalSuccinct = "Turn $i.",
        streetNames = emptyList(), lengthMeters = 1000.0, timeSeconds = 60.0, beginShapeIndex = i, endShapeIndex = i + 1,
    )

    private fun route() = Route(emptyList(), listOf(maneuver(0), maneuver(1)), 3000.0, 180.0)

    @Test
    fun theNowPromptIsUrgentTheOthersRoutine() {
        val p = VoicePrompter(route(), NavLanguage.ENGLISH)
        val far = p.nextPrompt(VoiceInput(0, 300.0, 10f, false, false))
        assertEquals(PromptPriority.ROUTINE, far?.priority)
        val now = p.nextPrompt(VoiceInput(0, 30.0, 10f, false, false))
        assertEquals("Turn 0.", now?.text)
        assertEquals(PromptPriority.URGENT, now?.priority)
        val arrived = p.nextPrompt(VoiceInput(1, 0.0, 10f, false, true))
        assertEquals(PromptPriority.ROUTINE, arrived?.priority)
    }

    // ---- Focus, own music ----

    @Test
    fun focusIsRequestedOnlyWithoutOwnMusic() {
        assertTrue(AnnouncementFocus.needsFocus(ownMusicPlaying = false))
        assertFalse(AnnouncementFocus.needsFocus(ownMusicPlaying = true))
    }

    @Test
    fun duckStateIsOwnAnnouncementOrFocusDuck() {
        assertFalse(MusicDuck.isDucked(ownAnnouncement = false, focusDuck = false))
        assertTrue(MusicDuck.isDucked(ownAnnouncement = true, focusDuck = false))
        assertTrue(MusicDuck.isDucked(ownAnnouncement = false, focusDuck = true))
        assertTrue(MusicDuck.isDucked(ownAnnouncement = true, focusDuck = true))
    }

    @Test
    fun ownMusicSignal() {
        OwnMusic.set(true)
        assertTrue(OwnMusic.playing.value)
        OwnMusic.set(false)
        assertFalse(OwnMusic.playing.value)
    }

    @Test
    fun voiceGainIsSixDbByDefault() {
        assertEquals(8.0, VoiceGain.DEFAULT_DB, 0.0)
        assertEquals(800, VoiceGain.millibel(VoiceGain.DEFAULT_DB))
    }
}

class AudioLagTest {
    @org.junit.After
    fun reset() { AudioLag.currentMs = AudioLag.DEFAULT_MS }

    @Test
    fun lagIsClampedAndRounded() {
        assertEquals(0, AudioLag.clamp(-50))
        assertEquals(3000, AudioLag.clamp(9000))
        assertEquals(1500, AudioLag.clamp(1540))
        assertEquals(0, AudioLag.DEFAULT_MS)
    }

    @Test
    fun promptsAreAnnouncedEarlierByTheLag() {
        val speed = 20f
        AudioLag.currentMs = 0
        val base = AnnounceDistances.thresholds(speed)
        AudioLag.currentMs = 1500
        val lagged = AnnounceDistances.thresholds(speed)
        assertTrue(lagged.now > base.now)
        assertTrue(lagged.near > base.near)
        assertTrue(lagged.far >= base.far)
    }

    // ---- 2026-12-10: focus mode, INFO gate, prompt window ----

    @Test
    fun focusModePlanRequestsNoFocusNextToOwnMusicAndAlwaysDoes() {
        val own = AnnouncementPlanner.plan(ownMusicPlaying = true, otherMusicActive = false, rendered = true)
        val alone = AnnouncementPlanner.plan(ownMusicPlaying = false, otherMusicActive = true, rendered = true)
        assertFalse(own.requestFocus)
        assertTrue(alone.requestFocus)
        assertFalse(FocusMode.PLAN.requests(own.requestFocus))
        assertTrue(FocusMode.PLAN.requests(alone.requestFocus))
        assertTrue(FocusMode.ALWAYS.requests(own.requestFocus))
        assertFalse(FocusMode.NEVER.requests(alone.requestFocus))
        // The default is the app's own rule
        assertEquals(FocusMode.PLAN, FocusMode.DEFAULT)
        assertEquals(FocusMode.PLAN, FocusMode.fromKey(null))
        assertEquals(FocusMode.PLAN, FocusMode.fromKey("garbage"))
        assertEquals(FocusMode.ALWAYS, FocusMode.fromKey("always"))
        assertEquals(FocusMode.NEVER, FocusMode.fromKey("never"))
        // A refusal drops the prompts only when the plan needed the focus
        assertTrue(FocusMode.dropsOnRefusal(requested = true, planRequestFocus = true))
        assertFalse(FocusMode.dropsOnRefusal(requested = true, planRequestFocus = false))
        assertFalse(FocusMode.dropsOnRefusal(requested = false, planRequestFocus = true))
    }

    @Test
    fun theInfoGateNeedsAnIdleSpeakerAQuietMomentAndRoomBeforeTheNextPrompt() {
        // 3 s of text: 6 s or more until the next prompt
        assertTrue(InfoGate.open(busy = false, msSinceSpeechEnd = null, textSeconds = 3.0, secondsUntilNextPrompt = 6.0))
        assertTrue(InfoGate.open(false, 2000L, 3.0, 6.0))
        assertFalse(InfoGate.open(true, null, 3.0, 600.0))
        assertFalse(InfoGate.open(false, 1999L, 3.0, 600.0))
        assertFalse(InfoGate.open(false, null, 3.0, 5.9))
        assertTrue(InfoGate.commitSilently(299.0))
        assertFalse(InfoGate.commitSilently(300.0))
    }

    @Test
    fun thePromptWindowCountsDownAndGoesStale() {
        PromptWindow.publish(20.0, nowMs = 1_000L)
        assertEquals(17.0, PromptWindow.secondsUntilNext(4_000L), 1e-9)
        assertEquals(0.0, PromptWindow.secondsUntilNext(4_900L + 20_000L).coerceAtMost(0.0), 0.0)
        // No update for a while: no navigation runs, nothing is due
        assertEquals(VoicePrompter.NO_PROMPT_SECONDS, PromptWindow.secondsUntilNext(1_000L + PromptWindow.MAX_AGE_MS + 1), 0.0)
        PromptWindow.clear()
        assertEquals(VoicePrompter.NO_PROMPT_SECONDS, PromptWindow.secondsUntilNext(2_000L), 0.0)
    }

    @Test
    fun theGuidanceKeepAliveRunsOnlyWhenEnabledDuringATrip() {
        assertTrue(GuidanceKeepAliveRule.shouldRun(enabled = true, tripActive = true))
        assertFalse(GuidanceKeepAliveRule.shouldRun(enabled = false, tripActive = true))
        assertFalse(GuidanceKeepAliveRule.shouldRun(enabled = true, tripActive = false))
    }
}
