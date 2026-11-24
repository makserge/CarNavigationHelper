package com.smsoft.carnavigationhelper.data.maps

import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.util.concurrent.atomic.AtomicInteger

class RegionSafetyTest {
    // ---- file locks (B1) ----

    @Test
    fun sameFileGivesTheSameLockEvenThroughAnotherSpelling() {
        val dir = java.nio.file.Files.createTempDirectory("locks").toFile()
        try {
            val a = File(dir, "x-tiles.tar")
            val b = File(File(dir, "sub/.."), "x-tiles.tar")
            assertSame(FileLocks.mutexFor(a), FileLocks.mutexFor(b))
            assertTrue(FileLocks.mutexFor(File(dir, "y.tar")) !== FileLocks.mutexFor(a))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun withLocksIsExclusivePerFile() {
        val file = File(java.nio.file.Files.createTempDirectory("excl").toFile(), "f.tar")
        val inside = AtomicInteger()
        val maxInside = AtomicInteger()
        runBlocking {
            (1..6).map {
                async(kotlinx.coroutines.Dispatchers.Default) {
                    FileLocks.withLocks(listOf(file)) {
                        maxInside.set(maxOf(maxInside.get(), inside.incrementAndGet()))
                        delay(15)
                        inside.decrementAndGet()
                    }
                }
            }.awaitAll()
        }
        assertEquals(1, maxInside.get())
        file.parentFile.deleteRecursively()
    }

    @Test
    fun withLocksInOppositeOrderDoesNotDeadlock() {
        val dir = java.nio.file.Files.createTempDirectory("order").toFile()
        val a = File(dir, "a.tar")
        val b = File(dir, "b.tar")
        runBlocking {
            listOf(listOf(a, b), listOf(b, a), listOf(a, b), listOf(b, a)).map { files ->
                async(kotlinx.coroutines.Dispatchers.Default) { FileLocks.withLocks(files) { delay(5) } }
            }.awaitAll()
        }
        dir.deleteRecursively()
    }

    // ---- name rules (M7) ----

    @Test
    fun regionIdsFollowTheAddOnRegex() {
        assertTrue(RegionNames.isValidId("oberpfalz"))
        assertTrue(RegionNames.isValidId("bayern-nord_2"))
        assertFalse(RegionNames.isValidId("a"))
        assertFalse(RegionNames.isValidId("Upper"))
        assertFalse(RegionNames.isValidId("-x"))
        assertFalse(RegionNames.isValidId("x/y"))
        assertFalse(RegionNames.isValidId("x".repeat(42)))
    }

    @Test
    fun ownFilesOnly() {
        assertTrue(RegionNames.isOwnFile("oberpfalz", null, RegionFileKind.MAP, "oberpfalz.pmtiles"))
        assertFalse(RegionNames.isOwnFile("oberpfalz", null, RegionFileKind.MAP, "germany.pmtiles"))
        assertTrue(RegionNames.isOwnFile("oberpfalz", null, RegionFileKind.PLACES, "oberpfalz-places.sqlite"))
        assertFalse(RegionNames.isOwnFile("oberpfalz", null, RegionFileKind.PLACES, "other-places.sqlite"))
        assertTrue(RegionNames.isOwnFile("oberpfalz", null, RegionFileKind.ROUTING, "oberpfalz-tiles.tar"))
        assertFalse(RegionNames.isOwnFile("oberpfalz", null, RegionFileKind.ROUTING, "mittelfranken-tiles.tar"))
        // The routing group names: <group>-<sha8>-tiles.tar (and the plain form)
        assertTrue(RegionNames.isOwnFile("oberpfalz", "bayern-nord", RegionFileKind.ROUTING, "bayern-nord-51241e64-tiles.tar"))
        assertTrue(RegionNames.isOwnFile("oberpfalz", "bayern-nord", RegionFileKind.ROUTING, "bayern-nord-tiles.tar"))
        assertFalse(RegionNames.isOwnFile("oberpfalz", "bayern-nord", RegionFileKind.ROUTING, "bayern-sued-51241e64-tiles.tar"))
        assertFalse(RegionNames.isOwnFile("oberpfalz", "bayern-nord", RegionFileKind.ROUTING, "bayern-nord-XYZ-tiles.tar"))
        // Without a group the group name does not count
        assertFalse(RegionNames.isOwnFile("oberpfalz", null, RegionFileKind.ROUTING, "bayern-nord-51241e64-tiles.tar"))
        assertFalse(RegionNames.isOwnFile("Bad Id", null, RegionFileKind.MAP, "Bad Id.pmtiles"))
    }

    // ---- cleartext (M2) ----

    @Test
    fun httpToAPublicHostWarns() {
        assertEquals(TokenRisk.CLEARTEXT_PUBLIC, CleartextCheck.risk("http://ha.example.org:8123"))
        assertEquals(TokenRisk.CLEARTEXT_PUBLIC, CleartextCheck.risk("http://8.8.8.8:8123"))
        assertEquals(TokenRisk.CLEARTEXT_PUBLIC, CleartextCheck.risk("http://172.32.0.1"))
        assertEquals(TokenRisk.CLEARTEXT_PUBLIC, CleartextCheck.risk("HTTP://203.0.113.9/path"))
    }

    @Test
    fun httpsPrivateAndEmptyAddressesDoNotWarn() {
        assertEquals(TokenRisk.NONE, CleartextCheck.risk("https://ha.example.org"))
        assertEquals(TokenRisk.NONE, CleartextCheck.risk(""))
        assertEquals(TokenRisk.NONE, CleartextCheck.risk("not an address"))
        for (host in listOf("192.168.8.233", "10.1.2.3", "172.16.0.1", "172.31.255.1", "127.0.0.1", "169.254.1.1", "100.64.0.9")) {
            assertEquals(host, TokenRisk.NONE, CleartextCheck.risk("http://$host:8123"))
        }
        for (host in listOf("localhost", "homeassistant", "homeassistant.local", "nas.lan", "[::1]", "[fd12:3456::1]", "[fe80::1]")) {
            assertEquals(host, TokenRisk.NONE, CleartextCheck.risk("http://$host:8123"))
        }
    }

    @Test
    fun privateHostEdges() {
        assertFalse(CleartextCheck.isPrivateHost(""))
        assertFalse(CleartextCheck.isPrivateHost("172.15.0.1"))
        assertFalse(CleartextCheck.isPrivateHost("192.169.1.1"))
        assertFalse(CleartextCheck.isPrivateHost("300.1.1.1"))
        assertFalse(CleartextCheck.isPrivateHost("[2001:db8::1]"))
        assertFalse(CleartextCheck.isPrivateHost("example.com"))
    }

    // ---- notification ids (L7) ----

    @Test
    fun notificationIdsAreDistinctPerRegionAndKind() {
        val ids = listOf("oberpfalz", "niederbayern", "oberbayern", "mittelfranken", "bayern-nord", "a1", "a2", "b1", "b2", "Aa", "Bc")
        val all = ids.flatMap { listOf(RegionNotificationIds.running(it), RegionNotificationIds.result(it)) }
        assertEquals(all.size, all.toSet().size)
        assertNotEquals(RegionNotificationIds.running("x1"), RegionNotificationIds.result("x1"))
        // The old scheme folded the hash to 8 bits: these two collided
        val (a, b) = collidingOldIds()
        assertNotEquals(RegionNotificationIds.running(a), RegionNotificationIds.running(b))
    }

    private fun collidingOldIds(): Pair<String, String> {
        val seen = HashMap<Int, String>()
        for (i in 0 until 5000) {
            val id = "region-$i"
            val old = id.hashCode() and 0xff
            seen[old]?.let { return it to id }
            seen[old] = id
        }
        error("no collision found")
    }
}
