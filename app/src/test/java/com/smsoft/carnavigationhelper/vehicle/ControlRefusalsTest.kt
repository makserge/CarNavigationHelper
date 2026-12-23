package com.smsoft.carnavigationhelper.vehicle

import com.smsoft.carnavigationhelper.vehicle.ble.AdapterWire
import com.smsoft.carnavigationhelper.vehicle.ble.ControlRateLimiter
import com.smsoft.carnavigationhelper.vehicle.ble.ControlRefusals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ControlRefusalsTest {
    @Test
    fun rateAndStateRefusalsOfPollingOpcodesAreAbsorbed() {
        val r = ControlRefusals()
        assertTrue(r.absorbable(0x01, 0x83))
        assertTrue(r.absorbable(0x03, 0x84))
        assertTrue(r.absorbable(0x04, 0x84))
        assertFalse("the web switch refusal is shown (update running)", r.absorbable(0x24, 0x84))
        assertFalse(r.absorbable(0x01, 0x81))
        assertFalse(r.absorbable(0x23, 0x80))
        assertTrue("a STOP_JOB refusal (older adapter: 0x80) is absorbed, never shown", r.absorbable(AdapterWire.OP_STOP_JOB, 0x80))
    }

    @Test
    fun anAbsorbedRefusalShowsNothingAndLogsOnceThenOneSummaryPerMinute() {
        val r = ControlRefusals()
        val first = r.onRefused(0x01, 0x83, 0)
        assertFalse(first.showIssue)
        assertNotNull(first.logLine)
        var lines = 0
        for (t in 4_000L..40_000L step 4_000L) {
            val v = r.onRefused(0x01, 0x83, t)
            assertFalse(v.showIssue.takeIf { t < 24_000 } ?: false)
            if (v.logLine != null) lines++
            r.onAccepted()                                              // accepted ones in between
        }
        assertEquals("no per-write lines inside the minute", 0, lines)
        val sum = r.onRefused(0x01, 0x83, 61_000L).logLine
        assertNotNull(sum)
        assertTrue(sum!!.contains("0x01/0x83"))
        assertNull(r.onRefused(0x01, 0x83, 62_000L).logLine)
    }

    @Test
    fun aLongRunOfRefusalsWithoutAnAcceptedWriteBecomesAnIssue() {
        val r = ControlRefusals(persistentAfter = 6)
        for (i in 1..5) assertFalse(r.onRefused(0x01, 0x83, i * 1000L).showIssue)
        assertTrue(r.onRefused(0x01, 0x83, 6_000L).showIssue)
    }

    @Test
    fun otherRefusalsAreShownAtOnce() {
        assertTrue(ControlRefusals().onRefused(0x24, 0x84, 0).showIssue)
    }

    @Test
    fun theBatchSpacingWidensAfterARateRefusalAndNeverLoopsAtOnePace() {
        val l = ControlRateLimiter()
        l.recordSent(0x01, 0)
        assertEquals(300L, l.delayMs(0x01, 1_000L))                    // 1.3 s between batch requests to start with
        l.recordRefused(2_000L, 0x01, 0x83)
        assertEquals(2_600L, l.currentBatchSpacingMs)
        l.recordSent(0x01, 4_500L)
        assertEquals(1_600L, l.delayMs(0x01, 5_500L))
        l.recordRefused(6_000L, 0x01, 0x83)
        l.recordRefused(9_000L, 0x01, 0x83)
        l.recordRefused(9_500L, 0x01, 0x83)
        l.recordRefused(9_600L, 0x01, 0x83)
        assertEquals("capped", 16_000L, l.currentBatchSpacingMs)
        l.reset()
        assertEquals(1_300L, l.currentBatchSpacingMs)
    }

    @Test
    fun aStateRefusalDoesNotWidenTheBatchSpacing() {
        val l = ControlRateLimiter()
        l.recordRefused(0, 0x03, 0x84)
        assertEquals(1_300L, l.currentBatchSpacingMs)
    }

    @Test
    fun anAcceptedBatchRequestBringsTheWidenedSpacingBackToTheBase() {
        val l = ControlRateLimiter()
        l.recordRefused(0, 0x01, 0x83)
        l.recordRefused(100, 0x01, 0x83)
        assertEquals(5_200L, l.currentBatchSpacingMs)
        l.recordAccepted(0x01)
        assertEquals("the pace was right: no 16 s waits for the rest of the drive", ControlRateLimiter.BATCH_SPACING_MS, l.currentBatchSpacingMs)
        // other opcodes do not touch it
        l.recordRefused(200, 0x01, 0x83)
        l.recordAccepted(0x03)
        assertEquals(2_600L, l.currentBatchSpacingMs)
    }
}
