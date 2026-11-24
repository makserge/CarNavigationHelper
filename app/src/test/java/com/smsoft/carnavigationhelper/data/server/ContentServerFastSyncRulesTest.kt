package com.smsoft.carnavigationhelper.data.server

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

// Rules added for the fixes of the Android fast-sync review (M5, M6, L9)
class ContentServerFastSyncRulesTest {
    @Test
    fun theBoxAdvertisesOneStreamWhileItNavigates() {
        assertEquals(ContentServerRules.MAX_STREAMS, ContentServerRules.streamLimit(false))
        assertEquals(1, ContentServerRules.streamLimit(true))
    }

    @Test
    fun theLimiterRefusesTheStreamsAboveTheCurrentLimit() {
        val limiter = ContentServerRules.StreamLimiter()
        assertTrue(limiter.tryEnter(1))
        // Navigation started: a second stream and a probe are refused
        assertFalse(limiter.tryEnter(1))
        assertEquals(1, limiter.inUse)
        // Not restricted: the same limiter lets eight through
        limiter.leave()
        repeat(8) { assertTrue(limiter.tryEnter(8)) }
        assertFalse(limiter.tryEnter(8))
        repeat(20) { limiter.leave() }
        assertEquals(0, limiter.inUse)
        assertTrue(limiter.tryEnter(1))
    }

    @Test
    fun anIdleConnectionGivesItsThreadBackSoonerWhenOthersWait() {
        assertFalse(ContentServerRules.idleExpired(1_500, othersWaiting = true))
        assertTrue(ContentServerRules.idleExpired(2_000, othersWaiting = true))
        assertFalse(ContentServerRules.idleExpired(14_500, othersWaiting = false))
        assertTrue(ContentServerRules.idleExpired(15_000, othersWaiting = false))
    }

    @Test
    fun aSaturatedServerAnswersWithA503AndRetryAfterNotAReset() {
        val text = String(ContentServerRules.busyAnswer(8), Charsets.US_ASCII)
        assertTrue(text.startsWith("HTTP/1.1 503 Service Unavailable\r\n"))
        assertTrue(text.contains("Retry-After: 2\r\n"))
        assertTrue(text.contains("X-Max-Streams: 8\r\n"))
        assertTrue(text.contains("Content-Length: 0\r\n"))
        assertTrue(text.endsWith("\r\n\r\n"))
        assertTrue(String(ContentServerRules.busyAnswer(1), Charsets.US_ASCII).contains("X-Max-Streams: 1\r\n"))
    }

    @Test
    fun aWriteWithoutProgressIsCutAfterThirtySeconds() {
        assertFalse(ContentServerRules.writeStalled(1_000, 30_999))
        assertTrue(ContentServerRules.writeStalled(1_000, 31_000))
    }

    @Test
    fun theEtagUsesTheOpenedFilesModificationTimeWhenItIsKnown() {
        // The listing is up to ten minutes old: a file rewritten at the same size since then has another fstat time
        assertEquals(1_700_000_005_000L, ContentServerRules.fileMtimeMs(1_700_000_005L, 1_700_000_000_000L))
        assertEquals(1_700_000_000_000L, ContentServerRules.fileMtimeMs(null, 1_700_000_000_000L))
        assertEquals(1_700_000_000_000L, ContentServerRules.fileMtimeMs(0L, 1_700_000_000_000L))
        val before = ContentServerRules.etag(1000, ContentServerRules.fileMtimeMs(1_700_000_000L, 1_700_000_000_000L))
        val after = ContentServerRules.etag(1000, ContentServerRules.fileMtimeMs(1_700_000_700L, 1_700_000_000_000L))
        assertTrue(before != after)
    }
}
