package com.smsoft.carnavigationhelper.data.server

import com.smsoft.carnavigationhelper.data.server.ContentServerRules.ListingAction
import com.smsoft.carnavigationhelper.data.server.ContentServerRules.RangePlan
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream

class ContentServerRangeRulesTest {
    private val size = 1000L
    private val mtime = 1_700_000_000_000L
    private val etag = ContentServerRules.etag(size, mtime)

    private fun plan(range: String?, ifRange: String? = null, fileSize: Long = size) =
        ContentServerRules.planRange(range, ifRange, fileSize, ContentServerRules.etag(fileSize, mtime), mtime)

    private fun head(text: String) =
        ContentServerRules.readRequestHead(ByteArrayInputStream(text.toByteArray(Charsets.ISO_8859_1)))!!

    // ---- Range ----

    @Test
    fun noRangeHeaderIsTheWholeFile() {
        assertEquals(RangePlan.Whole, plan(null))
    }

    @Test
    fun closedOpenAndSuffixRanges() {
        assertEquals(RangePlan.Partial(0, 99), plan("bytes=0-99"))
        assertEquals(RangePlan.Partial(500, 999), plan("bytes=500-"))
        assertEquals(RangePlan.Partial(900, 999), plan("bytes=-100"))
        assertEquals(RangePlan.Partial(0, 999), plan("bytes=-5000"))
        assertEquals(100L, (plan("bytes=0-99") as RangePlan.Partial).length)
    }

    @Test
    fun theEndIsCutAtTheFileSize() {
        assertEquals(RangePlan.Partial(990, 999), plan("bytes=990-5000"))
    }

    @Test
    fun aRangeBehindTheEndIsNotSatisfiable() {
        assertEquals(RangePlan.NotSatisfiable, plan("bytes=1000-"))
        assertEquals(RangePlan.NotSatisfiable, plan("bytes=5000-6000"))
        assertEquals(RangePlan.NotSatisfiable, plan("bytes=-0"))
    }

    @Test
    fun anUnusableRangeIsIgnored() {
        assertEquals(RangePlan.Whole, plan("bytes=0-1,5-9"))
        assertEquals(RangePlan.Whole, plan("items=0-9"))
        assertEquals(RangePlan.Whole, plan("bytes=abc"))
        assertEquals(RangePlan.Whole, plan("bytes=9-3"))
        assertEquals(RangePlan.Whole, plan("bytes=x-5"))
        assertEquals(RangePlan.Whole, plan("bytes=5-y"))
        assertEquals(RangePlan.Whole, plan("garbage"))
    }

    @Test
    fun unitsAreCaseInsensitiveAndSpacesAreTolerated() {
        assertEquals(RangePlan.Partial(10, 19), plan("Bytes= 10-19 "))
    }

    // ---- If-Range ----

    @Test
    fun ifRangeWithTheStrongEtagKeepsTheRange() {
        assertEquals(RangePlan.Partial(10, 19), plan("bytes=10-19", ifRange = etag))
    }

    @Test
    fun ifRangeWithAnotherEtagGivesTheWholeFile() {
        assertEquals(RangePlan.Whole, plan("bytes=10-19", ifRange = "\"other\""))
    }

    @Test
    fun aWeakEtagInIfRangeNeverMatches() {
        assertEquals(RangePlan.Whole, plan("bytes=10-19", ifRange = "W/$etag"))
    }

    @Test
    fun ifRangeWithTheLastModifiedDateKeepsTheRange() {
        assertEquals(RangePlan.Partial(10, 19), plan("bytes=10-19", ifRange = ContentServerRules.httpDate(mtime)))
        assertEquals(RangePlan.Whole, plan("bytes=10-19", ifRange = ContentServerRules.httpDate(mtime + 5000)))
    }

    @Test
    fun theEtagChangesWithSizeAndDate() {
        assertEquals(etag, ContentServerRules.etag(size, mtime))
        assertTrue(etag != ContentServerRules.etag(size + 1, mtime))
        assertTrue(etag != ContentServerRules.etag(size, mtime + 1))
        assertTrue(etag.startsWith("\"") && !etag.startsWith("W/"))
    }

    @Test
    fun httpDateIsRfc1123InGmt() {
        assertEquals("Tue, 14 Nov 2023 22:13:20 GMT", ContentServerRules.httpDate(mtime))
    }

    // ---- the request head and keep-alive ----

    @Test
    fun theHeadKeepsRangeIfRangeAndConnection() {
        val h = head("GET /api/v1/files/a.mp3 HTTP/1.1\r\nAuthorization: Bearer k\r\nRange: bytes=5-\r\nIf-Range: \"x\"\r\nConnection: keep-alive\r\n\r\n")
        assertEquals("bytes=5-", h.range)
        assertEquals("\"x\"", h.ifRange)
        assertEquals("Bearer k", h.authorization)
        assertTrue(h.keepAliveRequested)
        assertFalse(h.closeRequested)
        assertFalse(h.http10)
    }

    @Test
    fun http11KeepsTheConnectionUnlessTheClientClosesIt() {
        assertTrue(ContentServerRules.keepAlive(head("GET / HTTP/1.1\r\n\r\n")))
        assertFalse(ContentServerRules.keepAlive(head("GET / HTTP/1.1\r\nConnection: close\r\n\r\n")))
        assertFalse(ContentServerRules.keepAlive(head("GET / HTTP/1.1\r\nConnection: TE, Close\r\n\r\n")))
    }

    @Test
    fun http10ClosesUnlessKeepAliveIsAsked() {
        assertFalse(ContentServerRules.keepAlive(head("GET / HTTP/1.0\r\n\r\n")))
        assertTrue(ContentServerRules.keepAlive(head("GET / HTTP/1.0\r\nConnection: keep-alive\r\n\r\n")))
    }

    @Test
    fun aHeadWithoutTheNewHeadersHasNoRangeAndKeepsAlive() {
        val h = head("GET /api/v1/files HTTP/1.1\r\nAuthorization: Bearer k\r\n\r\n")
        assertNull(h.range)
        assertNull(h.ifRange)
        assertTrue(ContentServerRules.keepAlive(h))
    }

    // ---- the probe ----

    @Test
    fun probeAsksForMegabytesWithADefaultAndACap() {
        assertEquals(32L * 1024 * 1024, ContentServerRules.probeBytes("/api/probe"))
        assertEquals(8L * 1024 * 1024, ContentServerRules.probeBytes("/api/probe?mb=8"))
        assertEquals(256L * 1024 * 1024, ContentServerRules.probeBytes("/api/probe?mb=100000"))
        assertEquals(1024L * 1024, ContentServerRules.probeBytes("/api/probe?mb=0"))
        assertEquals(32L * 1024 * 1024, ContentServerRules.probeBytes("/api/probe?mb=abc"))
        assertEquals(4L * 1024 * 1024, ContentServerRules.probeBytes("/api/probe?x=1&mb=4"))
    }

    @Test
    fun otherTargetsAreNotTheProbe() {
        assertNull(ContentServerRules.probeBytes("/api/v1/files"))
        assertNull(ContentServerRules.probeBytes("/api/probe/disk"))
    }

    @Test
    fun theServerAllowsEightStreams() {
        assertEquals(8, ContentServerRules.MAX_STREAMS)
    }

    // ---- the cached listing ----

    private fun action(age: Long?, known: Boolean) =
        ContentServerRules.listingAction(age, known, ttlMs = 30_000, maxStaleMs = 600_000, missRebuildMs = 5_000)

    @Test
    fun withoutACacheTheRequestWalks() {
        assertEquals(ListingAction.REBUILD_WAIT, action(null, false))
        assertEquals(ListingAction.REBUILD_WAIT, action(null, true))
    }

    @Test
    fun aKnownFileIsServedFromTheCacheEvenWhileItIsStale() {
        assertEquals(ListingAction.SERVE, action(1_000, true))
        assertEquals(ListingAction.SERVE_AND_REBUILD, action(31_000, true))
        assertEquals(ListingAction.SERVE_AND_REBUILD, action(599_000, true))
    }

    @Test
    fun aCacheOlderThanTheLimitIsWalkedAgainBeforeServing() {
        assertEquals(ListingAction.REBUILD_WAIT, action(601_000, true))
    }

    @Test
    fun anUnknownNameWaitsForANewWalkOnlyEveryFewSeconds() {
        assertEquals(ListingAction.SERVE, action(1_000, false))
        assertEquals(ListingAction.REBUILD_WAIT, action(5_000, false))
        assertEquals(ListingAction.REBUILD_WAIT, action(20_000, false))
    }
}
