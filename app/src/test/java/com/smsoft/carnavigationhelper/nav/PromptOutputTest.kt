package com.smsoft.carnavigationhelper.nav

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PromptOutputTest {

    /** A sink that records what happens to it; the test finishes it by hand. */
    private class FakeSink(override val mode: PromptOutputMode, val startOk: Boolean = true, val log: MutableList<String>) : PromptSink {
        var listener: PromptSink.Listener? = null
        var samples: FloatArray? = null
        var vol = -1f
        var frames = -1L
        var cancelFade = -1
        var released = 0

        override fun start(samples: FloatArray, sampleRate: Int, volume: Float, listener: PromptSink.Listener): Boolean {
            log += "$mode.start"
            if (!startOk) return false
            this.listener = listener
            this.samples = samples
            this.vol = volume
            return true
        }

        override fun pause() { log += "$mode.pause" }
        override fun resume() { log += "$mode.resume" }
        override fun setVolume(volume: Float) { this.vol = volume; log += "$mode.volume" }
        override fun positionFrames(): Long = frames
        override fun cancel(fadeMs: Int) { cancelFade = fadeMs; log += "$mode.cancel" }
        override fun release() { released++; log += "$mode.release" }
    }

    private val log = ArrayList<String>()
    private val sinks = ArrayList<FakeSink>()
    private val queue = ArrayDeque<() -> Unit>()
    private var navStartOk = true
    private var bassStartOk = true
    private var createFails = false

    private fun player() = PromptPlayer(
        create = { out ->
            if (createFails && out == PromptOutputMode.NAV) throw IllegalStateException("no track")
            FakeSink(out, if (out == PromptOutputMode.NAV) navStartOk else bassStartOk, log).also { sinks += it }
        },
        post = { queue.addLast(it) },
        log = { log += "log:$it" },
    )

    private fun pump() { while (queue.isNotEmpty()) queue.removeFirst()() }

    private fun request(out: PromptOutputMode) = PromptRequest(FloatArray(if (out == PromptOutputMode.NAV) 10 else 20), 22050, 1f)

    @Test
    fun navIsTheDefaultAndPlaysTheNavRequest() {
        val p = player()
        assertEquals(PromptOutputMode.NAV, p.mode)
        val started = p.play(::request) {}!!
        assertEquals(PromptOutputMode.NAV, started.out)
        assertNull(started.fallbackReason)
        assertEquals(10, sinks.single().samples!!.size)
        assertTrue(p.isPlaying)
    }

    @Test
    fun settingBassPlaysTheBassRequestWithoutTryingNav() {
        val p = player()
        p.setMode(PromptOutputMode.BASS)
        val started = p.play(::request) {}!!
        assertEquals(PromptOutputMode.BASS, started.out)
        assertEquals(listOf("BASS.start"), log)
        assertEquals(20, sinks.single().samples!!.size)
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

    @Test
    fun navInitFailureFallsBackToBassWithTheBassRequestAndStaysThere() {
        navStartOk = false
        val p = player()
        val started = p.play(::request) {}!!
        assertEquals(PromptOutputMode.BASS, started.out)
        assertEquals("nav-init-failed", started.fallbackReason)
        // The failed sink was released and the BASS request (wake pre-roll) is what plays
        assertEquals(20, sinks[1].samples!!.size)
        assertEquals(1, sinks[0].released)
        assertEquals(PromptOutputMode.BASS, p.effectiveMode())
        // The next prompt goes straight to BASS and says why
        p.stop(0)
        log.clear()
        val next = p.play(::request) {}!!
        assertEquals(PromptOutputMode.BASS, next.out)
        assertEquals("nav-init-failed", next.fallbackReason)
        assertTrue(log.contains("BASS.start"))
        assertFalse(log.contains("NAV.start"))
    }

    @Test
    fun aTrackThatCannotBeCreatedFallsBackToo() {
        createFails = true
        val p = player()
        assertEquals(PromptOutputMode.BASS, p.play(::request) {}!!.out)
    }

    @Test
    fun noOutputAtAllGivesNullSoTheSystemVoiceSpeaks() {
        navStartOk = false
        bassStartOk = false
        val p = player()
        assertNull(p.play(::request) {})
        assertFalse(p.isPlaying)
        // BASS alone refusing is the same
        val q = player()
        q.setMode(PromptOutputMode.BASS)
        assertNull(q.play(::request) {})
    }

    @Test
    fun changingTheSettingGivesTheNavStreamAnotherChance() {
        navStartOk = false
        val p = player()
        p.play(::request) {}
        assertEquals(PromptOutputMode.BASS, p.effectiveMode())
        p.setMode(PromptOutputMode.NAV)
        assertEquals(PromptOutputMode.NAV, p.effectiveMode())
    }

    @Test
    fun anErrorBeforeAnythingWasHeardRestartsThePromptOnBass() {
        val p = player()
        val ends = ArrayList<PromptEnded>()
        p.play(::request) { ends += it }
        sinks[0].listener!!.onError("write error -6", 0)
        pump()
        assertEquals(2, sinks.size)
        assertEquals(PromptOutputMode.BASS, sinks[1].mode)
        assertEquals(20, sinks[1].samples!!.size)
        assertTrue(ends.isEmpty()) // not ended yet: BASS plays it
        sinks[1].listener!!.onCompleted()
        pump()
        assertEquals(listOf(PromptEnded(PromptOutputMode.BASS, true)), ends)
        assertEquals(PromptOutputMode.BASS, p.effectiveMode())
    }

    @Test
    fun anErrorAfterSomethingWasHeardEndsThePromptWithoutRepeatingIt() {
        val p = player()
        val ends = ArrayList<PromptEnded>()
        p.play(::request) { ends += it }
        sinks[0].listener!!.onError("dead object", 5000)
        pump()
        assertEquals(1, sinks.size)
        assertEquals(listOf(PromptEnded(PromptOutputMode.NAV, false)), ends)
    }

    @Test
    fun anErrorAndThenBassRefusingEndsThePrompt() {
        bassStartOk = false
        val p = player()
        val ends = ArrayList<PromptEnded>()
        p.play(::request) { ends += it }
        sinks[0].listener!!.onError("x", 0)
        pump()
        assertEquals(listOf(PromptEnded(PromptOutputMode.NAV, false)), ends)
        assertFalse(p.isPlaying)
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
    fun generationChangesWithEveryPrompt() {
        val p = player()
        val g0 = p.generation
        p.play(::request) {}
        val g1 = p.generation
        p.play(::request) {}
        assertTrue(g1 > g0 && p.generation > g1)
    }

    @Test
    fun modeKeysRoundTripAndUnknownIsNav() {
        PromptOutputMode.entries.forEach { assertEquals(it, PromptOutputMode.fromKey(it.key)) }
        assertEquals(PromptOutputMode.NAV, PromptOutputMode.fromKey(null))
        assertEquals(PromptOutputMode.NAV, PromptOutputMode.fromKey("junk"))
        assertEquals("nav", PromptOutputMode.NAV.key)
        assertEquals("bass", PromptOutputMode.BASS.key)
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
        // What the BASS output does for the same prompt
        val bass = PathWake.apply(start(AnnouncementPlanner.LEAD_IN_MS, 0), silentMs = 240_000, soundRunMs = 2_500, audioLagMs = 0)
        assertTrue(bass.wake)
        assertEquals(PathWake.DEFAULT_MS, bass.leadMs)
        val nav = NavStreamStart.decide(start(AnnouncementPlanner.LEAD_IN_MS, 0))
        assertFalse(nav.wake)
        assertTrue(nav.leadMs + nav.padMs <= NavStreamStart.MAX_LEAD_MS)
    }

    @Test
    fun navDoesNotMoveTheAnnounceDistancesButTheDuckPad() {
        assertEquals(0, NavStreamStart.extraStartDelayMs(ownMusic = false))
        assertEquals(MusicDuck.PAD_MS - AnnouncementPlanner.LEAD_IN_MS, NavStreamStart.extraStartDelayMs(ownMusic = true))
        // The BASS output keeps its pre-roll delay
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
        val bass = AnnounceLog.line(AnnouncementRoute.MIX_ALONE, false, null, null, null, 10, true, 800, 1500, PromptPriority.ROUTINE, "Turn right", out = "bass")
        assertTrue(bass.contains(" out=bass "))
        assertFalse(AnnounceLog.line(AnnouncementRoute.SYSTEM_VOICE, false, null, null, null, null, null, 0, 0, PromptPriority.ROUTINE, "x").contains("out="))
    }
}
