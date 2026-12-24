package com.smsoft.carnavigationhelper.nav

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException

class RoutingTileDirTest {
    @get:Rule
    val tmp = TemporaryFolder()

    // ---- a tiny tar writer (ustar headers, optional pax 'x' and GNU 'L' records) ----

    private class Tar {
        val out = ByteArrayOutputStream()

        fun header(name: String, size: Long, type: Char, prefix: String = "") {
            val h = ByteArray(512)
            name.toByteArray().copyInto(h, 0, 0, minOf(100, name.length))
            "0000644".toByteArray().copyInto(h, 100)
            String.format("%011o", size).toByteArray().copyInto(h, 124)
            h[156] = type.code.toByte()
            "ustar".toByteArray().copyInto(h, 257)
            "00".toByteArray().copyInto(h, 263)
            prefix.toByteArray().copyInto(h, 345)
            for (i in 148 until 156) h[i] = ' '.code.toByte()
            val sum = h.sumOf { it.toInt() and 0xff }
            String.format("%06o\u0000 ", sum).toByteArray().copyInto(h, 148)
            out.write(h)
        }

        fun data(bytes: ByteArray) {
            out.write(bytes)
            val pad = (512 - bytes.size % 512) % 512
            out.write(ByteArray(pad))
        }

        fun file(name: String, bytes: ByteArray, prefix: String = "") {
            header(name, bytes.size.toLong(), '0', prefix)
            data(bytes)
        }

        fun pax(vararg records: Pair<String, String>) {
            val body = ByteArrayOutputStream()
            for ((k, v) in records) {
                val rest = " $k=$v\n"
                var len = rest.toByteArray().size + 1
                while ((len.toString() + rest).toByteArray().size != len) len++
                body.write((len.toString() + rest).toByteArray())
            }
            header("././@PaxHeader", body.size().toLong(), 'x')
            data(body.toByteArray())
        }

        fun longName(name: String) {
            val bytes = (name + "\u0000").toByteArray()
            header("././@LongLink", bytes.size.toLong(), 'L')
            data(bytes)
        }

        fun dir(name: String) = header(name, 0, '5')

        fun end(): ByteArray {
            out.write(ByteArray(1024))
            return out.toByteArray()
        }
    }

    private fun bytes(n: Int, seed: Int) = ByteArray(n) { ((it * 31 + seed) and 0xff).toByte() }

    @Test
    fun valhallaStyleTarIsUnpackedWithItsLayout() {
        val index = bytes(48, 1)
        val tile1 = bytes(1300, 2)
        val tile2 = bytes(512, 3)
        val tile3 = bytes(70_000, 4)
        val tar = Tar().apply {
            file("index.bin", index)
            pax("path" to "2/000/789/881.gph")
            file("ignored-short-name", tile1)
            dir("0/")
            file("003/106.gph", tile2, prefix = "0")
            longName("1/047/701.gph")
            file("trimmed", tile3)
        }.end()
        val target = tmp.newFolder("out")
        val count = TarReader.extract(ByteArrayInputStream(tar), target)
        assertEquals(4, count)
        assertTrue(File(target, "index.bin").readBytes().contentEquals(index))
        assertTrue(File(target, "2/000/789/881.gph").readBytes().contentEquals(tile1))
        assertTrue(File(target, "0/003/106.gph").readBytes().contentEquals(tile2))
        assertTrue(File(target, "1/047/701.gph").readBytes().contentEquals(tile3))
        assertFalse(File(target, "ignored-short-name").exists())
    }

    @Test
    fun paxSizeOverridesTheHeaderSize() {
        val tile = bytes(2000, 5)
        val out = Tar()
        out.pax("size" to "2000", "path" to "a/b.gph")
        out.header("x", 0, '0') // header says 0, pax says 2000
        out.data(tile)
        val target = tmp.newFolder("pax")
        TarReader.extract(ByteArrayInputStream(out.end()), target)
        assertTrue(File(target, "a/b.gph").readBytes().contentEquals(tile))
    }

    @Test
    fun base256SizeIsRead() {
        val h = ByteArray(512)
        h[124] = 0x80.toByte()
        // 5 GiB = 0x1_4000_0000
        h[131] = 0x01; h[132] = 0x40
        assertEquals(5L * 1024 * 1024 * 1024, TarReader.parseSize(h))
    }

    @Test
    fun unsafePathsAreRefused() {
        val root = tmp.newFolder("safe").canonicalFile
        for (bad in listOf("../x.gph", "a/../../x.gph", "/etc/x", "a\\..\\x")) {
            try {
                TarReader.safeFile(root, bad)
                fail("accepted $bad")
            } catch (_: IOException) {
            }
        }
        assertEquals(File(root, "2/000/1.gph").canonicalFile, TarReader.safeFile(root, "./2/000/1.gph"))
    }

    @Test
    fun aCutTarFailsAndLeavesNoFolder() {
        val routing = tmp.newFolder("routing")
        val full = Tar().apply { file("2/000/1.gph", bytes(5000, 6)) }.end()
        val tar = File(routing, "germany-1-tiles.tar").apply { writeBytes(full.copyOf(1500)) }
        try {
            RoutingTileDir.unpack(tar, freeBytes = { Long.MAX_VALUE })
            fail("a cut tar was unpacked")
        } catch (_: IOException) {
        }
        assertNull(RoutingTileDir.readyDir(tar))
        assertEquals(listOf("germany-1-tiles.tar"), routing.list()!!.toList())
    }

    @Test
    fun unpackWritesTheMarkerAndAChangedTarMakesItStale() {
        val routing = tmp.newFolder("routing")
        val tar = File(routing, "germany-1-tiles.tar").apply {
            writeBytes(Tar().apply { file("2/000/1.gph", bytes(5000, 7)) }.end())
        }
        val dir = RoutingTileDir.unpack(tar, freeBytes = { Long.MAX_VALUE })
        assertEquals(dir, RoutingTileDir.readyDir(tar))
        assertTrue(File(dir, "2/000/1.gph").isFile)
        assertFalse(File(routing, "germany-1-tiles.tar.d.tmp").exists())
        // replaced under the same name: the folder no longer counts and cleanup removes it
        tar.appendBytes(ByteArray(512))
        assertNull(RoutingTileDir.readyDir(tar))
        RoutingTileDir.cleanup(routing)
        assertFalse(dir.exists())
    }

    @Test
    fun notEnoughSpaceIsRefusedBeforeWriting() {
        val routing = tmp.newFolder("routing")
        val tar = File(routing, "g-1-tiles.tar").apply { writeBytes(Tar().apply { file("a.gph", bytes(10, 1)) }.end()) }
        try {
            RoutingTileDir.unpack(tar, freeBytes = { 1000L })
            fail("unpacked without space")
        } catch (_: IOException) {
        }
        assertEquals(listOf("g-1-tiles.tar"), routing.list()!!.toList())
    }

    @Test
    fun cleanupRemovesFoldersOfDeletedTarsAndLeftovers() {
        val routing = tmp.newFolder("routing")
        File(routing, "gone-tiles.tar.d/2").mkdirs()
        File(routing, "x-tiles.tar.d.tmp/2").mkdirs()
        File(routing, "other-dir").mkdirs()
        RoutingTileDir.cleanup(routing)
        assertEquals(listOf("other-dir"), routing.list()!!.toList())
    }

    @Test
    fun choiceUsesTheFolderOfALargeExtractOrTheLargestSmallOneMeanwhile() {
        val routing = tmp.newFolder("routing")
        val big = File(routing, "germany-1a3591bf-tiles.tar").apply { writeBytes(ByteArray(10)) }
        val old = File(routing, "germany-d694e112-tiles.tar").apply { writeBytes(ByteArray(8)) }
        val small = File(routing, "oberpfalz-tiles.tar").apply { writeBytes(ByteArray(4)) }
        File(routing, "germany-1a3591bf-tiles.tar.off").writeBytes(ByteArray(1))
        val gib = 1024L * 1024 * 1024
        val sizes = mapOf(big to 4 * gib + 1, old to 2 * gib, small to 100L)
        val sizeOf: (File) -> Long = { sizes[it] ?: it.length() }
        val files = routing.listFiles()!!.toList()

        // folder not made yet: route with the largest extract below 4 GiB, unpack the big one
        val waiting = RoutingTileDir.choose(files, sizeOf)
        assertEquals(old, waiting.tar)
        assertNull(waiting.dir)
        assertEquals(big, waiting.pending)

        // folder ready (marker matches the real file): route from the folder
        val dir = RoutingTileDir.dirFor(big).apply { mkdirs() }
        File(dir, RoutingTileDir.MARKER).writeText(RoutingTileDir.stamp(big))
        val ready = RoutingTileDir.choose(routing.listFiles()!!.toList(), sizeOf)
        assertEquals(big, ready.tar)
        assertEquals(dir, ready.dir)
        assertNull(ready.pending)

        // below 4 GiB nothing changes: the .tar itself
        val plain = RoutingTileDir.choose(listOf(old, small), sizeOf)
        assertEquals(old, plain.tar)
        assertNull(plain.dir)
        assertNull(plain.pending)
        assertEquals(RoutingTileDir.Choice(null, null, null), RoutingTileDir.choose(emptyList()))
    }

    @Test
    fun aLargeExtractNeedsItsSizeAgainToBeUnpacked() {
        val limit = RoutingTileDir.LIMIT_BYTES
        assertEquals(0L, RoutingTileDir.unpackSpace(limit - 1))
        assertEquals(limit + 200L * 1024 * 1024, RoutingTileDir.unpackSpace(limit))
    }
}
