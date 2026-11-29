package com.smsoft.carnavigationhelper.audio

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs
import kotlin.math.sqrt

class WakeSignalTest {
    private val rate = 24_000

    private fun preRoll(ms: Int): FloatArray = FloatArray(ms * rate / 1000).also { WakeSignal.fill(it, 0, it.size, rate) }

    private fun rms(x: FloatArray, from: Int, to: Int): Double {
        var sum = 0.0
        for (i in from until to) sum += x[i].toDouble() * x[i]
        return sqrt(sum / (to - from))
    }

    @Test
    fun thePreRollHasARealLevelFarAboveTheKeepAliveDither() {
        val x = preRoll(600)
        val middle = rms(x, rate * 150 / 1000, rate * 450 / 1000)
        assertEquals(WakeSignal.noiseRms, middle, WakeSignal.noiseRms * 0.1)
        // The keep-alive dither is at -72 dBFS: the pre-roll is at least 25 dB above it
        assertTrue(middle > KeepAliveSignal().rms * 17)
        // and never loud
        assertTrue(KeepAliveSignal.peakOf(x) <= WakeSignal.noisePeak + KeepAliveSignal().peak + 1e-6)
    }

    @Test
    fun itIsBroadbandWithoutDcOrAPitch() {
        val x = preRoll(600)
        val mid = x.copyOfRange(rate * 150 / 1000, rate * 450 / 1000)
        val mean = mid.sumOf { it.toDouble() } / mid.size
        assertTrue(abs(mean) < WakeSignal.noiseRms * 0.1)
        // Neighbouring samples are nearly uncorrelated (white): a low tone would correlate at about 1
        var c = 0.0
        var e = 0.0
        for (i in 1 until mid.size) {
            c += mid[i].toDouble() * mid[i - 1]
            e += mid[i].toDouble() * mid[i]
        }
        assertTrue("corr ${c / e}", abs(c / e) < 0.1)
    }

    @Test
    fun itFadesInAndOutAndLeavesAGuardBeforeTheWords() {
        val x = preRoll(600)
        val edge = rate * 5 / 1000
        assertTrue(KeepAliveSignal.peakOf(x.copyOfRange(0, edge)) < WakeSignal.noisePeak * 0.1)
        val guard = x.copyOfRange(x.size - rate * 30 / 1000, x.size)
        assertTrue(KeepAliveSignal.peakOf(guard) <= KeepAliveSignal().peak.toFloat() * 1.01f)
    }

    @Test
    fun theNoiseLeavesTheOutputAtItsLevelWhateverTheVoiceVolumeIs() {
        for (percent in listOf(100, 60, 30, 10)) {
            val volume = percent / 100f
            val x = FloatArray(800 * rate / 1000).also { WakeSignal.fill(it, 0, it.size, rate, WakeSignal.gainFor(volume)) }
            val heard = rms(x, rate * 150 / 1000, rate * 600 / 1000) * volume
            assertEquals("at $percent %", WakeSignal.noiseRms, heard, WakeSignal.noiseRms * 0.1)
            assertTrue(KeepAliveSignal.peakOf(x) <= WakeSignal.MAX_PEAK + 0.001)
        }
        assertEquals((WakeSignal.MAX_PEAK / WakeSignal.noisePeak).toFloat(), WakeSignal.gainFor(0.001f), 0.001f)
        assertEquals(1f, WakeSignal.gainFor(1f), 0f)
        assertEquals(1f, WakeSignal.gainFor(0f), 0f)
        assertEquals(1f, WakeSignal.gainFor(Float.NaN), 0f)
    }

    @Test
    fun thePrimerOfTheSystemVoiceLoopsTheNoise() {
        val frames = 48_000
        val data = ShortArray(frames * 2).also { WakeSignal.fillLoopPcm16(it, 2, frames) }
        val peak = data.maxOf { abs(it.toInt()) }
        val expected = WakeSignal.noisePeak * 32767.0
        assertTrue(peak <= expected + KeepAliveSignal().peak * 32767.0 + 2.0)
        assertTrue(peak > expected * 0.9)
        WakeSignal.fillLoopPcm16(ShortArray(0), 2, frames)
        WakeSignal.fillLoopPcm16(ShortArray(8), 0, frames)
    }

    @Test
    fun itIsNeverExactSilence() {
        val x = preRoll(150)
        var zeros = 0
        var longest = 0
        for (v in x) {
            zeros = if (v == 0f) zeros + 1 else 0
            longest = maxOf(longest, zeros)
        }
        assertTrue(longest < 8)
    }

    @Test
    fun aPreRollWritesOnlyItsRangeAndReplacesWhatWasThere() {
        val out = FloatArray(4000) { 1f }
        WakeSignal.fill(out, 1000, 2000, rate)
        assertEquals(1f, out[999], 0f)
        assertEquals(1f, out[3000], 0f)
        assertTrue(KeepAliveSignal.peakOf(out.copyOfRange(1000, 3000)) < 0.05f)
        WakeSignal.fill(out, 0, 0, rate)
        WakeSignal.fill(out, 3990, 100, rate)
        WakeSignal.fill(out, 0, 100, 0)
    }
}
