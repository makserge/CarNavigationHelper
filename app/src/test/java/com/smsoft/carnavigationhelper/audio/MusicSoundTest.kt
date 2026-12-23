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

    // ---- Gain, balance ----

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
    fun eqResponseAtTheBandCentresForBothRates() {
        for (rate in listOf(44_100, 48_000)) {
            for ((band, freq) in listOf(0 to 31.0, 1 to 62.0, 3 to 250.0)) {
                val bands = Equalizer.FLAT.toMutableList().also { it[band] = 6.0 }
                assertEquals("$freq Hz at $rate", 6.0, Biquad.responseDb(bands, freq, rate), 0.05)
                // One octave away it is clearly lower
                assertTrue(Biquad.responseDb(bands, freq * 2, rate) < 5.0)
            }
            for (freq in listOf(45.0, 60.0)) {
                assertEquals("flat at $freq Hz, $rate", 0.0, Biquad.responseDb(Equalizer.FLAT, freq, rate), 1e-9)
            }
        }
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
    fun theEqualiserIsAtItsTargetFromTheFirstBlocksNoFadeIn() {
        val rate = 48_000
        val p = MusicSoundProcessor(rate, 1)
        val bands = Equalizer.FLAT.toMutableList().also { it[5] = 6.0 } // 1 kHz
        p.target = MusicSound(gainDb = 0.0, bandsDb = bands)
        val block = 4800 // 100 ms: a fade-in at 48 dB/s would have reached only 4.8 dB here
        p.process(sine(1000.0, rate, block, 1, 0.1), block)
        val second = sine(1000.0, rate, block, 1, 0.1, start = block)
        p.process(second, block)
        val rms = sqrt(second.sumOf { it.toDouble() * it } / second.size)
        val expected = 0.1 / sqrt(2.0) * Gain.linear(6.0)
        assertEquals(expected, rms, expected * 0.03)
    }

    @Test
    fun aTargetChangedAfterTheFirstBlockStillGlides() {
        val rate = 48_000
        val p = MusicSoundProcessor(rate, 1)
        p.target = MusicSound(gainDb = 0.0, bandsDb = Equalizer.FLAT)
        p.process(FloatArray(480), 480)
        p.target = MusicSound(gainDb = 0.0, bandsDb = List(10) { 12.0 })
        val input = sine(100.0, rate, 480, 1, 0.01)
        val buf = input.copyOf()
        p.process(buf, 480) // 10 ms: at most 0.48 dB per band has been reached
        val gain = sqrt(buf.sumOf { it.toDouble() * it }) / sqrt(input.sumOf { it.toDouble() * it })
        assertTrue("gain $gain", gain < Gain.linear(6.0))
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
        // The glide ends at the end of its block; one more block shows it
        val settled = FloatArray(512) { 0.05f }
        p.process(settled, 512)
        assertEquals(0.05 * Gain.linear(12.0), settled[511].toDouble(), 1e-5)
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
        assertEquals(6.0, MusicSoundRules.DEFAULT_GAIN_DB, 0.0)
        assertEquals(6.0, MusicSound().gainDb, 0.0)
        assertEquals(12.0, MusicSoundRules.clampGain(20.0), 0.0)
        assertEquals(0.0, MusicSoundRules.clampGain(-3.0), 0.0)
        assertEquals(6.0, MusicSoundRules.clampGain(Double.NaN), 0.0)
        // The one-time migration: only the old default moves
        assertEquals(6.0, MusicSoundRules.migratedGain(9.0)!!, 0.0)
        assertNull(MusicSoundRules.migratedGain(9.5))
        assertNull(MusicSoundRules.migratedGain(6.0))
        assertNull(MusicSoundRules.migratedGain(null))
        assertEquals(-1.0, MusicSoundRules.balanceOf(-500), 0.0)
        assertEquals(0.25, MusicSoundRules.balanceOf(25), 0.0)
    }
}

/** The headroom rule: how much gain a song gets through normalisation, track gain, preamp and equaliser together. */
class HeadroomTest {
    private val defaults = MusicSound()

    // The normalisation gain as the player computes it (target -18 LUFS, limited by the peak)
    private fun normalisation(lufs: Double, peak: Double) = com.un4seen.bass.LoudnessAnalyzer.gainDb(lufs, peak)

    @Test
    fun theDefaultSettingsGiveTheSameGainAsBefore() {
        for ((lufs, peak) in listOf(-7.0 to 1.0, -14.0 to 1.0, -20.0 to 1.0, -30.0 to 0.3, -9.0 to 1.2, -16.0 to 0.5)) {
            val wanted = normalisation(lufs, peak)
            assertEquals("$lufs LUFS, peak $peak", wanted, Headroom.staticGainDb(wanted, lufs, peak, defaults), 1e-9)
            // A track gain that lowers the song is never touched either
            assertEquals(wanted - 6.0, Headroom.staticGainDb(wanted - 6.0, lufs, peak, defaults), 1e-9)
        }
        // A song that is not measured yet: the estimate, peak unknown
        val estimate = com.un4seen.bass.LoudnessAnalyzer.DEFAULT_GAIN_DB
        assertEquals(-7.0, estimate, 1e-9)
        assertEquals(estimate, Headroom.staticGainDb(estimate, com.un4seen.bass.LoudnessAnalyzer.DEFAULT_LUFS, null, defaults), 1e-9)
    }

    @Test
    fun withNormalisationOffALoudMasterIsNotPushedIntoTheClipper() {
        // Preamp 6 dB on a master at -7 LUFS with its peak at full scale: the preamp is taken back, the song plays as mastered
        assertEquals(-6.0, Headroom.staticGainDb(0.0, -7.0, 1.0, defaults), 1e-9)
        // A dynamic song has the room: it keeps the whole preamp
        assertEquals(0.0, Headroom.staticGainDb(0.0, -20.0, 1.0, defaults), 1e-9)
        // In between: up to -12 LUFS played
        assertEquals(-3.0, Headroom.staticGainDb(0.0, -15.0, 1.0, defaults), 1e-9)
        // A lossy file whose decoded peaks are above full scale is lowered by that much, with no other gain at all
        val flat = MusicSound(gainDb = 0.0)
        assertEquals(-Gain.db(1.2), Headroom.staticGainDb(0.0, -7.0, 1.2, flat), 1e-9)
        assertEquals(-1.58, Headroom.staticGainDb(0.0, -7.0, 1.2, flat), 0.01)
        // Not measured yet: taken for a loud master at full scale
        assertEquals(-6.0, Headroom.staticGainDb(0.0, -11.0, null, defaults), 1e-9)
        assertEquals(-6.0, Headroom.staticGainDb(0.0, -11.0, 0.0, defaults), 1e-9)
    }

    @Test
    fun trackGainAndPreampAboveWhatASongCanTakeRaiseOnlySongsWithRoom() {
        val loud = MusicSound(gainDb = 12.0)
        // Loud master, normalised (-11 dB), track gain +12, preamp 12: wanted +13 in total, allowed 0
        assertEquals(-12.0, Headroom.staticGainDb(-11.0 + 12.0, -7.0, 1.0, loud), 1e-9)
        // A very quiet recording (-30 LUFS, peak 0.3) takes all of it up to -12 LUFS played: 18 dB in total
        assertEquals(6.0, Headroom.staticGainDb(normalisation(-30.0, 0.3) + 12.0, -30.0, 0.3, loud), 1e-9)
    }

    @Test
    fun theHighestEqualiserBoost() {
        assertEquals(0.0, Headroom.eqBoostDb(MusicSound()), 0.0)
        assertEquals(0.0, Headroom.eqBoostDb(MusicSound(bandsDb = List(10) { -6.0 })), 0.0)
        assertEquals(0.0, Headroom.eqBoostDb(MusicSound(eqEnabled = false, bandsDb = Equalizer.Preset.FULL_BASS.bands)), 0.0)
        val oneBand = Equalizer.FLAT.toMutableList().also { it[5] = 6.0 }
        assertEquals(6.0, Headroom.eqBoostDb(MusicSound(bandsDb = oneBand)), 0.05)
        // Neighbouring boosted bands add up
        assertTrue(Headroom.eqBoostDb(MusicSound(bandsDb = Equalizer.Preset.FULL_BASS.bands)) > 12.0)
        // A cut next to a boost: only the boost counts
        val boost = Headroom.eqBoostDb(MusicSound(bandsDb = Equalizer.Preset.POP.bands))
        assertTrue("$boost", boost in 4.0..7.0)
    }

    @Test
    fun anEqualiserBoostUsesTheFreeHeadroomFirstThenLowersTheSong() {
        val oneBand = Equalizer.FLAT.toMutableList().also { it[5] = 6.0 }
        val sound = MusicSound(bandsDb = oneBand)
        val boost = Headroom.eqBoostDb(sound)
        // Loud master, normalised: -11 + 6 = -5 dB in total, 5 dB free; a 6 dB boost takes the rest from the level
        assertEquals(-11.0 - (boost - 5.0), Headroom.staticGainDb(-11.0, -7.0, 1.0, sound), 1e-9)
        // A 3 dB boost fits into the free headroom: nothing changes
        val small = MusicSound(bandsDb = Equalizer.FLAT.toMutableList().also { it[5] = 3.0 })
        assertEquals(-11.0, Headroom.staticGainDb(-11.0, -7.0, 1.0, small), 1e-9)
    }

    @Test
    fun withNormalisationOnTheLoudnessRiseIsTakenFromEverySongEqually() {
        val oneBand = Equalizer.FLAT.toMutableList().also { it[5] = 6.0 }
        val sound = MusicSound(bandsDb = oneBand)
        val boost = Headroom.eqBoostDb(sound)
        val rise = Headroom.eqLoudnessDb(sound)
        val flat = MusicSound()
        for ((lufs, peak) in listOf(-7.0 to 1.0, -14.0 to 1.0, -20.0 to 1.0, -30.0 to 0.3)) {
            val wanted = normalisation(lufs, peak)
            val withFlat = Headroom.staticGainDb(wanted, lufs, peak, flat, normalised = true)
            assertEquals("$lufs LUFS", withFlat - rise, Headroom.staticGainDb(wanted, lufs, peak, sound, normalised = true), 1e-9)
        }
        // Not normalised: the old rule, the boost only from the room of the song
        assertEquals(-11.0 - (boost - 5.0), Headroom.staticGainDb(-11.0, -7.0, 1.0, sound, normalised = false), 1e-9)
    }

    @Test
    fun withNormalisationOnSongsOfDifferentLoudnessPlayEquallyLoudUnderEveryPreset() {
        // Songs whose room is large enough for the wanted gain (quiet peaks): the played loudness must be the same
        val songs = listOf(-14.0 to 0.3, -18.0 to 0.3, -20.0 to 0.3, -26.0 to 0.3)
        for (preset in Equalizer.Preset.entries) {
            val sound = MusicSound(bandsDb = preset.bands)
            val rise = Headroom.eqLoudnessDb(sound)
            val played = songs.map { (lufs, peak) ->
                val static = Headroom.staticGainDb(normalisation(lufs, peak), lufs, peak, sound, normalised = true)
                lufs + static + sound.gainDb + rise
            }
            for (v in played) assertEquals("$preset", played[0], v, 1e-9)
        }
    }

    @Test
    fun overIsHowFarTheChainWouldClipAndZeroWhenItFits() {
        val flat = MusicSound(gainDb = 6.0)
        // Dynamic song at -20 LUFS, peak 1.0, static 0: 0 + 6 dB preamp -> 6 dB over
        assertEquals(6.0, Headroom.overDb(0.0, 1.0, flat), 1e-9)
        // Taken back by the headroom rule on a loud master: 0 dB
        assertEquals(0.0, Headroom.overDb(Headroom.staticGainDb(0.0, -7.0, 1.0, flat), 1.0, flat), 1e-9)
        // Peak below full scale gives room
        assertEquals(0.0, Headroom.overDb(-4.0, 0.5, flat), 1e-9)
        val boosted = MusicSound(gainDb = 0.0, bandsDb = Equalizer.FLAT.toMutableList().also { it[5] = 6.0 })
        assertEquals(Headroom.eqBoostDb(boosted), Headroom.overDb(0.0, 1.0, boosted), 1e-9)
    }

    @Test
    fun normalisedNoSettingPushesASongOverFullScaleUnlessItPlaysBelowTheLoudnessBound() {
        val songs = listOf(-6.0 to 1.0, -7.0 to 1.2, -11.0 to 1.0, -14.0 to 0.9, -20.0 to 1.0, -30.0 to 0.3)
        val grid = (0..240).map { 20.0 * Math.pow(2.0, it / 24.0) }.filter { it <= 20_000.0 }
        for (preset in Equalizer.Preset.entries) {
            val highest = grid.maxOf { Biquad.responseDb(preset.bands, it, 48_000) }.coerceAtLeast(0.0)
            for (preamp in listOf(0.0, 6.0, 12.0)) {
                val sound = MusicSound(gainDb = preamp, bandsDb = preset.bands)
                for ((lufs, peak) in songs) {
                    for (wanted in listOf(normalisation(lufs, peak), normalisation(lufs, peak) + 12.0)) {
                        val static = Headroom.staticGainDb(wanted, lufs, peak, sound, normalised = true)
                        val what = "$preset preamp $preamp, $lufs LUFS peak $peak, wanted $wanted -> $static"
                        assertTrue(what, static <= wanted + 1e-9)
                        val peakOut = Gain.db(peak) + static + preamp + highest
                        val played = lufs + static + preamp + Headroom.eqLoudnessDb(sound)
                        assertTrue("$what: peak $peakOut, played $played", peakOut <= 0.15 || played <= Headroom.MAX_PLAYED_LUFS + 1e-9)
                    }
                }
            }
        }
    }

    @Test
    fun noSettingPushesASongOverFullScaleUnlessItPlaysBelowTheLoudnessBound() {
        val songs = listOf(-6.0 to 1.0, -7.0 to 1.2, -11.0 to 1.0, -14.0 to 0.9, -20.0 to 1.0, -30.0 to 0.3)
        // Finer than the grid of the rule
        val grid = (0..240).map { 20.0 * Math.pow(2.0, it / 24.0) }.filter { it <= 20_000.0 }
        for (preset in Equalizer.Preset.entries) {
            val highest = grid.maxOf { Biquad.responseDb(preset.bands, it, 48_000) }.coerceAtLeast(0.0)
            for (preamp in listOf(0.0, 6.0, 12.0)) {
                val sound = MusicSound(gainDb = preamp, bandsDb = preset.bands)
                for ((lufs, peak) in songs) {
                    for (wanted in listOf(normalisation(lufs, peak), 0.0, normalisation(lufs, peak) + 12.0, 12.0)) {
                        val static = Headroom.staticGainDb(wanted, lufs, peak, sound)
                        val total = static + preamp
                        val what = "$preset preamp $preamp, $lufs LUFS peak $peak, wanted $wanted -> $static"
                        assertTrue(what, static <= wanted + 1e-9)
                        val peakOut = Gain.db(peak) + total + highest
                        val played = lufs + total + Headroom.eqLoudnessDb(sound)
                        assertTrue("$what: peak $peakOut dB, played $played LUFS", peakOut <= 0.15 || played <= Headroom.MAX_PLAYED_LUFS + 1e-9)
                    }
                }
            }
        }
    }

    @Test
    fun theLoudnessRiseOfTheEqualiser() {
        assertEquals(0.0, Headroom.eqLoudnessDb(MusicSound()), 0.0)
        assertEquals(0.0, Headroom.eqLoudnessDb(MusicSound(bandsDb = List(10) { -6.0 })), 0.0)
        assertEquals(0.0, Headroom.eqLoudnessDb(MusicSound(eqEnabled = false, bandsDb = Equalizer.Preset.FULL_TREBLE.bands)), 0.0)
        assertEquals(0.0, Headroom.eqLoudnessDb(MusicSound(bandsDb = Equalizer.Preset.FLAT.bands)), 0.0)
        for (preset in Equalizer.Preset.entries) {
            val sound = MusicSound(bandsDb = preset.bands)
            val rise = Headroom.eqLoudnessDb(sound)
            assertTrue("$preset $rise", rise >= 0.0 && rise <= Headroom.eqBoostDb(sound))
        }
        // Treble: +12 dB peak, far less loudness
        val treble = MusicSound(bandsDb = Equalizer.Preset.FULL_TREBLE.bands)
        assertTrue("${Headroom.eqLoudnessDb(treble)}", Headroom.eqLoudnessDb(treble) < Headroom.eqBoostDb(treble) - 3.0)
    }

    @Test
    fun aFlatEqualiserGivesExactlyTheOldRule() {
        // The rule up to 2026-12-21 for a flat equaliser (boost 0): min(wanted + preamp, max(-peak, -12 - lufs)) - preamp
        val songs = listOf(-6.0 to 1.0, -7.0 to 1.2, -9.0 to 1.0, -11.0 to 1.0, -14.0 to 0.9, -20.0 to 1.0, -30.0 to 0.3)
        for (preamp in listOf(0.0, 6.0, 12.0)) for (eqOn in listOf(true, false)) {
            val sound = MusicSound(gainDb = preamp, eqEnabled = eqOn)
            for ((lufs, peak) in songs) for (wanted in listOf(normalisation(lufs, peak), 0.0, normalisation(lufs, peak) + 12.0)) {
                val old = minOf(wanted + preamp, maxOf(-Gain.db(peak), Headroom.MAX_PLAYED_LUFS - lufs)) - preamp
                assertEquals(old, Headroom.staticGainDb(wanted, lufs, peak, sound), 1e-9)
                assertEquals(old, Headroom.staticGainDb(wanted, lufs, peak, sound, normalised = true), 1e-9)
            }
        }
    }

    @Test
    fun fullTrebleCutsNormalisedSongsEquallyAndByItsLoudnessRiseOnly() {
        val flat = MusicSound()
        val treble = MusicSound(bandsDb = Equalizer.Preset.FULL_TREBLE.bands)
        val cuts = listOf(-9.0, -14.0, -20.0).map { lufs ->
            val wanted = normalisation(lufs, 1.0)
            Headroom.staticGainDb(wanted, lufs, 1.0, flat, normalised = true) - Headroom.staticGainDb(wanted, lufs, 1.0, treble, normalised = true)
        }
        println("FULL_TREBLE boost ${Headroom.eqBoostDb(treble)} dB, loudness rise ${Headroom.eqLoudnessDb(treble)} dB, cuts $cuts")
        for (c in cuts) assertEquals("$cuts", cuts[0], c, 0.01)
        assertTrue("$cuts", cuts[0] in 4.0..9.0)
    }

    @Test
    fun everyPresetKeepsEachSongBelowFullScaleOrBelowTheLoudnessBound() {
        val songs = listOf(-6.0 to 1.0, -7.0 to 1.2, -9.0 to 1.0, -11.0 to 1.0, -14.0 to 0.9, -20.0 to 1.0, -30.0 to 0.3)
        for (preset in Equalizer.Preset.entries) for (preamp in listOf(0.0, 6.0, 12.0)) for (normalised in listOf(true, false)) {
            val sound = MusicSound(gainDb = preamp, bandsDb = preset.bands)
            val rise = Headroom.eqLoudnessDb(sound)
            val boost = Headroom.eqBoostDb(sound)
            for ((lufs, peak) in songs) for (wanted in listOf(normalisation(lufs, peak), 0.0, normalisation(lufs, peak) + 12.0)) {
                val total = Headroom.staticGainDb(wanted, lufs, peak, sound, normalised)
                val what = "$preset preamp $preamp normalised $normalised, $lufs LUFS peak $peak, wanted $wanted -> $total"
                assertTrue(what, lufs + total + preamp + rise <= Headroom.MAX_PLAYED_LUFS + 1e-9 || Gain.db(peak) + total + preamp + boost <= 1e-9)
            }
        }
    }
}

class SoftClipTest {
    @org.junit.Test
    fun belowKneeUntouchedAboveKneeNeverReachesOne() {
        org.junit.Assert.assertEquals(0.5, SoftClip.apply(0.5), 0.0)
        org.junit.Assert.assertEquals(-0.89, SoftClip.apply(-0.89), 0.0)
        for (v in listOf(0.9, 1.0, 1.5, 2.0, 4.0, 100.0)) {
            val y = SoftClip.apply(v)
            org.junit.Assert.assertTrue("$v -> $y", y > 0.89 && y <= 1.0)
            org.junit.Assert.assertEquals(-y, SoftClip.apply(-v), 0.0)
        }
        org.junit.Assert.assertTrue(SoftClip.apply(1.2) < SoftClip.apply(1.5))
    }
}

/** The loud-track path end to end: what the BASS DSP callback hands the processor (float frames above full scale) leaves it inside full scale. */
class SoftClipChainTest {
    private fun hot(frames: Int, channels: Int, amp: Double) =
        FloatArray(frames * channels) { i -> (amp * kotlin.math.sin(2 * Math.PI * 440.0 * (i / channels) / 48_000.0)).toFloat() }

    @org.junit.Test
    fun aHotTrackWithMaximumPreampAndBoostedBandsNeverLeavesFullScale() {
        val p = MusicSoundProcessor(48_000, 2)
        p.target = MusicSound(gainDb = 12.0, bandsDb = Equalizer.Preset.FULL_BASS_TREBLE.bands)
        for (block in 0 until 20) {
            // a master at full scale after the normalisation gain: samples far above 1.0 reach the DSP
            val buf = hot(1024, 2, 3.0)
            p.process(buf, 1024)
            for (v in buf) org.junit.Assert.assertTrue("$v", v.isFinite() && kotlin.math.abs(v) <= 1.0f)
        }
    }

    @org.junit.Test
    fun theDefaultPreampOnAFullScaleTrackIsCaughtByTheKneeNotSquaredOff() {
        val p = MusicSoundProcessor(48_000, 1)
        p.target = MusicSound(bandsDb = Equalizer.FLAT)
        val buf = hot(2048, 1, 0.6) // +6 dB: crest at 1.2
        p.process(buf, 2048)
        val peak = buf.maxOf { kotlin.math.abs(it) }
        org.junit.Assert.assertTrue("peak $peak", peak < 1.0f)
        // not a flat top: the samples near the crest still differ (a hard clip would give a run of equal values)
        val top = buf.filter { kotlin.math.abs(it) > 0.95f }.map { kotlin.math.abs(it) }.distinct()
        org.junit.Assert.assertTrue("distinct crest values ${top.size}", top.size > 3)
    }

    @org.junit.Test
    fun nanAndInfinityNeverReachTheOutputOrPoisonTheFilters() {
        val p = MusicSoundProcessor(48_000, 2)
        p.target = MusicSound(gainDb = 6.0, bandsDb = Equalizer.Preset.ROCK.bands)
        val bad = hot(256, 2, 0.5)
        bad[10] = Float.NaN; bad[11] = Float.POSITIVE_INFINITY; bad[40] = Float.NEGATIVE_INFINITY
        p.process(bad, 256)
        for (v in bad) org.junit.Assert.assertTrue("$v", v.isFinite() && kotlin.math.abs(v) <= 1.0f)
        val next = hot(256, 2, 0.5)
        p.process(next, 256)
        org.junit.Assert.assertTrue("music goes on after a bad sample", next.any { kotlin.math.abs(it) > 0.1f })
        for (v in next) org.junit.Assert.assertTrue("$v", v.isFinite())
        org.junit.Assert.assertEquals(0.0, SoftClip.apply(Double.NaN), 0.0)
        org.junit.Assert.assertEquals(1.0, SoftClip.apply(Double.POSITIVE_INFINITY), 1e-12)
    }
}
