package com.smsoft.carnavigationhelper.audio

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PcmEdgesTest {
    private val rate = 24000

    @Test fun startsAndEndsOnZeroAndKeepsMiddle() {
        val x = FloatArray(2400) { 0.5f }
        PcmEdges.fade(x, 0, x.size, rate)
        assertEquals(0f, x[0], 0f)
        assertEquals(0f, x[x.size - 1], 0f)
        assertEquals(0.5f, x[1200], 0f)
        val inN = 8 * rate / 1000
        assertEquals(0.5f, x[inN], 1e-6f)
        for (k in 1 until inN) assertTrue(x[k] >= x[k - 1])
    }

    @Test fun leadInOutsideRangeUntouchedAndLatencyFree() {
        val x = FloatArray(1000) { 0.3f }
        PcmEdges.fade(x, 100, 1000, rate)
        assertEquals(0.3f, x[99], 0f)
        assertEquals(0f, x[100], 0f)
        assertEquals(1000, x.size)
    }

    @Test fun shortRangeAndEmptyAreSafe() {
        val x = FloatArray(10) { 1f }
        PcmEdges.fade(x, 0, 10, rate)
        assertEquals(0f, x[0], 0f)
        assertEquals(0f, x[9], 0f)
        PcmEdges.fade(FloatArray(0), 0, 0, rate)
        PcmEdges.fade(x, 5, 5, rate)
        val one = floatArrayOf(1f)
        PcmEdges.fade(one, 0, 1, rate)
        assertEquals(0f, one[0], 0f)
    }

    @Test fun playbackPromptEdgesAreZero() {
        val prompt = Pcm(FloatArray(4800) { 0.4f }, rate)
        val out = VoiceChain.playback(prompt, 0.0, 100)
        val lead = 100 * rate / 1000
        assertEquals(0f, out[lead], 0f)
        assertEquals(0f, out[out.size - 1], 0f)
    }
}
