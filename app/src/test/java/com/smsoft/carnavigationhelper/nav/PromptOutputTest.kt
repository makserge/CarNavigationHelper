package com.smsoft.carnavigationhelper.nav

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PromptOutputTest {

    /** A sink that records what happens to it; the test finishes it by hand. */
    private class FakeSink(val startOk: Boolean = true, val log: MutableList<String>, override val boostInfo: String? = "on(+600mB)") : PromptSink {
        override val mode = PromptOutputMode.NAV
        var listener: PromptSink.Listener? = null
        var samples: FloatArray? = null
        var vol = -1f
        var frames = -1L
        var cancelFade = -1
        var released = 0

        override fun start(samples: FloatArray, sampleRate: Int, volume: Float, listener: PromptSink.Listener): Boolean {
            log += "NAV.start"
            if (!startOk) return false
            this.listener = listener
            this.samples = samples
            this.vol = volume
            return true
        }

        override fun pause() { log += "NAV.pause" }
        override fun resume() { log += "NAV.resume" }
        override fun setVolume(volume: Float) { this.vol = volume; log += "NAV.volume" }
        override fun positionFrames(): Long = frames
        override fun cancel(fadeMs: Int) { cancelFade = fadeMs; log += "NAV.cancel" }
        override fun release() { released++; log += "NAV.release" }
    }

    private val log = ArrayList<String>()
    private val sinks = ArrayList<FakeSink>()
    private val queue = ArrayDeque<() -> Unit>()
    // The delayed actions (the second try of the navigation stream) with their delay; the test runs them by hand
    private val delayed = ArrayList<Pair<Long, () -> Unit>>()
    private var navStartOk = true
    private var createFails = false
    private var requests = 0

    private fun player() = PromptPlayer(
        create = {
            if (createFails) throw IllegalStateException("no track")
            FakeSink(navStartOk, log).also { sinks += it }
        },
        post = { queue.addLast(it) },
        postDelayed = { ms, action -> delayed += ms to action },
        log = { log += "log:$it" },
    )

    private fun pump() { while (queue.isNotEmpty()) queue.removeFirst()() }

    private fun runDelayed() {
        val due = ArrayList(delayed)
        delayed.clear()
        due.forEach { it.second() }
        pump()
    }

    private fun request(): PromptRequest {
        requests++
        return PromptRequest(FloatArray(10), 22050, 1f)
    }

    private fun sinkStarts() = log.count { it == "NAV.start" }

    @Test
    fun aPromptPlaysOnTheNavigationStream() {
        val p = player()
        val started = p.play(::request) {}
        assertEquals(PromptOutputMode.NAV, started.out)
        assertNull(started.retryReason)
        assertEquals(10, sinks.single().samples!!.size)
        assertTrue(p.isPlaying)
        assertEquals("on(+600mB)", p.boostInfo)
        assertTrue(delayed.isEmpty())
    }

    @Test
    fun completionEndsOnceInOrderAndReleasesTheSink() {
        val p = player()
        val ends = ArrayList<PromptEnded>()
        p.play(::request) { log += "end"; ends += it }
        val sink = sinks.single()
        sink.listener!!.onCompleted()
        sink.listener!!.onCompleted() // a repeated report is ignored
        pump()
        assertEquals(listOf(PromptEnded(PromptOutputMode.NAV, true)), ends)
        assertEquals(listOf("NAV.start", "NAV.release", "end"), log)
        assertFalse(p.isPlaying)
        assertNull(p.boostInfo)
    }

    @Test
    fun cancelCutsWithFadeAndSilencesTheEndCallback() {
        val p = player()
        val ends = ArrayList<PromptEnded>()
        p.play(::request) { ends += it }
        val sink = sinks.single()
        sink.frames = 4410
        assertEquals(4410L, p.stop(30))
        assertEquals(30, sink.cancelFade)
        sink.listener!!.onCompleted() // late report of the cancelled prompt
        pump()
        assertTrue(ends.isEmpty())
        assertFalse(p.isPlaying)
        assertEquals(-1L, p.stop(30)) // nothing to cut
    }

    @Test
    fun anUrgentReplacementCutsTheOldPromptBeforeTheNewOneStarts() {
        val p = player()
        val ends = ArrayList<String>()
        p.play(::request) { ends += "old" }
        val old = sinks.single()
        p.play(::request) { ends += "new" }
        assertEquals(listOf("NAV.start", "NAV.cancel", "NAV.start"), log)
        old.listener!!.onCompleted()
        sinks[1].listener!!.onCompleted()
        pump()
        assertEquals(listOf("new"), ends)
    }

    // ---- The navigation stream is the only destination: a failure is retried there, never moved elsewhere ----

    @Test
    fun aStreamThatDoesNotStartIsTriedAgainOnTheNavigationStreamAfterAShortDelay() {
        navStartOk = false
        val p = player()
        val ends = ArrayList<PromptEnded>()
        val started = p.play(::request) { ends += it }
        assertEquals(PromptOutputMode.NAV, started.out)
        assertEquals(PromptPlayer.REASON_INIT, started.retryReason)
        assertEquals(1, sinks[0].released) // the failed sink was released
        assertTrue(p.isPlaying) // the prompt is still open: it waits for its second try
        assertNull(p.boostInfo)
        assertEquals(-1L, p.positionFrames())
        assertEquals(listOf(PromptPlayer.RETRY_DELAY_MS), delayed.map { it.first })
        assertTrue(PromptPlayer.RETRY_DELAY_MS in 100L..1000L)
        assertTrue(ends.isEmpty())
        // The stream works again: the same prompt plays on it, with the samples built once
        navStartOk = true
        runDelayed()
        assertEquals(2, sinks.size)
        assertEquals(10, sinks[1].samples!!.size)
        assertEquals(1, requests)
        assertTrue(ends.isEmpty())
        sinks[1].listener!!.onCompleted()
        pump()
        assertEquals(listOf(PromptEnded(PromptOutputMode.NAV, true)), ends)
        assertTrue(log.any { it.startsWith("log:") && it.contains("trying again") })
        assertTrue(log.any { it.startsWith("log:") && it.contains("second try") })
    }

    @Test
    fun aStreamThatFailsTwiceDropsThePromptAndTheNextPromptTriesTheNavigationStreamAgain() {
        navStartOk = false
        val p = player()
        val ends = ArrayList<PromptEnded>()
        p.play(::request) { ends += it }
        runDelayed()
        assertEquals(listOf(PromptEnded(PromptOutputMode.NAV, false)), ends)
        assertFalse(p.isPlaying)
        assertEquals(2, sinkStarts()) // two tries, both on the navigation stream
        assertTrue(delayed.isEmpty()) // no third try
        assertTrue(log.any { it.startsWith("log:") && it.contains("dropped") })
        // Nothing is remembered: the next prompt goes to the navigation stream at once
        navStartOk = true
        val next = p.play(::request) {}
        assertNull(next.retryReason)
        assertEquals(3, sinkStarts())
        assertEquals(PromptOutputMode.NAV, sinks.last().mode)
    }

    @Test
    fun aTrackThatCannotBeCreatedIsRetriedTheSameWay() {
        createFails = true
        val p = player()
        val ends = ArrayList<PromptEnded>()
        assertEquals(PromptPlayer.REASON_INIT, p.play(::request) { ends += it }.retryReason)
        assertTrue(sinks.isEmpty())
        createFails = false
        runDelayed()
        assertEquals(1, sinks.size)
        assertTrue(p.isPlaying && ends.isEmpty())
    }

    @Test
    fun aPromptThatIsCutWhileItWaitsForItsSecondTryNeverStarts() {
        navStartOk = false
        val p = player()
        val ends = ArrayList<PromptEnded>()
        p.play(::request) { ends += it }
        assertEquals(-1L, p.stop(30)) // nothing played
        navStartOk = true
        runDelayed()
        assertEquals(1, sinkStarts())
        assertTrue(ends.isEmpty())
        assertFalse(p.isPlaying)
    }

    @Test
    fun aNewPromptReplacesOneThatWaitsForItsSecondTry() {
        navStartOk = false
        val p = player()
        val ends = ArrayList<String>()
        p.play(::request) { ends += "old" }
        navStartOk = true
        p.play(::request) { ends += "new" }
        runDelayed() // the second try of the old prompt must not start anything
        assertEquals(2, sinkStarts())
        sinks.last().listener!!.onCompleted()
        pump()
        assertEquals(listOf("new"), ends)
    }

    @Test
    fun anErrorBeforeAnythingWasHeardRestartsThePromptOnTheNavigationStream() {
        val p = player()
        val ends = ArrayList<PromptEnded>()
        p.play(::request) { ends += it }
        val generation = p.generation
        sinks[0].listener!!.onError("write error -6", 0)
        pump()
        assertEquals(1, sinks[0].released)
        assertEquals(listOf(PromptPlayer.RETRY_DELAY_MS), delayed.map { it.first })
        assertTrue(ends.isEmpty() && p.isPlaying)
        runDelayed()
        assertEquals(2, sinks.size)
        assertEquals(PromptOutputMode.NAV, sinks[1].mode)
        assertEquals(generation, p.generation) // the same prompt
        assertTrue(ends.isEmpty()) // not ended yet: the second track plays it
        // A late report of the first track changes nothing
        sinks[0].listener!!.onCompleted()
        pump()
        assertTrue(ends.isEmpty())
        sinks[1].listener!!.onCompleted()
        pump()
        assertEquals(listOf(PromptEnded(PromptOutputMode.NAV, true)), ends)
    }

    @Test
    fun aSecondErrorEndsThePromptInsteadOfTryingForever() {
        val p = player()
        val ends = ArrayList<PromptEnded>()
        p.play(::request) { ends += it }
        sinks[0].listener!!.onError("x", 0)
        pump()
        runDelayed()
        sinks[1].listener!!.onError("x", 0)
        pump()
        assertEquals(listOf(PromptEnded(PromptOutputMode.NAV, false)), ends)
        assertTrue(delayed.isEmpty())
        assertFalse(p.isPlaying)
        assertEquals(2, sinks.size)
    }

    @Test
    fun anErrorAfterSomethingWasHeardEndsThePromptWithoutRepeatingIt() {
        val p = player()
        val ends = ArrayList<PromptEnded>()
        p.play(::request) { ends += it }
        sinks[0].listener!!.onError("dead object", 5000)
        pump()
        assertEquals(1, sinks.size)
        assertTrue(delayed.isEmpty())
        assertEquals(listOf(PromptEnded(PromptOutputMode.NAV, false)), ends)
    }

    @Test
    fun volumeGoesToTheSinkThatPlays() {
        val p = player()
        p.setVolume(0.5f) // nothing plays: ignored
        p.play(::request) {}
        p.setVolume(0.4f)
        assertEquals(0.4f, sinks.single().vol, 0f)
    }

    @Test
    fun aPauseDuringTheWaitForTheSecondTryHoldsTheTrackThatStartsThen() {
        navStartOk = false
        val p = player()
        p.play(::request) {}
        p.pause()
        navStartOk = true
        runDelayed()
        assertEquals(listOf("NAV.start", "NAV.release", "NAV.start", "NAV.pause"), log.filter { it.startsWith("NAV.") })
        p.resume()
        assertEquals("NAV.resume", log.last())
    }

    @Test
    fun generationChangesWithEveryPrompt() {
        val p = player()
        val g0 = p.generation
        p.play(::request) {}
        val g1 = p.generation
        p.play(::request) {}
        assertTrue(g1 > g0 && p.generation > g1)
    }

    @Test
    fun theNavigationStreamIsTheOnlyOutputAndAnOldStoredChoiceReadsAsIt() {
        assertEquals(listOf(PromptOutputMode.NAV), PromptOutputMode.entries.toList())
        assertEquals(PromptOutputMode.NAV, PromptOutputMode.fromKey("nav"))
        assertEquals(PromptOutputMode.NAV, PromptOutputMode.fromKey(null))
        assertEquals(PromptOutputMode.NAV, PromptOutputMode.fromKey("junk"))
        // What the removed setting "Prompt output: BASS (old)" stored
        assertEquals(PromptOutputMode.NAV, PromptOutputMode.fromKey("bass"))
        assertEquals("nav", PromptOutputMode.NAV.key)
    }

    // ---- Start rule on the navigation stream: no wake pre-roll, short lead-in ----

    private fun start(lead: Int, pad: Int, wait: Boolean = false) = PromptStartRule.Start(lead, pad, wait)

    @Test
    fun navLeadInIsShortAndNeverTheColdOneOrAWakePreRoll() {
        // Cold path without trip: 500 ms lead-in, readiness wait, and the wake rule would make it 800 ms
        val cold = NavStreamStart.decide(start(AnnouncementPlanner.COLD_LEAD_IN_MS, 0, wait = true))
        assertEquals(NavStreamStart.MAX_LEAD_MS, cold.leadMs)
        assertFalse(cold.waitForReady)
        assertFalse(cold.wake)
        // Warm: the existing short lead-in
        assertEquals(AnnouncementPlanner.LEAD_IN_MS, NavStreamStart.decide(start(AnnouncementPlanner.LEAD_IN_MS, 0)).leadMs)
        // A follow-up prompt that had no lead-in still gets enough for the AudioTrack to run
        assertEquals(NavStreamStart.MIN_LEAD_MS, NavStreamStart.decide(start(0, 0)).leadMs)
        assertTrue(NavStreamStart.MIN_LEAD_MS in 100..150 && NavStreamStart.MAX_LEAD_MS in 100..150)
    }

    @Test
    fun navKeepsTheMusicDuckPad() {
        val s = NavStreamStart.decide(start(0, MusicDuck.PAD_MS))
        assertEquals(MusicDuck.PAD_MS, s.padMs)
        assertEquals(0, s.leadMs) // the track starts while the music ramps down
        assertFalse(s.wake)
    }

    @Test
    fun navNeverAddsTheWakePreRollEvenAfterALongSilence() {
        // What the wake rule would make of the same start
        val bass = PathWake.apply(start(AnnouncementPlanner.LEAD_IN_MS, 0), silentMs = 240_000, soundRunMs = 2_500, audioLagMs = 0)
        assertTrue(bass.wake)
        assertEquals(PathWake.DEFAULT_MS, bass.leadMs)
        val nav = NavStreamStart.decide(start(AnnouncementPlanner.LEAD_IN_MS, 0))
        assertFalse(nav.wake)
        assertTrue(nav.leadMs + nav.padMs <= NavStreamStart.MAX_LEAD_MS)
    }

    @Test
    fun coldNavStreamGetsLongerLeadAndOpenWait() {
        assertTrue(NavStreamStart.isCold(null))
        assertTrue(NavStreamStart.isCold(NavStreamStart.COLD_AFTER_MS + 1))
        assertFalse(NavStreamStart.isCold(5_000))
        val cold = NavStreamStart.decide(start(AnnouncementPlanner.LEAD_IN_MS, 0), cold = true)
        assertEquals(NavStreamStart.COLD_LEAD_MS, cold.leadMs)
        assertFalse(cold.waitForReady || cold.wake)
        assertEquals(AnnouncementPlanner.LEAD_IN_MS, NavStreamStart.decide(start(AnnouncementPlanner.LEAD_IN_MS, 0), cold = false).leadMs)
        assertEquals(
            NavStreamStart.COLD_OPEN_MS + NavStreamStart.COLD_LEAD_MS - AnnouncementPlanner.LEAD_IN_MS,
            NavStreamStart.extraStartDelayMs(ownMusic = false, cold = true),
        )
    }

    @Test
    fun coldNextToOwnMusicCountsThePadIntoTheColdLeadAndHasNoOpenWait() {
        val pad = MusicDuck.PAD_MS
        assertTrue(pad in NavStreamStart.MIN_LEAD_MS until NavStreamStart.COLD_LEAD_MS)
        val s = NavStreamStart.decide(start(0, pad), cold = true)
        assertEquals(pad, s.padMs)
        assertEquals(NavStreamStart.COLD_LEAD_MS - pad, s.leadMs)
        assertEquals(NavStreamStart.COLD_LEAD_MS, s.leadMs + s.padMs) // 400 ms before the words, not 670
        // A pad longer than the cold lead stays alone
        assertEquals(0, NavStreamStart.decide(start(0, NavStreamStart.COLD_LEAD_MS + 50), cold = true).leadMs)
        // Warm with a pad: untouched
        assertEquals(0, NavStreamStart.decide(start(0, pad), cold = false).leadMs)
        // The open wait only with a requested focus; the estimate for the announce distances follows
        assertEquals(NavStreamStart.COLD_OPEN_MS, NavStreamStart.coldOpenWaitMs(true))
        assertEquals(0, NavStreamStart.coldOpenWaitMs(false))
        assertEquals(
            NavStreamStart.COLD_LEAD_MS - AnnouncementPlanner.LEAD_IN_MS,
            NavStreamStart.extraStartDelayMs(ownMusic = true, cold = true, focusRequested = false),
        )
        assertEquals(
            NavStreamStart.COLD_OPEN_MS + NavStreamStart.COLD_LEAD_MS - AnnouncementPlanner.LEAD_IN_MS,
            NavStreamStart.extraStartDelayMs(ownMusic = true, cold = true, focusRequested = true),
        )
    }

    @Test
    fun navDoesNotMoveTheAnnounceDistancesButTheDuckPad() {
        assertEquals(0, NavStreamStart.extraStartDelayMs(ownMusic = false))
        assertEquals(MusicDuck.PAD_MS - AnnouncementPlanner.LEAD_IN_MS, NavStreamStart.extraStartDelayMs(ownMusic = true))
        // The wake rule itself is unchanged (no prompt uses it any more)
        assertEquals(650, PathWake.extraStartDelayMs(null, null, 0, ownMusic = false))
    }

    // ---- Played spans, buffer, formats ----

    @Test
    fun playedSpanEndsAtTheNowWhenItEndedByItselfElseAtThePosition() {
        assertEquals(5000L, PlayedSpan.endMs(1000, 5000, -1, 22050))
        assertEquals(2000L, PlayedSpan.endMs(1000, 5000, 22050, 22050)) // 1 s played
        assertEquals(5000L, PlayedSpan.endMs(1000, 5000, 220500, 22050)) // never later than now
        assertEquals(5000L, PlayedSpan.endMs(1000, 5000, 100, 0))
        // Cut before the first word: the end is before the start of the words
        assertTrue(PlayedSpan.endMs(1000, 1100, 0, 22050) <= 1000)
    }

    @Test
    fun trackBufferHasHeadroomAndWholeFrames() {
        val rate = 22050
        // 400 ms of mono float
        assertEquals(rate * 400 / 1000 * 4, NavTrackFormat.bufferBytes(0, rate, 4))
        // A device that needs a lot: four times its minimum
        assertEquals(40_000 * 4, NavTrackFormat.bufferBytes(40_000, rate, 4))
        // Never below what was asked for from the device, always whole frames
        val b = NavTrackFormat.bufferBytes(1234, 16000, 2)
        assertEquals(0, b % 2)
        assertTrue(b >= 1234 * 4 || b >= 16000 * 400 / 1000 * 2)
        assertTrue(NavTrackFormat.sliceFrames(b, 2) in 1..(b / 2))
        assertEquals(1, NavTrackFormat.sliceFrames(2, 2))
    }

    @Test
    fun pcm16ConversionClipsAndSurvivesNan() {
        val src = floatArrayOf(0f, 1f, -1f, 2f, -3f, Float.NaN, 0.5f)
        val dst = ShortArray(7)
        NavTrackFormat.toPcm16(src, 0, 7, dst)
        assertEquals(listOf<Short>(0, 32767, -32767, 32767, -32767, 0, 16384), dst.toList())
        val part = ShortArray(2)
        NavTrackFormat.toPcm16(src, 5, 2, part)
        assertEquals(listOf<Short>(0, 16384), part.toList())
    }

    @Test
    fun logLineSaysTheOutput() {
        val nav = AnnounceLog.line(AnnouncementRoute.MIX_ALONE, false, null, null, null, 10, true, 150, 1500, PromptPriority.ROUTINE, "Turn right", out = "nav")
        assertTrue(nav, nav.contains(" prio=ROUTINE out=nav "))
        assertFalse(AnnounceLog.line(AnnouncementRoute.SYSTEM_VOICE, false, null, null, null, null, null, 0, 0, PromptPriority.ROUTINE, "x").contains("out="))
    }

    @Test
    fun idleNavStreamGetsLongerLeadButNotWithMusicPadOrWhileWarm() {
        assertTrue(NavStreamStart.isIdle(null))
        assertTrue(NavStreamStart.isIdle(NavStreamStart.IDLE_AFTER_MS + 1))
        assertFalse(NavStreamStart.isIdle(NavStreamStart.IDLE_AFTER_MS))
        assertFalse(NavStreamStart.isIdle(800))
        assertEquals(NavStreamStart.IDLE_LEAD_MS, NavStreamStart.decide(start(AnnouncementPlanner.LEAD_IN_MS, 0), idle = true).leadMs)
        assertEquals(AnnouncementPlanner.LEAD_IN_MS, NavStreamStart.decide(start(AnnouncementPlanner.LEAD_IN_MS, 0), idle = false).leadMs)
        assertEquals(0, NavStreamStart.decide(start(0, MusicDuck.PAD_MS), idle = true).leadMs)
        assertEquals(NavStreamStart.COLD_LEAD_MS, NavStreamStart.decide(start(AnnouncementPlanner.LEAD_IN_MS, 0), cold = true, idle = true).leadMs)
        assertTrue(NavStreamStart.IDLE_LEAD_MS in 200..300 && NavStreamStart.IDLE_LEAD_MS < NavStreamStart.COLD_LEAD_MS)
        assertEquals(NavStreamStart.IDLE_LEAD_MS - AnnouncementPlanner.LEAD_IN_MS, NavStreamStart.extraStartDelayMs(ownMusic = false, idle = true))
        assertEquals(MusicDuck.PAD_MS - AnnouncementPlanner.LEAD_IN_MS, NavStreamStart.extraStartDelayMs(ownMusic = true, idle = true))
    }

    @Test
    fun promptBoostIsFullAboveZeroAndTheVolumeIsAppliedOnce() {
        assertEquals(0, PromptLevel.boostMb(0f))
        assertEquals(0, PromptLevel.boostMb(-1f))
        assertEquals(0, PromptLevel.boostMb(Float.NaN))
        assertEquals(200, PromptLevel.boostMb(1f))
        assertEquals(PromptLevel.MAX_BOOST_MB, PromptLevel.boostMb(1f))
        assertEquals(PromptLevel.MAX_BOOST_MB, PromptLevel.boostMb(5f))
        // The volume setting is the track volume only (50 % = -6 dB): the boost does not shrink with it
        assertEquals(PromptLevel.MAX_BOOST_MB, PromptLevel.boostMb(0.5f))
        assertTrue(PromptLevel.MAX_BOOST_MB <= PromptLevel.HARD_CAP_MB)
        assertEquals(PromptLevel.boostMb(0.3f), PromptLevel.boostMb(0.6f))
    }
}
