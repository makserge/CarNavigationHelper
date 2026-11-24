package com.smsoft.carnavigationhelper.audio

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs
import kotlin.math.log10
import kotlin.math.sqrt

class KeepAliveSignalTest {
    private fun rmsDb(buffer: FloatArray): Double {
        var sum = 0.0
        for (v in buffer) sum += v.toDouble() * v
        return 20 * log10(sqrt(sum / buffer.size))
    }

    @Test
    fun ditherRmsIsWithinOneDbOfTheTarget() {
        val signal = KeepAliveSignal(-72.0)
        val buffer = FloatArray(200_000)
        signal.fill(buffer)
        assertEquals(-72.0, rmsDb(buffer), 1.0)
    }

    @Test
    fun otherLevelsAreMet() {
        for (level in listOf(-84.0, -60.0)) {
            val buffer = FloatArray(200_000)
            KeepAliveSignal(level).fill(buffer)
            assertEquals(level, rmsDb(buffer), 1.0)
        }
    }

    @Test
    fun peakStaysBelowTheBoundAndNeverClips() {
        val signal = KeepAliveSignal()
        val buffer = FloatArray(200_000)
        signal.fill(buffer)
        val peak = KeepAliveSignal.peakOf(buffer)
        assertTrue(peak <= signal.peak.toFloat() + 1e-9f)
        // The bound is about 6e-4 (-64 dBFS): nothing near full scale
        assertTrue(peak < 0.001f)
        assertTrue(peak > 0f)
    }

    @Test
    fun meanIsAboutZero() {
        val buffer = FloatArray(200_000)
        KeepAliveSignal().fill(buffer)
        val mean = buffer.fold(0.0) { a, v -> a + v } / buffer.size
        // The RMS is 2.5e-4; the mean must be a small fraction of it
        assertTrue("mean=$mean", abs(mean) < 2e-6)
    }

    @Test
    fun zerosModeIsExactlyZero() {
        val buffer = FloatArray(1000) { 1f }
        KeepAliveSignal(mode = KeepAliveSignal.Mode.ZEROS).fill(buffer)
        assertTrue(buffer.all { it == 0f })
        val shorts = ShortArray(100) { 5 }
        KeepAliveSignal(mode = KeepAliveSignal.Mode.ZEROS).fillPcm16(shorts)
        assertTrue(shorts.all { it == 0.toShort() })
    }

    @Test
    fun sameSeedGivesTheSameSignalAndAnotherSeedAnotherOne() {
        val a = FloatArray(500).also { KeepAliveSignal(seed = 7).fill(it) }
        val b = FloatArray(500).also { KeepAliveSignal(seed = 7).fill(it) }
        val c = FloatArray(500).also { KeepAliveSignal(seed = 8).fill(it) }
        assertTrue(a.contentEquals(b))
        assertTrue(!a.contentEquals(c))
    }

    @Test
    fun fillRespectsOffsetAndCount() {
        val buffer = FloatArray(10) { 9f }
        KeepAliveSignal().fill(buffer, 2, 5)
        assertEquals(9f, buffer[0], 0f)
        assertEquals(9f, buffer[1], 0f)
        assertEquals(9f, buffer[7], 0f)
        assertTrue(buffer[2] != 9f)
    }

    @Test
    fun pcm16DitherIsAFewStepsAndCentred() {
        val buffer = ShortArray(100_000)
        KeepAliveSignal().fillPcm16(buffer)
        val max = buffer.maxOf { abs(it.toInt()) }
        // 6.2e-4 of 32767 = about 20 steps
        assertTrue("max=$max", max in 5..25)
        val mean = buffer.sumOf { it.toInt() }.toDouble() / buffer.size
        assertTrue(abs(mean) < 0.2)
    }

    @Test
    fun theDefaultLevelIsMinus72() {
        assertEquals(-72.0, KeepAliveSignal.DEFAULT_LEVEL_DB, 0.0)
    }
}
