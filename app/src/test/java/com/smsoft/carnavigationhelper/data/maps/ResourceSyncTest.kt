package com.smsoft.carnavigationhelper.data.maps

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ResourceSyncTest {
    private val sha = "a".repeat(64)
    private fun manifest(vararg entries: String) = """{"version":1,"resources":[${entries.joinToString(",")}]}"""
    private fun entry(name: String, size: Long = 100, hash: String = sha, kind: String = "chargers") =
        """{"kind":"$kind","name":"$name","size":$size,"sha256":"$hash"}"""

    @Test fun parsesValidEntries() {
        val list = ResourceManifest.parse(manifest(entry("chargers-de.sqlite"), entry("chargers-at.sqlite", 5, "B".repeat(64))))
        assertEquals(listOf("chargers-de.sqlite", "chargers-at.sqlite"), list.map { it.name })
        assertEquals("b".repeat(64), list[1].sha256)
    }

    @Test fun skipsBadEntriesAndDuplicates() {
        val list = ResourceManifest.parse(
            manifest(
                entry("../x.sqlite"), entry("a b.sqlite"), entry("notes.txt"), entry("ok.sqlite", size = 0),
                entry("ok.sqlite", hash = "zz"), entry("ok.sqlite", kind = "maps"),
                entry("ok.sqlite", size = ResourceManifest.MAX_BYTES + 1),
                entry("good.sqlite"), entry("good.sqlite"),
            ),
        )
        assertEquals(listOf("good.sqlite"), list.map { it.name })
    }

    @Test fun garbageGivesAnEmptyList() {
        assertTrue(ResourceManifest.parse("not json").isEmpty())
        assertTrue(ResourceManifest.parse("""{"resources":5}""").isEmpty())
        assertTrue(ResourceManifest.parse("[]").isEmpty())
    }

    private val r = RemoteResource("chargers", "c.sqlite", 100, sha)

    @Test fun fetchesMissingChangedAndKeepsCurrent() {
        // missing
        assertEquals(listOf(r), ResourceManifest.toFetch(listOf(r), { null }, { null }))
        // other size
        assertEquals(listOf(r), ResourceManifest.toFetch(listOf(r), { 99L }, { sha }))
        // same size, other hash
        assertEquals(listOf(r), ResourceManifest.toFetch(listOf(r), { 100L }, { "b".repeat(64) }))
        // identical
        assertTrue(ResourceManifest.toFetch(listOf(r), { 100L }, { sha.uppercase() }).isEmpty())
        // unreadable local file with the same size is replaced
        assertEquals(listOf(r), ResourceManifest.toFetch(listOf(r), { 100L }, { null }))
    }

    @Test fun hashIsNotComputedWhenTheSizeDiffers() {
        var asked = false
        ResourceManifest.toFetch(listOf(r), { 5L }, { asked = true; sha })
        assertFalse(asked)
    }

    @Test fun spaceNeedsTheFileAndTheReserve() {
        assertTrue(ResourceManifest.hasSpace(r, 100 + RegionDownloader.RESERVE_BYTES))
        assertFalse(ResourceManifest.hasSpace(r, 100 + RegionDownloader.RESERVE_BYTES - 1))
    }
}
