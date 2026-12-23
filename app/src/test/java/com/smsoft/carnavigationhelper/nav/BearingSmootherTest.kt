package com.smsoft.carnavigationhelper.nav

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

class BearingSmootherTest {
    private fun angleDiff(a: Double, b: Double) = abs(BearingSmoother.diff(a, b))

    @Test
    fun firstValueIsTakenAsItIs() {
        val s = BearingSmoother()
        assertNull(s.update(null, 0L))
        assertEquals(123.0, s.update(123.0, 0L)!!, 1e-9)
        // no bearing known: the last one stays
        assertEquals(123.0, s.update(null, 200L)!!, 1e-9)
        assertEquals(123.0, s.update(Double.NaN, 400L)!!, 1e-9)
    }

    @Test
    fun jitterInsideTheDeadbandDoesNotTurnTheCamera() {
        val s = BearingSmoother()
        s.update(90.0, 0L)
        var t = 0L
        repeat(50) { i ->
            t += 200L
            val out = s.update(if (i % 2 == 0) 92.0 else 88.0, t)!!
            assertEquals(90.0, out, 1e-9)
        }
    }

    @Test
    fun wrapAroundTakesTheShortWay() {
        val s = BearingSmoother()
        s.update(359.0, 0L)
        var t = 0L
        var out = 359.0
        repeat(40) {
            t += 200L
            out = s.update(1.0, t)!!
            // never swings through the south: always near north
            assertTrue("out=$out", angleDiff(out, 0.0) <= 2.0)
        }
        assertTrue("out=$out", angleDiff(out, 1.0) <= BearingSmoother.DEADBAND_DEG + 1e-9)
    }

    @Test
    fun convergesToASteadyNewBearing() {
        val s = BearingSmoother()
        s.update(0.0, 0L)
        var t = 0L
        // after 200 ms only a part of the way (low-pass with 1 s)
        t += 200L
        val early = s.update(30.0, t)!!
        assertTrue("early=$early", early > 0.0 && early < 10.0)
        repeat(50) { t += 200L; s.update(30.0, t) }
        assertTrue(angleDiff(s.current!!, 30.0) <= BearingSmoother.DEADBAND_DEG + 1e-9)
    }

    @Test
    fun smoothingIsByTheClockNotPerCall() {
        val a = BearingSmoother()
        val b = BearingSmoother()
        a.update(0.0, 0L); b.update(0.0, 0L)
        // one call after a second == five calls 200 ms apart
        val one = a.update(40.0, 1_000L)!!
        var five = 0.0
        for (i in 1..5) five = b.update(40.0, i * 200L)!!
        assertEquals(one, five, 1.6)
        assertEquals(40.0 * (1 - kotlin.math.exp(-1.0)), one, 0.5)
    }

    @Test
    fun bigJumpIsTakenAtOnce() {
        val s = BearingSmoother()
        s.update(10.0, 0L)
        assertEquals(190.0, s.update(190.0, 200L)!!, 1e-9)
        // and across north
        assertEquals(300.0, s.update(-60.0, 400L)!!, 1e-9)
    }

    @Test
    fun resetForgetsTheState() {
        val s = BearingSmoother()
        s.update(10.0, 0L)
        s.reset()
        assertNull(s.current)
        assertEquals(30.0, s.update(30.0, 100L)!!, 1e-9)
    }

    @Test
    fun diffIsShortestSigned() {
        assertEquals(2.0, BearingSmoother.diff(1.0, 359.0), 1e-9)
        assertEquals(-2.0, BearingSmoother.diff(359.0, 1.0), 1e-9)
        assertEquals(180.0, abs(BearingSmoother.diff(180.0, 0.0)), 1e-9)
    }
}
