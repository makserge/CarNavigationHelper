package com.smsoft.carnavigationhelper.nav

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PathWakeTest {
    private val warmNoMusic = PromptStartRule.Start(AnnouncementPlanner.LEAD_IN_MS, 0, false)
    private val withMusic = PromptStartRule.Start(0, MusicDuck.PAD_MS, false)
    private val cold = PromptStartRule.Start(AnnouncementPlanner.COLD_LEAD_IN_MS, 0, true)

    @Test
    fun afterALongPauseThePromptGetsTheWakePreRollEvenWhenTheKeepAliveRuns() {
        // The case from the car: minutes without a prompt, the keep-alive "warm" (150 ms of silence before the fix)
        val s = PathWake.apply(warmNoMusic, silentMs = 240_000, soundRunMs = 2_500, audioLagMs = 0)
        assertEquals(PathWake.DEFAULT_MS, s.leadMs)
        assertTrue(s.wake)
        assertFalse(s.waitForReady)
        // Never any sound in this process: the same
        assertEquals(PathWake.DEFAULT_MS, PathWake.apply(warmNoMusic, null, null, 0).leadMs)
        assertTrue(PathWake.apply(warmNoMusic, null, null, 0).wake)
    }

    @Test
    fun musicThatOnlyCountsAsPlayingDoesNotSpareThePreRoll() {
        // The own player counts as playing (lead-in 0), but no sound with a level left the output for minutes
        // (a silent passage, volume 0, a stream that stalls)
        val s = PathWake.apply(withMusic, silentMs = 180_000, soundRunMs = 60_000, audioLagMs = 0)
        assertTrue(s.wake)
        // The pad for the music is a part of the pre-roll, not added to it: 600 ms before the first word in all
        assertEquals(MusicDuck.PAD_MS, s.padMs)
        assertEquals(PathWake.DEFAULT_MS, s.leadMs + s.padMs)
    }

    @Test
    fun musicThatIsReallyHeardAddsNoLatency() {
        // The level probe heard the music 200 ms ago and it has been sounding for a minute
        val s = PathWake.apply(withMusic, silentMs = 200, soundRunMs = 60_000, audioLagMs = 0)
        assertEquals(withMusic, s)
        assertFalse(s.wake)
        assertEquals(0, PathWake.preRollMs(silentMs = 0, soundRunMs = 3_000, audioLagMs = 3000))
    }

    @Test
    fun soundThatOnlyJustStartedLeavesTheRestOfThePreRoll() {
        // The music started 200 ms ago after silence: the path may still be waking, 400 ms are missing
        val s = PathWake.apply(withMusic, silentMs = 0, soundRunMs = 200, audioLagMs = 0)
        assertTrue(s.wake)
        assertEquals(PathWake.DEFAULT_MS - 200, s.leadMs + s.padMs)
        // A rest shorter than the pad for the music changes no time, but that pad is the wake signal then
        val nearly = PathWake.apply(withMusic, silentMs = 0, soundRunMs = 500, audioLagMs = 0)
        assertTrue(nearly.wake)
        assertEquals(PathWake.DEFAULT_MS - 500, nearly.leadMs + nearly.padMs)
    }

    @Test
    fun aPromptThatReplacesACutOneDoesNotPayThePreRollTwice() {
        // A routine prompt was cut 400 ms into its 800 ms pre-roll by an urgent one: the speaker recorded those 400 ms
        val a = OutputActivity()
        a.heardSpan(50_000, 50_400)
        val afterCut = PromptStartRule.Start(AnnouncementPlanner.LEAD_IN_MS, 0, false)
        val s = PathWake.apply(afterCut, a.silentMs(50_402), a.runMs(), 0)
        assertTrue(s.wake)
        // 400 ms are left, not 800 again
        assertEquals(400, s.leadMs)
        // Cut in its first word instead (pre-roll complete): nothing is left, only the margin of the rule stays
        a.reset()
        a.heardSpan(50_000, 50_950)
        assertEquals(afterCut, PathWake.apply(afterCut, a.silentMs(50_952), a.runMs(), 0))
        // The cut prompt never started to sound (it waited for the path): the whole pre-roll
        assertEquals(PathWake.DEFAULT_MS, PathWake.apply(afterCut, null, null, 0).leadMs)
    }

    @Test
    fun theWindowEndsAfterThreeSeconds() {
        assertEquals(3_000L, PathWake.AWAKE_WINDOW_MS)
        assertTrue(PathWake.isAwake(PathWake.AWAKE_WINDOW_MS - 1, 5_000))
        assertFalse(PathWake.isAwake(PathWake.AWAKE_WINDOW_MS, 5_000))
        assertFalse(PathWake.isAwake(null, 5_000))
        assertFalse(PathWake.isAwake(100, null))
        // A clock that went back is not trusted
        assertFalse(PathWake.isAwake(-5, 5_000))
        assertEquals(PathWake.DEFAULT_MS, PathWake.preRollMs(100, -5, 0))
        // Awake needs sound for as long as the pre-roll is, also a lengthened one
        assertTrue(PathWake.isAwake(100, PathWake.DEFAULT_MS.toLong()))
        assertFalse(PathWake.isAwake(100, PathWake.DEFAULT_MS - 1L))
        assertFalse(PathWake.isAwake(100, 700, audioLagMs = 1000))
    }

    @Test
    fun aPromptRightAfterAPromptFollowsWithoutPreRoll() {
        val next = PromptStartRule.Start(0, 0, false)
        assertEquals(next, PathWake.apply(next, silentMs = 300, soundRunMs = 2_400, audioLagMs = 0))
    }

    @Test
    fun aColdPathGetsThePreRollAndStillWaitsForTheOutput() {
        val s = PathWake.apply(cold, silentMs = null, soundRunMs = null, audioLagMs = 0)
        assertEquals(maxOf(AnnouncementPlanner.COLD_LEAD_IN_MS, PathWake.DEFAULT_MS), s.leadMs)
        assertTrue(s.waitForReady)
        assertTrue(s.wake)
    }

    @Test
    fun theAudioDelaySettingLengthensThePreRollUpToTheLimit() {
        assertEquals(800, PathWake.lengthMs(0))
        assertEquals(800, PathWake.lengthMs(300))
        assertEquals(800, PathWake.lengthMs(800))
        assertEquals(PathWake.MAX_MS, PathWake.lengthMs(AudioLag.MAX_MS))
        assertEquals(800, PathWake.apply(warmNoMusic, 60_000, 1_000, 800).leadMs)
        assertTrue(PathWake.DEFAULT_MS in 300..800)
    }

    @Test
    fun thePromptsAreStartedEarlierByWhatThePreRollAdds() {
        // Path not proven awake: 600 ms instead of the 150 ms the announce distances already allow for
        assertEquals(650, PathWake.extraStartDelayMs(null, null, 0, ownMusic = false))
        assertEquals(650, PathWake.extraStartDelayMs(240_000, 5_000, 0, ownMusic = true))
        assertEquals(850, PathWake.extraStartDelayMs(240_000, 5_000, 1_000, ownMusic = false))
        // Awake without music (a prompt has just been spoken): nothing extra
        assertEquals(0, PathWake.extraStartDelayMs(500, 2_000, 0, ownMusic = false))
        // Music that is heard: only the pad that lets it ramp down and settle
        assertEquals(MusicDuck.PAD_MS - AnnouncementPlanner.LEAD_IN_MS, PathWake.extraStartDelayMs(100, 60_000, 0, ownMusic = true))
        // The distances grow by exactly that time of travel
        val v = 30f
        val base = AnnounceDistances.thresholds(v)
        val early = AnnounceDistances.thresholds(v, extraStartSeconds = 0.45)
        assertEquals(base.now + 30.0 * 0.45, early.now, 0.01)
        assertEquals(base.near + 30.0 * 0.45, early.near, 0.01)
        // Nonsense is ignored or limited
        assertEquals(base, AnnounceDistances.thresholds(v, extraStartSeconds = Double.NaN))
        assertEquals(base, AnnounceDistances.thresholds(v, extraStartSeconds = -3.0))
        assertEquals(AnnounceDistances.thresholds(v, extraStartSeconds = 1.5), AnnounceDistances.thresholds(v, extraStartSeconds = 60.0))
    }

    @Test
    fun thePrompterAsksForTheDelayOnEveryUpdate() {
        val maneuver = Maneuver(
            type = 1, instruction = "Turn.", verbalPre = "Turn onto the road.", verbalPost = null, verbalSuccinct = "Turn.",
            streetNames = emptyList(), lengthMeters = 3000.0, timeSeconds = 100.0, beginShapeIndex = 0, endShapeIndex = 1,
        )
        val route = Route(shape = emptyList(), maneuvers = listOf(maneuver), distanceMeters = 3000.0, durationSeconds = 100.0)
        // The distance to the maneuver at which the first (far) prompt is spoken at 30 m/s
        fun firstPromptAt(extraSeconds: Double): Double {
            val p = VoicePrompter(route, NavLanguage.ENGLISH, extraStartSeconds = { extraSeconds }) { 2.0 }
            var d = 2_000.0
            while (d > 0.0) {
                if (p.next(VoiceInput(0, d, 30f, false, false)) != null) return d
                d -= 1.0
            }
            return -1.0
        }
        val usual = firstPromptAt(0.0)
        val woken = firstPromptAt(0.45)
        // Far at 30 m/s with a 2 s phrase: 30 s lead + 2 s + 1.4 s latency of travel
        assertEquals(1002.0, usual, 1.0)
        // 0.45 s at 30 m/s: the prompt comes 13.5 m earlier
        assertEquals(13.5, woken - usual, 1.01)
    }

    @Test
    fun onlyMusicWithARealLevelCounts() {
        assertFalse(PathWake.isAudible(0f))
        // The keep-alive dither (-72 dBFS, peak 6e-4) is not sound
        assertFalse(PathWake.isAudible(0.0006f))
        assertFalse(PathWake.isAudible(Float.NaN))
        assertTrue(PathWake.isAudible(0.01f))
        assertTrue(PathWake.isAudible(1f))
    }

    @Test
    fun activityTracksRunsOfSound() {
        val a = OutputActivity()
        assertNull(a.silentMs(1_000))
        assertNull(a.runMs())
        // Music probed every 200 ms from 10.0 s to 12.0 s
        var t = 10_000L
        while (t <= 12_000L) {
            a.heard(t)
            t += 200
        }
        assertEquals(2_000L, a.runMs())
        assertEquals(300L, a.silentMs(12_300))
        assertTrue(PathWake.isAwake(a.silentMs(12_300), a.runMs()))
        // Four minutes of silence: asleep
        assertFalse(PathWake.isAwake(a.silentMs(252_000), a.runMs()))
        // A gap longer than the window starts a new run
        a.heard(252_000)
        assertEquals(0L, a.runMs())
        assertFalse(PathWake.isAwake(a.silentMs(252_100), a.runMs()))
    }

    @Test
    fun aSpokenPromptIsARunOfSound() {
        val a = OutputActivity()
        // A prompt with its 600 ms pre-roll from 5.0 s to 8.0 s
        a.heardSpan(5_000, 8_000)
        assertEquals(3_000L, a.runMs())
        assertEquals(100L, a.silentMs(8_100))
        assertTrue(PathWake.isAwake(a.silentMs(8_100), a.runMs()))
        // The next prompt of the burst follows without a gap: one run
        a.heardSpan(8_150, 10_000)
        assertEquals(5_000L, a.runMs())
        // Music that is probed while a prompt is spoken does not break the run
        a.heard(10_100)
        a.heardSpan(9_000, 10_200)
        assertEquals(5_200L, a.runMs())
        assertEquals(0L, a.silentMs(10_100))
        a.reset()
        assertNull(a.silentMs(11_000))
    }
}
