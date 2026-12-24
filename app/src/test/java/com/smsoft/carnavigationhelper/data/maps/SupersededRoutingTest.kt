package com.smsoft.carnavigationhelper.data.maps

import com.smsoft.carnavigationhelper.nav.RoutingTileDir
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class SupersededRoutingTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private fun file(dir: File, name: String) = File(dir, name).apply { writeText("x") }

    @Test
    fun oldHashOfTheSameGroupIsDeletedWithItsFolderAndPartFiles() {
        val dir = tmp.newFolder("routing")
        file(dir, "germany-d694e112-tiles.tar")
        File(dir, "germany-d694e112-tiles.tar.d").mkdirs()
        file(dir, "germany-d694e112-tiles.tar.part")
        val keep = file(dir, "germany-7e86264e-tiles.tar")
        assertEquals(1, RegionStore.deleteSupersededRouting(dir, keep.name))
        assertTrue(keep.exists())
        assertFalse(File(dir, "germany-d694e112-tiles.tar").exists())
        assertFalse(File(dir, "germany-d694e112-tiles.tar.d").exists())
        assertFalse(File(dir, "germany-d694e112-tiles.tar.part").exists())
    }

    @Test
    fun otherGroupsAndOwnRegionFilesStay() {
        val dir = tmp.newFolder("routing")
        val other = file(dir, "austria-11111111-tiles.tar")
        val own = file(dir, "bremen-tiles.tar")
        val keep = file(dir, "germany-7e86264e-tiles.tar")
        assertEquals(0, RegionStore.deleteSupersededRouting(dir, keep.name))
        assertTrue(other.exists() && own.exists() && keep.exists())
    }

    @Test
    fun anUngroupedNameDeletesNothing() {
        val dir = tmp.newFolder("routing")
        val a = file(dir, "germany-d694e112-tiles.tar")
        assertEquals(0, RegionStore.deleteSupersededRouting(dir, "bremen-tiles.tar"))
        assertTrue(a.exists())
    }

    private fun ready(tar: File) {
        val d = RoutingTileDir.dirFor(tar).apply { mkdirs() }
        File(d, RoutingTileDir.MARKER).writeText(RoutingTileDir.stamp(tar))
    }

    @Test
    fun theOldExtractWorksUntilALargeNewOneIsUnpacked() {
        val dir = tmp.newFolder("routing")
        val old = file(dir, "germany-d694e112-tiles.tar").also { ready(it) }
        val useless = file(dir, "germany-aaaaaaaa-tiles.tar") // large and never unpacked
        val new = file(dir, "germany-7e86264e-tiles.tar")
        // the old one is even larger: it must not hold the new one up
        val sizeOf: (File) -> Long = { RoutingTileDir.LIMIT_BYTES + if (it == old) 5 else 1 }
        assertEquals(1, RegionStore.deleteSupersededRouting(dir, new.name, sizeOf))
        assertFalse(useless.exists())
        val waiting = RoutingTileDir.choose(dir.listFiles()!!.toList(), sizeOf)
        assertEquals(RoutingTileDir.Choice(old, RoutingTileDir.dirFor(old), new), waiting)
        ready(new)
        assertEquals(new, RoutingTileDir.choose(dir.listFiles()!!.toList(), sizeOf).tar)
        assertEquals(1, RoutingTileDir.deleteSupersededBy(new))
        assertEquals(setOf(new.name, new.name + ".d"), dir.list()!!.toSet())
    }

    @Test
    fun anOldExtractNobodyWaitsWithIsDeleted() {
        val dir = tmp.newFolder("routing")
        val old = file(dir, "germany-d694e112-tiles.tar").also { ready(it) }
        val larger = file(dir, "europe-11111111-tiles.tar").also { ready(it) }
        val new = file(dir, "germany-7e86264e-tiles.tar")
        val sizeOf: (File) -> Long = { RoutingTileDir.LIMIT_BYTES + if (it == larger) 9 else 1 }
        assertEquals(1, RegionStore.deleteSupersededRouting(dir, new.name, sizeOf))
        assertFalse(old.exists() || RoutingTileDir.dirFor(old).exists() || File(dir, old.name + ".superseded").exists())
        assertTrue(larger.exists() && new.exists())
    }

    @Test
    fun anExtractWhoseReplacementIsGoneCountsAgain() {
        val dir = tmp.newFolder("routing")
        val old = file(dir, "germany-d694e112-tiles.tar")
        val new = file(dir, "germany-7e86264e-tiles.tar")
        assertTrue(RoutingTileDir.markSuperseded(old, new))
        assertEquals(new, RoutingTileDir.supersededBy(old))
        assertTrue(new.delete())
        assertEquals(null, RoutingTileDir.supersededBy(old))
    }
}
