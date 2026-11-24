package com.smsoft.carnavigationhelper.data.server

import com.smsoft.carnavigationhelper.data.server.ContentServerRules.HeadTooLargeException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.ByteArrayInputStream
import java.net.InetAddress
import java.net.SocketTimeoutException

class ContentServerRulesTest {

    private fun head(text: String, checkDeadline: () -> Unit = {}) =
        ContentServerRules.readRequestHead(ByteArrayInputStream(text.toByteArray(Charsets.ISO_8859_1)), checkDeadline)

    @Test
    fun subfolderIsSkippedOnlyWhenParentNoLongerListsIt() {
        assertTrue(ContentServerRules.shouldSkipSubfolder(setOf("a", "b"), "c"))
        assertTrue(ContentServerRules.shouldSkipSubfolder(emptySet(), "c"))
        assertFalse(ContentServerRules.shouldSkipSubfolder(setOf("a", "c"), "c"))
    }

    @Test
    fun servableNames() {
        assertTrue(ContentServerRules.isServableName("Album/CD 1/01.mp3"))
        assertTrue(ContentServerRules.isServableName("a.FLAC"))
        assertFalse(ContentServerRules.isServableName("cover.jpg"))
        assertFalse(ContentServerRules.isServableName(".hidden/a.mp3"))
        assertFalse(ContentServerRules.isServableName("Album/../a.mp3"))
        assertFalse(ContentServerRules.isServableName("Album\\a.mp3"))
        assertFalse(ContentServerRules.isServableName("Album//a.mp3"))
    }

    @Test
    fun syncTempFilesAreNeverServed() {
        // The temp name as requested, and as Android's provider really stores it (audio extension appended)
        assertFalse(ContentServerRules.isServableName("Album/01.mp3.sync.part"))
        assertFalse(ContentServerRules.isServableName("Album/01.mp3.sync.part.mp3"))
        assertFalse(ContentServerRules.isServableName("Album/01.mp3.sync.part (1).mp3"))
        // A folder that happens to contain the marker does not hide its files
        assertTrue(ContentServerRules.isServableName("x.sync.part/01.mp3"))
    }

    @Test
    fun localPeers() {
        fun local(ip: String) = ContentServerRules.isLocalPeer(InetAddress.getByName(ip))
        assertTrue(local("192.168.1.20"))
        assertTrue(local("10.0.0.5"))
        assertTrue(local("172.20.1.1"))
        assertTrue(local("169.254.3.4"))
        assertTrue(local("127.0.0.1"))
        assertTrue(local("100.101.102.103"))
        assertTrue(local("fe80::1"))
        assertTrue(local("fd12:3456::1"))
        assertTrue(local("::1"))
        assertFalse(local("8.8.8.8"))
        assertFalse(local("172.32.0.1"))
        assertFalse(local("100.128.0.1"))
        assertFalse(local("2001:db8::1"))
        assertFalse(ContentServerRules.isLocalPeer(null))
    }

    @Test
    fun peersInsideAnOwnInterfacePrefix() {
        fun prefix(ip: String, length: Int) = ContentServerRules.OnLinkPrefix(InetAddress.getByName(ip), length)
        fun local(ip: String, vararg onLink: ContentServerRules.OnLinkPrefix) =
            ContentServerRules.isLocalPeer(InetAddress.getByName(ip), onLink.toList())
        val homeV6 = prefix("2001:db8:1:2::5", 64)
        // Same LAN over global IPv6
        assertTrue(local("2001:db8:1:2:abcd::9", homeV6))
        assertFalse(local("2001:db8:1:3::9", homeV6))
        assertFalse(local("2001:db8:1:2::9"))
        // Public IPv4 LAN
        assertTrue(local("203.0.113.40", prefix("203.0.113.7", 24)))
        assertFalse(local("203.0.114.40", prefix("203.0.113.7", 24)))
        // A prefix too wide to be one link never admits anyone
        assertFalse(local("2001:db9::1", prefix("2001:db8::5", 0)))
        assertFalse(local("2001:db8:ffff::1", prefix("2001:db8::5", 32)))
        assertFalse(local("8.8.8.8", prefix("8.1.1.1", 4)))
        // Families never mix
        assertFalse(local("203.0.113.40", homeV6))
    }

    @Test
    fun ipv4MappedPeers() {
        val mapped = ByteArray(16).also {
            it[10] = 0xFF.toByte(); it[11] = 0xFF.toByte()
            it[12] = 192.toByte(); it[13] = 168.toByte(); it[14] = 1; it[15] = 9
        }
        assertTrue(ContentServerRules.isLocalPeer(InetAddress.getByAddress(mapped)))
        val publicMapped = mapped.copyOf().also { it[12] = 8; it[13] = 8; it[14] = 8; it[15] = 8 }
        assertFalse(ContentServerRules.isLocalPeer(InetAddress.getByAddress(publicMapped)))
    }

    @Test
    fun authorization() {
        val key = "0123456789abcdef!"
        assertTrue(ContentServerRules.isAuthorized("Bearer $key", key))
        assertTrue(ContentServerRules.isAuthorized("bearer   $key  ", key))
        assertFalse(ContentServerRules.isAuthorized("Basic $key", key))
        assertFalse(ContentServerRules.isAuthorized("Bearer wrong", key))
        assertFalse(ContentServerRules.isAuthorized(null, key))
        assertFalse(ContentServerRules.isAuthorized("Bearer ", ""))
        // Non-ASCII header bytes (read as Latin-1) never match and never throw
        assertFalse(ContentServerRules.isAuthorized("Bearer tästÿ", key))
    }

    @Test
    fun decodeNameKeepsPlusAndSlashes() {
        // Car app style: whole name encoded, %2F separators
        assertEquals(
            "Album/CD 1/01 Rock+Roll 50% #1 (Live).mp3",
            ContentServerRules.decodeName("Album%2FCD%201%2F01%20Rock%2BRoll%2050%25%20%231%20%28Live%29.mp3"),
        )
        // cyp style: parts encoded, raw separators
        assertEquals(
            "Album/CD 1/01 Rock+Roll 50% #1 (Live).mp3",
            ContentServerRules.decodeName("Album/CD%201/01%20Rock%2BRoll%2050%25%20%231%20(Live).mp3"),
        )
        assertEquals("a+b.mp3", ContentServerRules.decodeName("a+b.mp3"))
        assertEquals("Björk/a.mp3", ContentServerRules.decodeName("Bj%C3%B6rk/a.mp3"))
    }

    @Test(expected = IllegalArgumentException::class)
    fun decodeNameRejectsBadEscape() {
        ContentServerRules.decodeName("100%")
    }

    @Test
    fun readsHeadAndKeepsOnlyAuthorization() {
        val h = head("GET /api/v1/files HTTP/1.1\r\nHost: x\r\nAUTHORIZATION: Bearer abc\r\nX-Other: 1\r\n\r\nbody")!!
        assertEquals("GET", h.method)
        assertEquals("/api/v1/files", h.target)
        assertEquals("Bearer abc", h.authorization)
    }

    @Test
    fun emptyConnectionGivesNoHead() {
        assertNull(head(""))
    }

    @Test
    fun malformedRequestLineGivesEmptyTarget() {
        assertEquals("", head("GARBAGE\r\n\r\n")!!.target)
    }

    @Test
    fun tooManyHeaderLinesAreRefused() {
        val text = buildString {
            append("GET / HTTP/1.1\r\n")
            repeat(ContentServerRules.MAX_HEADER_LINES + 1) { append("X-$it: 1\r\n") }
            append("\r\n")
        }
        try {
            head(text)
            fail("expected HeadTooLargeException")
        } catch (_: HeadTooLargeException) {
        }
    }

    @Test
    fun tooManyHeadBytesAreRefused() {
        val text = "GET / HTTP/1.1\r\nX-Big: " + "a".repeat(ContentServerRules.MAX_HEAD_BYTES) + "\r\n\r\n"
        try {
            head(text)
            fail("expected HeadTooLargeException")
        } catch (_: HeadTooLargeException) {
        }
    }

    @Test
    fun headAtTheLimitsIsAccepted() {
        val text = buildString {
            append("GET / HTTP/1.1\r\n")
            repeat(ContentServerRules.MAX_HEADER_LINES) { append("X-$it: 1\r\n") }
            append("\r\n")
        }
        assertEquals("/", head(text)!!.target)
    }

    @Test(expected = SocketTimeoutException::class)
    fun deadlineIsCheckedWhileReading() {
        var bytes = 0
        head("GET / HTTP/1.1\r\nHost: x\r\n\r\n") {
            if (++bytes > 5) throw SocketTimeoutException("too slow")
        }
    }

    @Test
    fun cellularInterfaces() {
        for (n in listOf("rmnet_data1", "ccmni0", "v4-rmnet_data2", "clat4", "pdp0", "ppp0", "RMNET1", "seth_lte0", "sipa_eth1", "wwan0")) {
            assertTrue(n, ContentServerRules.isCellularInterface(n))
        }
        for (n in listOf("wlan0", "eth0", "ap0", "lo", "tun0", "swlan0")) {
            assertFalse(n, ContentServerRules.isCellularInterface(n))
        }
        assertFalse(ContentServerRules.isCellularInterface(null))
    }

    @Test
    fun listingIsNewestFirstThenByName() {
        val items = listOf("b" to 100L, "a" to 100L, "c" to 300L, "d" to 0L)
        val sorted = ContentServerRules.sortForListing(items, { it.second }, { it.first }).map { it.first }
        assertEquals(listOf("c", "a", "b", "d"), sorted)
    }

    @Test
    fun missingDocumentIsNotFoundButSecurityIsNot() {
        assertTrue(ContentServerRules.isMissingDocument(IllegalArgumentException("Failed to determine child")))
        assertTrue(ContentServerRules.isMissingDocument(java.io.FileNotFoundException("gone")))
        assertFalse(ContentServerRules.isMissingDocument(SecurityException("grant lost")))
        assertFalse(ContentServerRules.isMissingDocument(java.io.IOException("read error")))
    }

    @Test
    fun requestCounterReportsFirstAndLast() {
        val c = ContentServerRules.RequestCounter()
        assertTrue(c.begin())
        assertFalse(c.begin())
        assertFalse(c.end())
        assertTrue(c.end())
        assertFalse(c.end())
        assertTrue(c.begin())
    }
}
