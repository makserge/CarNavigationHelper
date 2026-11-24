package com.smsoft.carnavigationhelper.audio

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin

class VoiceChainTest {

    private val rate = 24_000

    // A "word": a 300 Hz tone with a 3 kHz part, [ms] long at [amp]
    private fun word(ms: Int, amp: Double): FloatArray = FloatArray(rate * ms / 1000) { i ->
        val t = i.toDouble() / rate
        (amp * (0.8 * sin(2 * PI * 300 * t) + 0.2 * sin(2 * PI * 3000 * t))).toFloat()
    }

    private fun silence(ms: Int) = FloatArray(rate * ms / 1000)

    private fun join(vararg parts: FloatArray): FloatArray = parts.fold(FloatArray(0)) { acc, p -> acc + p }

    @Test
    fun theHighPassCutsRumbleAndKeepsTheVoice() {
        val c = VoiceFilters.highPass(80.0, 0.707, rate)
        assertEquals(-3.0, Biquad.magnitudeDb(c, 80.0, rate), 0.2)
        assertTrue(Biquad.magnitudeDb(c, 30.0, rate) < -15.0)
        assertEquals(0.0, Biquad.magnitudeDb(c, 1000.0, rate), 0.1)
        // Not usable at a tiny rate: no filter rather than a broken one
        assertTrue(VoiceFilters.highPass(80.0, 0.707, 100).isIdentity)
    }

    @Test
    fun thePresenceLiftIsGentle() {
        val p = VoiceChainParams()
        assertTrue(p.presenceDb in 2.0..3.0)
        val c = Biquad.peaking(p.presenceHz, p.presenceDb, p.presenceQ, rate)
        assertEquals(p.presenceDb, Biquad.magnitudeDb(c, p.presenceHz, rate), 0.05)
        assertTrue(abs(Biquad.magnitudeDb(c, 300.0, rate)) < 0.5)
    }

    @Test
    fun aQuietPromptIsRaisedToTheTargetLevelWithoutClipping() {
        val quiet = Pcm(join(silence(300), word(600, 0.02), silence(150), word(500, 0.03), silence(400)), rate)
        val out = VoiceChain.process(quiet)
        assertEquals(VoiceChainParams().targetActiveRmsDb, VoiceChain.activeRmsDb(out.samples, rate), 1.5)
        assertTrue(VoiceChain.peak(out.samples) < 1f)
    }

    @Test
    fun aLoudPromptIsLoweredToTheSameLevelAndNeverReachesFullScale() {
        val loud = Pcm(join(word(600, 0.99), silence(100), word(400, 0.99)), rate)
        val out = VoiceChain.process(loud)
        assertEquals(VoiceChainParams().targetActiveRmsDb, VoiceChain.activeRmsDb(out.samples, rate), 1.5)
        assertTrue(VoiceChain.peak(out.samples) <= 0.96f)
    }

    @Test
    fun theCompressorBringsAQuietWordCloserToALoudOne() {
        val input = join(word(500, 0.5), silence(100), word(500, 0.05))
        val out = VoiceChain.process(Pcm(input, rate)).samples
        // Before: 20 dB apart. After: the quiet word must be clearly closer
        val loudPart = out.copyOfRange(rate * 100 / 1000, rate * 450 / 1000)
        val quietPart = out.copyOfRange(out.size - rate * 500 / 1000, out.size - rate * 200 / 1000)
        val gap = VoiceFilters.rmsDb(loudPart) - VoiceFilters.rmsDb(quietPart)
        assertTrue("gap $gap dB", gap < 20.0 && gap > 5.0)
    }

    @Test
    fun theEnginePaddingIsTrimmed() {
        val input = Pcm(join(silence(400), word(500, 0.3), silence(600)), rate)
        val out = VoiceChain.process(input)
        val p = VoiceChainParams()
        val expectedMs = 500 + p.keepLeadMs + p.keepTailMs
        assertEquals(expectedMs.toDouble(), out.durationMs.toDouble(), 15.0)
    }

    @Test
    fun silenceStaysSilence() {
        assertEquals(0, VoiceChain.process(Pcm(silence(500), rate)).samples.size)
        assertEquals(0, VoiceChain.process(Pcm(FloatArray(0), rate)).samples.size)
    }

    @Test
    fun theUserGainIsLimitedAndTheLeadInIsSilence() {
        val prompt = VoiceChain.process(Pcm(word(500, 0.5), rate))
        val out = VoiceChain.playback(prompt, gainDb = 12.0, leadInMs = 500)
        assertEquals(rate / 2 + prompt.samples.size, out.size)
        assertTrue(out.copyOfRange(0, rate / 2).all { it == 0f })
        assertTrue(VoiceChain.peak(out) < 1f)
        // Louder than without gain
        val plain = VoiceChain.playback(prompt, gainDb = 0.0, leadInMs = 0)
        assertTrue(VoiceFilters.rmsDb(out.copyOfRange(rate / 2, out.size)) > VoiceFilters.rmsDb(plain) + 3.0)
    }

    @Test
    fun wavRoundTripAndEngineFormats() {
        val pcm = Pcm(floatArrayOf(0f, 0.5f, -0.5f, 0.25f), 22_050)
        val back = Wav.parse(Wav.encode16(pcm))
        assertNotNull(back)
        assertEquals(22_050, back!!.sampleRate)
        assertEquals(4, back.samples.size)
        assertEquals(0.5f, back.samples[1], 1e-3f)
        assertEquals(-0.5f, back.samples[2], 1e-3f)
        assertNull(Wav.parse(ByteArray(10)))
        assertNull(Wav.parse("RIFF0000WAVEjunk".toByteArray()))
    }

    @Test
    fun aStreamedWavWithoutSizeIsReadToTheEnd() {
        val bytes = Wav.encode16(Pcm(floatArrayOf(0.1f, 0.2f, 0.3f), 16_000))
        // The data size field left at 0, as an engine that streams the file may do
        bytes[40] = 0; bytes[41] = 0; bytes[42] = 0; bytes[43] = 0
        assertEquals(3, Wav.parse(bytes)?.samples?.size)
    }
}
