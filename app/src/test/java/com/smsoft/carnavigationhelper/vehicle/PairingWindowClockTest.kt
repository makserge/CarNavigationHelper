package com.smsoft.carnavigationhelper.vehicle

import com.smsoft.carnavigationhelper.vehicle.ble.Advertisement
import com.smsoft.carnavigationhelper.vehicle.ble.ScannedDevice
import com.smsoft.carnavigationhelper.vehicle.ui.PairingWindowClock
import com.smsoft.carnavigationhelper.vehicle.ui.WindowMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

// The ring never shows a wrong number (design review 2026-12-10, 2.4)
class PairingWindowClockTest {
    private fun dev(flags: Int) = listOf(ScannedDevice("A", "CarNav-A", -50, Advertisement(flags, 1)))
    private val closed = 0
    private val window = 0x02
    private val replace = 0x01 or 0x08

    @Test
    fun appearingWithTheWindowCountsDownFromTenMinutes() {
        val c = PairingWindowClock(startMs = 0)
        c.observe(20_000, dev(window))
        val v0 = c.view(20_000, "A")
        assertEquals(WindowMode.TIME, v0.mode)
        assertEquals(600, v0.secondsLeft)
        assertEquals(540, c.view(80_000, "A").secondsLeft)
        assertFalse(c.view(80_000, "A").low)
        assertTrue(c.view(20_000 + 545_000, "A").low)
        // the window ran out but the flag is still set: full ring without a number
        assertEquals(WindowMode.OPEN, c.view(20_000 + 601_000, "A").mode)
    }

    @Test
    fun appearingWithReplaceCountsDownFromThreeMinutes() {
        val c = PairingWindowClock(startMs = 0)
        c.observe(30_000, dev(replace))
        assertEquals(180, c.view(30_000, "A").secondsLeft)
        assertEquals(WindowMode.OPEN, c.view(30_000 + 181_000, "A").mode)
    }

    @Test
    fun switchingToOpenWhileSeenClosedStartsTheCountdown() {
        val c = PairingWindowClock(startMs = 0)
        c.observe(1_000, dev(closed))
        assertEquals(WindowMode.NONE, c.view(1_000, "A").mode)
        c.observe(50_000, dev(window))
        assertEquals(600, c.view(50_000, "A").secondsLeft)
    }

    @Test
    fun anAdapterThatWasOpenWhenTheScreenOpenedShowsNoNumber() {
        val c = PairingWindowClock(startMs = 0)
        c.observe(1_500, dev(window))
        assertEquals(WindowMode.OPEN, c.view(1_500, "A").mode)
        assertEquals(WindowMode.OPEN, c.view(100_000, "A").mode)
    }

    @Test
    fun theFlagGoingAwayResetsAndResetForgetsEverything() {
        val c = PairingWindowClock(startMs = 0)
        c.observe(30_000, dev(window))
        c.observe(40_000, dev(closed))
        assertEquals(WindowMode.NONE, c.view(40_000, "A").mode)
        c.observe(60_000, dev(window))
        assertEquals(600, c.view(60_000, "A").secondsLeft)
        c.reset(100_000)
        assertEquals(WindowMode.NONE, c.view(100_000, "A").mode)
        // after a reset the first results are "already open" again
        c.observe(101_000, dev(window))
        assertEquals(WindowMode.OPEN, c.view(101_000, "A").mode)
    }
}
