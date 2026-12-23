package com.smsoft.carnavigationhelper.vehicle

import com.smsoft.carnavigationhelper.vehicle.ble.AdapterWire
import com.smsoft.carnavigationhelper.vehicle.ble.ControlRateLimiter
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ControlRateLimiterTest {
    @Test
    fun atMostFourWritesPerSecond() {
        val l = ControlRateLimiter()
        for (t in listOf(0L, 100L, 200L, 300L)) {
            assertEquals(0L, l.delayMs(0x22, t))
            l.recordSent(0x22, t)
        }
        assertEquals(700L, l.delayMs(0x22, 300L)) // the first of the four leaves the window at 1000
        assertEquals(0L, l.delayMs(0x22, 1_000L))
    }

    @Test
    fun keepAliveSnapshotKeepsTwoPointSixSecondsAndARefusedOneDoesNotCount() {
        val l = ControlRateLimiter()
        assertEquals(2_600L, ControlRateLimiter.SNAPSHOT_SPACING_MS)
        l.recordSent(0x02, 10_000L)
        assertEquals(2_600L, l.delayMs(0x02, 10_000L))
        assertEquals(100L, l.delayMs(0x02, 12_500L))
        assertEquals(0L, l.delayMs(0x02, 12_600L))
        assertEquals("other opcodes are not held by it", 0L, l.delayMs(0x03, 10_100L))
        l.recordSent(0x02, 12_600L)
        l.recordRefused(12_600L, 0x02, AdapterWire.ERR_RATE_LIMITED)
        assertEquals(0L, l.delayMs(0x02, 15_200L))
        l.reset()
        assertEquals(0L, l.delayMs(0x02, 10_000L))
    }

    @Test
    fun webSwitchOnceEveryTwoAndAHalfSeconds() {
        val l = ControlRateLimiter()
        l.recordSent(0x24, 1_000L)
        assertEquals(2_000L, l.delayMs(0x24, 1_500L))
        assertEquals(0L, l.delayMs(0x01, 1_500L)) // other opcodes are not held by it
        assertEquals(0L, l.delayMs(0x24, 3_500L))
    }

    @Test
    fun aRefusalHoldsEverythingForAWhile() {
        val l = ControlRateLimiter()
        l.recordRefused(5_000L)
        assertEquals(2_500L, l.delayMs(0x01, 5_000L))
        assertEquals(0L, l.delayMs(0x01, 7_500L))
    }

    @Test
    fun faultCodeRequestsKeepFiveSecondsPlusMarginAndCellRequestsTwo() {
        val l = ControlRateLimiter()
        l.recordSent(0x04, 1_000L)
        assertEquals(6_000L, l.delayMs(0x04, 1_000L))
        assertEquals(2_000L, l.delayMs(0x04, 5_000L))
        assertEquals(0L, l.delayMs(0x04, 7_000L))
        assertEquals("other opcodes are not held by it", 0L, l.delayMs(0x03, 1_100L))
        l.recordSent(0x03, 10_000L)
        assertEquals(2_300L, l.delayMs(0x03, 10_000L))
        assertEquals(0L, l.delayMs(0x03, 12_300L))
        l.recordSent(0x01, 20_000L)
        assertEquals("batch requests keep the adapter 1 s plus a margin", 1_300L, l.delayMs(0x01, 20_000L))
        l.reset()
        assertEquals(0L, l.delayMs(0x04, 1_000L))
    }

    @Test
    fun stopJobIsExemptFromTheSpacingsButStillCountsInTheFivePerSecondLimit() {
        val l = ControlRateLimiter()
        l.recordSent(0x04, 1_000L)
        l.recordSent(0x03, 1_000L)
        l.recordSent(0x01, 1_000L)
        assertEquals("no 2 s / 5.3 s spacing for the stop", 0L, l.delayMs(AdapterWire.OP_STOP_JOB, 1_100L))
        l.recordSent(AdapterWire.OP_STOP_JOB, 1_100L)
        // it is one of the writes of the second: the limit of four holds the next ones
        assertEquals(900L, l.delayMs(AdapterWire.OP_STOP_JOB, 1_100L))
        assertEquals(900L, l.delayMs(0x02, 1_100L))
        // and a stop does not start a spacing of its own
        l.reset()
        l.recordSent(AdapterWire.OP_STOP_JOB, 5_000L)
        assertEquals(0L, l.delayMs(AdapterWire.OP_STOP_JOB, 5_001L))
    }

    @Test
    fun aFaultCodeRequestRefusedAsBusyDoesNotUseTheFiveSecondSlot() {
        val l = ControlRateLimiter()
        l.recordSent(0x04, 1_000L)
        l.recordRefused(1_050L, 0x04, AdapterWire.ERR_NOT_ALLOWED_NOW)
        assertEquals("only the refusal hold remains", 2_500L, l.delayMs(0x04, 1_050L))
        assertEquals(0L, l.delayMs(0x04, 3_550L))
        // an accepted request keeps its spacing
        l.recordSent(0x04, 4_000L)
        assertEquals(6_000L, l.delayMs(0x04, 4_000L))
    }

    // 10o: a request that supersedes an outstanding read (or follows its STOP_JOB) has no spacing; a read that ended keeps it
    @Test
    fun aSupersedingFaultCodeRequestHasNoSpacingButTheNextAfterItDoes() {
        val l = ControlRateLimiter()
        l.recordSent(0x04, 1_000L)
        assertEquals(5_700L, l.delayMs(0x04, 1_300L))
        l.forgetDtcSpacing()
        assertEquals("superseding: at once (the 4 per second limit is the only wait)", 0L, l.delayMs(0x04, 1_300L))
        l.recordSent(0x04, 1_300L)
        assertEquals("the superseding request itself starts the spacing for the next one", 6_000L, l.delayMs(0x04, 1_300L))
    }

    // a request refused for the spacing (0x83) did not start the adapter's timer: the retry waits for the hold and for the earlier ACCEPTED request, not 6 s from the refused write
    @Test
    fun aFaultCodeRequestRefusedForTheSpacingRetriesFromTheEarlierAcceptedOne() {
        val l = ControlRateLimiter()
        l.recordSent(0x04, 1_000L)
        l.recordSent(0x04, 5_300L) // arrived early at the adapter: 0x83
        l.recordRefused(5_350L, 0x04, AdapterWire.ERR_RATE_LIMITED)
        assertEquals("the hold of a refusal, the 6 s of the accepted one are over at 7 000", 2_500L, l.delayMs(0x04, 5_350L))
        assertEquals(0L, l.delayMs(0x04, 7_850L))
    }

    @Test
    fun offHasNoBatchSpacingAndIgnoresTheRefusalHold() {
        val l = ControlRateLimiter()
        l.recordSent(0x01, 1_000)
        assertEquals("a batch request waits for the spacing", 1_300L, l.delayMs(0x01, 1_000))
        assertEquals("OFF is never delayed 2.3 s", 0L, l.delayMs(0x01, 1_000, isOff = true))
        l.recordRefused(1_100, 0x01, AdapterWire.ERR_RATE_LIMITED)
        assertTrue(l.delayMs(0x01, 1_150) > 0)
        assertEquals("nor by the hold after a refusal", 0L, l.delayMs(0x01, 1_150, isOff = true))
    }

    // 17d (car test 17c, 17 x 0x83 on 0x01): on the slow idle link the earlier request ARRIVES late (up to ~1 s after the send), so 1.3 s send-to-send can be < 1 s at
    // the adapter. The next batch request also waits 1.1 s after the ACK of the accepted one (the arrival is before the ack): never < 1 s at the adapter
    @Test
    fun batchRequestsKeepOnePointOneSecondsAfterTheAckOfTheAcceptedOne() {
        val l = ControlRateLimiter()
        l.recordSent(0x01, 1_000L)
        l.recordAccepted(0x01, 1_900L) // ack after a 900 ms connection interval
        assertEquals("1.3 s after the send would be 2 300; the ack rule says 3 000", 2_000L, l.delayMs(0x01, 1_000L))
        assertEquals(0L, l.delayMs(0x01, 3_000L))
        // fast link: the send rule (1.3 s) stays the longer one, nothing is lowered
        l.reset()
        l.recordSent(0x01, 1_000L)
        l.recordAccepted(0x01, 1_020L)
        assertEquals(1_300L, l.delayMs(0x01, 1_000L))
        // an accepted OFF does not start the spacing (the adapter does not count it either)
        l.reset()
        l.recordAccepted(0x01, 5_000L, isOff = true)
        assertEquals(0L, l.delayMs(0x01, 5_100L))
    }

    // 17d: the 0x04 after an ended read: 6 s after the send OR 5.2 s after the ack of the accepted one, whichever is earlier (both put >= 5 s between the arrivals)
    @Test
    fun faultCodeSpacingEndsAtTheEarlierOfSendPlusSixAndAckPlusFivePointTwo() {
        val l = ControlRateLimiter()
        l.recordSent(0x04, 1_000L)
        l.recordAccepted(0x04, 1_100L)
        assertEquals("ack + 5.2 s = 6 300", 5_300L, l.delayMs(0x04, 1_000L))
        l.reset()
        l.recordSent(0x04, 1_000L)
        l.recordAccepted(0x04, 2_500L) // very slow ack
        assertEquals("send + 6 s = 7 000 is earlier", 6_000L, l.delayMs(0x04, 1_000L))
        // a new 0x04 sent: the ack of the earlier one no longer bounds it
        l.recordSent(0x04, 7_000L)
        assertEquals(6_000L, l.delayMs(0x04, 7_000L))
        // refused for the spacing: back to the earlier ACCEPTED one with its ack
        l.recordRefused(7_100L, 0x04, AdapterWire.ERR_RATE_LIMITED)
        assertEquals("hold 2.5 s; the accepted one allowed it from 7 000", 2_500L, l.delayMs(0x04, 7_100L))
    }

    // 17d (car test 17c: 0x04 held 2.5 s after a ticker 0x01 got 0x83, then LATE / 0x84): a 0x83 of another opcode does not hold the 0x04; its own refusals and 0x84 still do
    @Test
    fun aSpacingRefusalOfAnotherOpcodeDoesNotHoldTheFaultCodeRequest() {
        val l = ControlRateLimiter()
        l.recordRefused(5_000L, 0x01, AdapterWire.ERR_RATE_LIMITED)
        assertEquals("the 0x04 has its own adapter timer", 0L, l.delayMs(0x04, 5_000L))
        assertEquals("everything else keeps the hold", 2_500L, l.delayMs(0x03, 5_000L))
        assertTrue(l.delayMs(0x01, 5_000L) >= 2_500L)
        l.recordRefused(6_000L, 0x02, AdapterWire.ERR_RATE_LIMITED)
        assertEquals(0L, l.delayMs(0x04, 6_000L))
        l.recordRefused(7_000L, 0x01, AdapterWire.ERR_NOT_ALLOWED_NOW)
        assertEquals("a 0x84 (gate / state) holds the 0x04 too", 2_500L, l.delayMs(0x04, 7_000L))
        l.recordRefused(10_000L, 0x04, AdapterWire.ERR_RATE_LIMITED)
        assertEquals("its own 0x83 holds it", 2_500L, l.delayMs(0x04, 10_000L))
        l.recordRefused(20_000L)
        assertEquals("an unknown refusal holds it", 2_500L, l.delayMs(0x04, 20_000L))
    }

    @Test
    fun offStillCountsInThePerSecondLimit() {
        val l = ControlRateLimiter(perSecond = 4)
        repeat(4) { l.recordSent(0x01, 1_000L + it) }
        assertTrue(l.delayMs(0x01, 1_010, isOff = true) > 0)
        assertEquals(0L, l.delayMs(0x01, 2_100, isOff = true))
    }
}
