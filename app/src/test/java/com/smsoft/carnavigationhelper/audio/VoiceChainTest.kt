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
    fun theWakePreRollReplacesTheSilentLeadInAndLeavesThePromptAlone() {
        val prompt = VoiceChain.process(Pcm(word(500, 0.5), rate))
        val silent = VoiceChain.playback(prompt, gainDb = 12.0, leadInMs = 450)
        val woken = VoiceChain.playback(prompt, gainDb = 12.0, leadInMs = 450, wake = true)
        val lead = rate * 450 / 1000
        assertEquals(silent.size, woken.size)
        // The lead-in has a level now, at the level of the wake noise whatever the voice gain is
        val peak = VoiceChain.peak(woken.copyOfRange(0, lead))
        assertTrue(peak > WakeSignal.noisePeak * 0.7 && peak < WakeSignal.noisePeak * 1.1)
        // The words are the same samples
        assertTrue(silent.copyOfRange(lead, silent.size).contentEquals(woken.copyOfRange(lead, woken.size)))
        // A voice volume of 25 % is undone for the tone (it must reach the path at its level), not for the words
        val quiet = VoiceChain.playback(prompt, gainDb = 12.0, leadInMs = 450, wake = true, wakeGain = WakeSignal.gainFor(0.25f))
        val quietPeak = VoiceChain.peak(quiet.copyOfRange(0, lead))
        assertTrue(quietPeak > WakeSignal.noisePeak * 4 * 0.7 && quietPeak < WakeSignal.noisePeak * 4 * 1.1)
        assertTrue(silent.copyOfRange(lead, silent.size).contentEquals(quiet.copyOfRange(lead, quiet.size)))
        // Without a lead-in there is nothing to wake with
        assertTrue(VoiceChain.playback(prompt, 0.0, 0, wake = true).contentEquals(VoiceChain.playback(prompt, 0.0, 0)))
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

    // ---- Offline render of the whole voice chain: what the output gets, measured ----

    private fun speechLike(ms: Int, amp: Double): FloatArray = FloatArray(rate * ms / 1000) { i ->
        val t = i.toDouble() / rate
        // Syllables with a rising pitch and harmonics; it starts on a loud sample
        val env = 0.55 + 0.45 * sin(2 * PI * 5.5 * t + PI / 2)
        val f = 140.0 * (1 + 0.2 * t)
        (amp * env * (sin(2 * PI * f * t + 1.2) + 0.6 * sin(2 * PI * 2 * f * t) + 0.4 * sin(2 * PI * 3 * f * t) + 0.3 * sin(2 * PI * 17 * f * t))).toFloat()
    }

    @Test
    fun renderedChainNeverClipsHasNoDcAndStartsSoftly() {
        for (amp in listOf(0.05, 0.4, 1.5, 4.0)) {
            val raw = Pcm(join(silence(40), speechLike(1500, amp.coerceAtMost(0.6)), silence(200)), rate)
            val loud = Pcm(raw.samples.map { (it * (amp / 0.6)).toFloat().coerceIn(-1f, 1f) }.toFloatArray(), rate)
            for (gainDb in listOf(0.0, 6.0, 12.0)) {
                val prompt = VoiceChain.process(loud)
                val out = VoiceChain.playback(prompt, gainDb, leadInMs = 800, wake = true, wakeGain = 1f)
                val speech = out.copyOfRange(rate * 800 / 1000, out.size)
                val peak = VoiceChain.peak(speech)
                assertTrue("amp $amp gain $gainDb peak $peak", peak <= VoiceChain.CEILING + 1e-6)
                assertTrue(speech.none { abs(it) >= 0.95f })
                val mean = speech.sumOf { it.toDouble() } / speech.size
                assertTrue("dc $mean", abs(mean) < 0.002)
                assertTrue(abs(speech[0]) < 0.003f)
                assertTrue(VoiceChain.peak(speech.copyOfRange(0, rate * 2 / 1000)) < VoiceChain.peak(speech) * 0.6f)
            }
        }
    }

    @Test
    fun theStartOfSpeechThatHasNoEnginePaddingIsFadedToo() {
        // The engine begins on a loud sample (no padding): the first sample must still be near zero
        val prompt = VoiceChain.process(Pcm(speechLike(800, 0.5), rate))
        assertTrue(abs(prompt.samples[0]) < 0.003f)
    }

    @Test
    fun theLimiterBendsTheGainInsteadOfClippingAndLeavesQuietPromptsUntouched() {
        val x = FloatArray(rate) { i -> (0.3 * sin(2 * PI * 200 * i / rate)).toFloat() }
        for (i in 12_000 until 12_100) x[i] = (3.0 * sin(PI * (i - 12_000) / 100.0) * sin(2 * PI * 200 * i / rate)).toFloat()
        val ref = x.copyOf()
        VoiceChain.limit(x, rate, 0.0)
        assertTrue(VoiceChain.peak(x) <= VoiceChain.CEILING + 1e-6)
        // Far from the burst nothing changed
        assertEquals(ref[3000], x[3000], 1e-6f)
        assertEquals(ref[23_000], x[23_000], 1e-6f)
        // The gain moves in a ramp: no step between neighbouring samples beyond the signal's own slope
        var maxStep = 0f
        for (i in 11_800 until 12_400) maxStep = maxOf(maxStep, abs(x[i] - x[i - 1]))
        val ownSlope = 3.0 * 2 * PI * 200 / rate
        assertTrue("step $maxStep", maxStep < ownSlope * 1.2)
        val quiet = FloatArray(1000) { 0.2f * sin(it * 0.1f) }
        val q = quiet.copyOf()
        VoiceChain.limit(q, rate, 0.0)
        assertTrue(q.contentEquals(quiet))
    }

    @Test
    fun theWakePreRollEndsInAGuardBeforeTheFirstWordAndIsBroadband() {
        val prompt = VoiceChain.process(Pcm(join(silence(40), speechLike(800, 0.5)), rate))
        val lead = rate * 800 / 1000
        val out = VoiceChain.playback(prompt, 0.0, 800, wake = true)
        val guard = out.copyOfRange(lead - rate * 30 / 1000, lead)
        assertTrue(VoiceChain.peak(guard) <= KeepAliveSignal().peak.toFloat() * 1.01f)
        val mid = out.copyOfRange(rate * 250 / 1000, rate * 600 / 1000)
        var diffEnergy = 0.0
        var energy = 0.0
        for (i in 1 until mid.size) {
            diffEnergy += (mid[i] - mid[i - 1]).toDouble().let { it * it }
            energy += mid[i].toDouble() * mid[i]
        }
        assertTrue("diff/energy ${diffEnergy / energy}", diffEnergy / energy > 1.0)
        assertEquals(WakeSignal.NOISE_DB, VoiceFilters.rmsDb(mid), 1.0)
    }

    // Gain the limiter applied at each peak (the largest sample of every pitch period) of a periodic signal
    @Test
    fun theLimiterDoesNotFollowThePitchPulsesOfTheVoice() {
        val f0 = 120.0
        val x = FloatArray(rate) { i ->
            val t = i / rate.toDouble()
            (1.6 * (sin(2 * PI * f0 * t) + 0.5 * sin(2 * PI * 2 * f0 * t)) / 1.5).toFloat()
        }
        val ref = x.copyOf()
        VoiceChain.limit(x, rate, 0.0)
        val period = (rate / f0).toInt()
        val gains = ArrayList<Double>()
        var start = rate / 4
        while (start + period < rate * 3 / 4) {
            var k = start
            for (j in start until start + period) if (abs(ref[j]) > abs(ref[k])) k = j
            gains.add(abs(x[k].toDouble()) / abs(ref[k].toDouble()))
            start += period
        }
        // Held reduction: the gain at every pulse is the same within 1 dB, not recovering between pulses
        val spread = 20 * kotlin.math.log10(gains.max() / gains.min())
        assertTrue("gain spread over the pulses $spread dB", spread < 1.0)
        assertTrue(VoiceChain.peak(x) <= VoiceChain.CEILING + 1e-6)
    }

    // The default render: prompt chain + the +6 dB default user gain; the limiter must stay mostly out of the way
    @Test
    fun theDefaultGainOfSixDbDoesNotSquashTheVoice() {
        val prompt = VoiceChain.process(Pcm(join(silence(60), speechLike(2000, 0.5), silence(200)), rate))
        val before = prompt.samples
        val out = VoiceChain.playback(prompt, 6.0, leadInMs = 0)
        val g = Math.pow(10.0, 6.0 / 20.0)
        var reduced = 0
        var active = 0
        for (i in before.indices) {
            if (abs(before[i]) < 0.02f) continue
            active++
            val ratio = abs(out[i].toDouble()) / (abs(before[i]) * g)
            if (ratio < 0.7) reduced++ // more than 3 dB taken away
        }
        assertTrue("limited samples $reduced of $active", reduced < active * 0.02)
        val diff = VoiceChain.activeRmsDb(out, rate) - VoiceChain.activeRmsDb(before, rate)
        assertTrue("net gain $diff dB", diff > 5.0)
        assertTrue(VoiceChain.peak(out) <= VoiceChain.CEILING + 1e-6)
    }

    // ---- 2026-12-10: one loud click must not fool the normalisation ----

    @Test
    fun aFullScaleClickDoesNotMakeTheSpeechQuiet() {
        val click = FloatArray(rate * 20 / 1000) { if (it % 2 == 0) 0.95f else -0.95f }
        val raw = Pcm(join(silence(100), click, silence(300), speechLike(1200, 0.01), silence(200)), rate)
        val out = VoiceChain.processDetailed(raw)
        val target = VoiceChainParams().targetActiveRmsDb
        assertEquals(target, out.outputDb, 3.0)
        // The speech itself (after the click) is within 3 dB of the target
        val speech = out.pcm.samples.copyOfRange(out.pcm.samples.size / 3, out.pcm.samples.size)
        assertEquals(target, VoiceChain.activeRmsDb(speech, rate), 3.0)
        assertTrue(!out.levelLow())
    }

    @Test
    fun aResultMoreThanThreeDbUnderTheTargetIsNotCached() {
        val p = VoiceChainParams()
        val low = VoiceChain.Processed(Pcm(FloatArray(10), rate), -40.0, 10.0, p.targetActiveRmsDb - 3.5)
        val ok = VoiceChain.Processed(Pcm(FloatArray(10), rate), -40.0, 20.0, p.targetActiveRmsDb - 2.5)
        assertTrue(low.levelLow(p))
        assertTrue(!ok.levelLow(p))
        // Silence has no level: nothing to flag
        assertTrue(!VoiceChain.Processed(Pcm(FloatArray(0), rate), Double.NaN, 0.0, Double.NaN).levelLow(p))
    }
}
