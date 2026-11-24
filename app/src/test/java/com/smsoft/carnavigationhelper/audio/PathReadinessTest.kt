package com.smsoft.carnavigationhelper.audio

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PathReadinessTest {
    // 1 byte per ms keeps the numbers readable: real time = position grows by dt
    private fun readiness() = PathReadiness(bytesPerMs = 1.0, stallMs = 50)

    private fun feed(r: PathReadiness, from: Long, to: Long, step: Long, posAt: (Long) -> Long) {
        var t = from
        while (t <= to) {
            r.add(t, posAt(t))
            t += step
        }
    }

    @Test
    fun steadyAdvanceIsRunningAfterTheMinimum() {
        val r = readiness()
        feed(r, 0, 200, 10) { it }
        assertTrue(r.isRunning(100))
        assertTrue(r.isRunning(200))
        assertFalse(r.isRunning(300))
    }

    @Test
    fun noSamplesAndNoMovementAreNotRunning() {
        val r = readiness()
        assertFalse(r.isRunning(0))
        feed(r, 0, 500, 10) { 0 }
        assertFalse(r.isRunning(10))
        assertNull(r.firstAdvanceMs())
    }

    @Test
    fun aStallBreaksTheRunAndItStartsAgain() {
        val r = readiness()
        feed(r, 0, 100, 10) { it }
        assertTrue(r.isRunning(100))
        // Stuck at 100 for 100 ms (longer than the 50 ms tolerance)
        feed(r, 110, 200, 10) { 100 }
        assertFalse(r.isRunning(10))
        // Moves again: the count starts from here
        feed(r, 210, 400, 10) { 100 + (it - 200) }
        assertTrue(r.isRunning(150))
        assertFalse(r.isRunning(250))
    }

    @Test
    fun aShortStallInsideTheToleranceIsKept() {
        val r = readiness()
        feed(r, 0, 100, 10) { it }
        // 30 ms without movement, then on
        feed(r, 110, 130, 10) { 100 }
        feed(r, 140, 200, 10) { it - 30 }
        assertTrue(r.isRunning(150))
    }

    @Test
    fun aJumpIsNoProofOfRunning() {
        val r = readiness()
        r.add(0, 0)
        // The position catches up by 5 s within 10 ms: far faster than real time
        r.add(10, 5000)
        assertFalse(r.isRunning(100))
        // From the jump on, real-time progress counts
        feed(r, 20, 200, 10) { 5000 + (it - 10) }
        assertTrue(r.isRunning(150))
    }

    @Test
    fun aRestartStepBackStartsAgain() {
        val r = readiness()
        feed(r, 0, 200, 10) { it }
        assertTrue(r.isRunning(200))
        r.add(210, 5)
        assertFalse(r.isRunning(10))
        feed(r, 220, 400, 10) { 5 + (it - 210) }
        assertTrue(r.isRunning(150))
        assertFalse(r.isRunning(200))
    }

    @Test
    fun firstAdvanceAndReachedAreMeasuredFromTheFirstSample() {
        val r = readiness()
        // Stuck for 40 ms, then runs
        feed(r, 1000, 1040, 10) { 0 }
        feed(r, 1050, 1300, 10) { it - 1040 }
        assertEquals(50L, r.firstAdvanceMs())
        assertEquals(140L, r.reachedMs(100))
        assertNull(r.reachedMs(100_000))
    }

    @Test
    fun resetForgetsEverything() {
        val r = readiness()
        feed(r, 0, 200, 10) { it }
        r.reset()
        assertFalse(r.isRunning(10))
        assertNull(r.firstAdvanceMs())
    }

    @Test
    fun aKeepAliveStreamAtItsRealRateIsRecognised() {
        // The rate of BassKeepAlive: 44.1 kHz stereo float = 352.8 bytes per ms
        val r = PathReadiness(352.8)
        feed(r, 0, 300, 10) { (it * 352.8).toLong() }
        assertTrue(r.isRunning(AudioPathReadyMin))
    }

    private companion object {
        const val AudioPathReadyMin = 120L
    }
}
