package com.smsoft.carnavigationhelper.audio

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

class MusicSoundTest {

    // ---- Filter maths ----

    @Test
    fun eachBandReachesItsGainAtItsCentre() {
        for (rate in listOf(44_100, 48_000)) {
            for (freq in Equalizer.FREQUENCIES_HZ) {
                for (gain in listOf(-12.0, -6.0, 3.0, 12.0)) {
                    val c = Biquad.peaking(freq, gain, Equalizer.Q, rate)
                    assertEquals("$freq Hz at $rate, $gain dB", gain, Biquad.magnitudeDb(c, freq, rate), 0.01)
                }
            }
        }
    }

    @Test
    fun aBandLeavesFrequenciesFarAwayAlone() {
        val c = Biquad.peaking(1000.0, 12.0, Equalizer.Q, 48_000)
        assertTrue(abs(Biquad.magnitudeDb(c, 31.0, 48_000)) < 0.5)
        assertTrue(abs(Biquad.magnitudeDb(c, 16_000.0, 48_000)) < 0.5)
        // One octave away it is clearly lower than at the centre
        assertTrue(Biquad.magnitudeDb(c, 2000.0, 48_000) < 9.5)
    }

    @Test
    fun flatIsUnityEverywhere() {
        for (freq in listOf(20.0, 31.0, 100.0, 1000.0, 5000.0, 16_000.0, 20_000.0)) {
            assertEquals(0.0, Biquad.responseDb(Equalizer.FLAT, freq, 44_100), 1e-9)
        }
        assertTrue(Biquad.peaking(1000.0, 0.0, Equalizer.Q, 44_100).isIdentity)
    }

    @Test
    fun aBandTooCloseToNyquistIsLeftOut() {
        assertFalse(Biquad.usable(16_000.0, 22_050))
        assertTrue(Biquad.peaking(16_000.0, 12.0, Equalizer.Q, 22_050).isIdentity)
        assertTrue(Biquad.usable(16_000.0, 44_100))
    }

    // ---- Gain, balance, limiter ----

    @Test
    fun gainConversions() {
        assertEquals(1.0, Gain.linear(0.0), 1e-12)
        assertEquals(1.9953, Gain.linear(6.0), 1e-4)
        assertEquals(12.0, Gain.db(Gain.linear(12.0)), 1e-9)
    }

    @Test
    fun balanceCentreKeepsBothSidesAtFullLevel() {
        assertEquals(1.0 to 1.0, Balance.gains(0.0))
        assertEquals(1.0 to 1.0, Balance.gains(Double.NaN))
    }

    @Test
    fun balanceLowersOnlyTheOtherSideWithTheCosineLaw() {
        val (l, r) = Balance.gains(0.5)
        assertEquals(cos(PI / 4), l, 1e-9)
        assertEquals(1.0, r, 0.0)
        val (l2, r2) = Balance.gains(-0.5)
        assertEquals(1.0, l2, 0.0)
        assertEquals(cos(PI / 4), r2, 1e-9)
        assertEquals(0.0, Balance.gains(1.0).first, 1e-9)
        assertEquals(0.0, Balance.gains(-1.0).second, 1e-9)
        // Out of range is clamped, and the fade is monotonic
        assertEquals(Balance.gains(1.0), Balance.gains(3.0))
        var last = 1.0
        for (i in 0..20) {
            val left = Balance.gains(i / 20.0).first
            assertTrue(left <= last + 1e-12)
            last = left
        }
    }

    @Test
    fun softClipIsTransparentBelowTheKneeAndNeverReachesFullScale() {
        assertEquals(0.5, PeakLimiter.softClip(0.5), 0.0)
        assertEquals(-0.9, PeakLimiter.softClip(-0.9), 0.0)
        for (x in listOf(0.96, 1.0, 1.5, 4.0, 100.0, 1e9)) {
            val y = PeakLimiter.softClip(x)
            assertTrue("$x -> $y", y < 1.0 && y > PeakLimiter.KNEE)
            assertEquals(-y, PeakLimiter.softClip(-x), 0.0)
        }
        assertTrue(PeakLimiter.softClip(1.2) > PeakLimiter.softClip(1.0))
        assertEquals(0.0, PeakLimiter.softClip(Double.NaN), 0.0)
    }

    @Test
    fun limiterNeverExceedsFullScaleWithMaximumBoost() {
        val rate = 44_100
        val p = MusicSoundProcessor(rate, 2)
        p.target = MusicSound(gainDb = 12.0, bandsDb = List(10) { 12.0 })
        val frames = 1024
        var max = 0.0
        var phase = 0.0
        repeat(200) {
            val buf = FloatArray(frames * 2)
            for (f in 0 until frames) {
                // Full-scale square-ish signal plus a bass sine: the worst case for a boost
                val v = (sin(phase) + 0.5 * sin(phase * 0.05)).coerceIn(-1.0, 1.0).toFloat()
                phase += 2 * PI * 440 / rate
                buf[2 * f] = v
                buf[2 * f + 1] = -v
            }
            p.process(buf, frames)
            for (x in buf) max = maxOf(max, abs(x.toDouble()))
        }
        assertTrue("peak $max", max <= PeakLimiter.THRESHOLD + 1e-6)
        assertTrue(max < 1.0)
    }

    @Test
    fun limiterGainRecoversAfterAPeak() {
        val l = PeakLimiter(1000)
        assertEquals(PeakLimiter.THRESHOLD / 2.0, l.gainFor(2.0), 1e-12)
        var g = 0.0
        repeat(2000) { g = l.gainFor(0.1) }
        assertTrue(g > 0.99)
    }

    // ---- The processor ----

    private fun sine(freq: Double, rate: Int, frames: Int, channels: Int, amp: Double, start: Int = 0) =
        FloatArray(frames * channels) { i -> (amp * sin(2 * PI * freq * ((start + i / channels).toDouble()) / rate)).toFloat() }

    @Test
    fun flatZeroGainCentreIsBitTransparent() {
        val p = MusicSoundProcessor(48_000, 2)
        p.target = MusicSound(gainDb = 0.0, balance = 0.0, eqEnabled = true, bandsDb = Equalizer.FLAT)
        val input = sine(1000.0, 48_000, 512, 2, 0.5)
        val buf = input.copyOf()
        p.process(buf, 512)
        for (i in buf.indices) assertEquals(input[i], buf[i], 1e-7f)
    }

    @Test
    fun preampRaisesTheLevel() {
        val p = MusicSoundProcessor(48_000, 1)
        p.target = MusicSound(gainDb = 6.0, bandsDb = Equalizer.FLAT)
        val buf = FloatArray(256) { 0.1f }
        p.process(buf, 256)
        assertEquals(0.1 * Gain.linear(6.0), buf[255].toDouble(), 1e-6)
    }

    @Test
    fun fullLeftBalanceSilencesTheRightChannel() {
        val p = MusicSoundProcessor(48_000, 2)
        p.target = MusicSound(gainDb = 0.0, balance = -1.0)
        val buf = sine(500.0, 48_000, 256, 2, 0.3)
        val input = buf.copyOf()
        p.process(buf, 256)
        for (f in 0 until 256) {
            assertEquals(input[2 * f], buf[2 * f], 1e-7f)
            assertEquals(0f, buf[2 * f + 1], 1e-7f)
        }
    }

    @Test
    fun aBandBoostsItsFrequencyOnceSettled() {
        val rate = 48_000
        val p = MusicSoundProcessor(rate, 1)
        val bands = Equalizer.FLAT.toMutableList().also { it[5] = 6.0 } // 1 kHz
        p.target = MusicSound(gainDb = 0.0, bandsDb = bands)
        val block = 480
        var last = FloatArray(0)
        for (b in 0 until 200) { // 2 s: the band glides to its gain, then the filter settles
            last = sine(1000.0, rate, block, 1, 0.1, start = b * block)
            p.process(last, block)
        }
        val rms = sqrt(last.sumOf { it.toDouble() * it } / last.size)
        val expected = 0.1 / sqrt(2.0) * Gain.linear(6.0)
        assertEquals(expected, rms, expected * 0.04)
    }

    @Test
    fun aChangedGainGlidesInsteadOfJumping() {
        val p = MusicSoundProcessor(48_000, 1)
        p.target = MusicSound(gainDb = 0.0)
        val first = FloatArray(512) { 0.05f }
        p.process(first, 512)
        p.target = MusicSound(gainDb = 12.0)
        val buf = FloatArray(512) { 0.05f }
        p.process(buf, 512)
        var maxStep = abs(buf[0] - first[511])
        for (i in 1 until buf.size) maxStep = maxOf(maxStep, abs(buf[i] - buf[i - 1]))
        // A jump would be 0.05 * (3.98 - 1) = 0.15 in one sample
        assertTrue("step $maxStep", maxStep < 0.001f)
        assertEquals(0.05 * Gain.linear(12.0), buf[511].toDouble(), 1e-5)
    }

    @Test
    fun switchingTheEqualiserOffGlidesBackToFlat() {
        val rate = 48_000
        val p = MusicSoundProcessor(rate, 1)
        p.target = MusicSound(gainDb = 0.0, bandsDb = List(10) { 12.0 })
        repeat(100) { p.process(FloatArray(480) { 0.01f }, 480) }
        p.target = MusicSound(gainDb = 0.0, eqEnabled = false, bandsDb = List(10) { 12.0 })
        repeat(200) { p.process(FloatArray(480), 480) }
        val input = sine(200.0, rate, 480, 1, 0.2)
        val buf = input.copyOf()
        p.process(buf, 480)
        for (i in buf.indices) assertEquals(input[i], buf[i], 1e-6f)
    }

    // ---- Settings: presets, codec, limits ----

    @Test
    fun presetsHaveTenBandsInsideTheLimits() {
        for (preset in Equalizer.Preset.entries) {
            assertEquals(Equalizer.BAND_COUNT, preset.bands.size)
            assertTrue(preset.bands.all { it in Equalizer.MIN_DB..Equalizer.MAX_DB })
            assertEquals(preset, Equalizer.presetOf(preset.bands))
        }
        assertEquals(Equalizer.Preset.FLAT, Equalizer.presetOf(Equalizer.FLAT))
        assertNull(Equalizer.presetOf(List(10) { 1.0 }))
    }

    @Test
    fun bandsRoundTripThroughTheStoredText() {
        val bands = listOf(-12.0, -4.5, 0.0, 0.5, 3.0, 12.0, 1.0, -1.0, 2.5, -0.5)
        assertEquals(bands, Equalizer.decode(Equalizer.encode(bands)))
        assertEquals("-12.0,-4.5,0.0,0.5,3.0,12.0,1.0,-1.0,2.5,-0.5", Equalizer.encode(bands))
    }

    @Test
    fun badStoredTextGivesFlatAndValuesAreClamped() {
        assertEquals(Equalizer.FLAT, Equalizer.decode(null))
        assertEquals(Equalizer.FLAT, Equalizer.decode(""))
        assertEquals(Equalizer.FLAT, Equalizer.decode("1,2,3"))
        assertEquals(Equalizer.FLAT, Equalizer.decode("a,b,c,d,e,f,g,h,i,j"))
        assertEquals(listOf(12.0, -12.0) + List(8) { 0.0 }, Equalizer.decode("40,-40,0,0,0,0,0,0,0,0"))
        assertEquals(2.5, Equalizer.clampBand(2.4), 0.0)
        assertEquals(0.0, Equalizer.clampBand(Double.NaN), 0.0)
        assertEquals(10, Equalizer.normalize(listOf(1.0)).size)
    }

    @Test
    fun labelsAndValueTexts() {
        assertEquals(listOf("31", "62", "125", "250", "500", "1k", "2k", "4k", "8k", "16k"), Equalizer.FREQUENCIES_HZ.map(Equalizer::label))
        assertEquals("0", Equalizer.formatDb(0.0))
        assertEquals("+3", Equalizer.formatDb(3.0))
        assertEquals("-4.5", Equalizer.formatDb(-4.5))
        assertEquals("+12", Equalizer.formatDb(30.0))
    }

    @Test
    fun gainAndBalanceLimits() {
        assertEquals(9.0, MusicSoundRules.DEFAULT_GAIN_DB, 0.0)
        assertEquals(9.0, MusicSound().gainDb, 0.0)
        assertEquals(12.0, MusicSoundRules.clampGain(20.0), 0.0)
        assertEquals(0.0, MusicSoundRules.clampGain(-3.0), 0.0)
        assertEquals(9.0, MusicSoundRules.clampGain(Double.NaN), 0.0)
        assertEquals(-1.0, MusicSoundRules.balanceOf(-500), 0.0)
        assertEquals(0.25, MusicSoundRules.balanceOf(25), 0.0)
    }
}
