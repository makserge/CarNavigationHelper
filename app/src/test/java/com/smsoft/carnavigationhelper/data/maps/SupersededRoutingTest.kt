package com.smsoft.carnavigationhelper.data.maps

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
}
