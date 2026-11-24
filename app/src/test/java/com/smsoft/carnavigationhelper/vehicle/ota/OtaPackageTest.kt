package com.smsoft.carnavigationhelper.vehicle.ota

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class OtaPackageTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private fun problemOf(bytes: ByteArray): OtaPackageProblem? = (OtaPackageParser.parse(bytes) as? OtaParse.Bad)?.problem

    private fun build(
        len: Int = 300, board: Long = 1, version: Long = 2, flags: Long = 0, key: Int = 0xF1, str: String = "1.0.0",
        mutate: (ByteArray) -> Unit = {},
    ): ByteArray {
        val img = PackageBuilder.image(len)
        val h = PackageBuilder.header(img, board = board, version = version, flags = flags, keyId = key, versionStr = str)
        mutate(h)
        return PackageBuilder.file(img, h)
    }

    @Test
    fun contractTestVectorParses() {
        val ok = OtaPackageParser.parse(PackageBuilder.CONTRACT_VECTOR) as OtaParse.Ok
        val h = ok.pkg.header
        assertEquals(1, h.formatVersion)
        assertEquals(128, h.headerLen)
        assertEquals(1L, h.boardId)
        assertEquals(2L, h.fwVersion)
        assertEquals(64L, h.imageLen)
        assertEquals(0L, h.flags)
        assertEquals(0xF1, h.keyId)
        assertEquals("0.2.0-test", h.versionStr)
        assertTrue(h.testKey)
        assertFalse(h.txEnabled)
        assertEquals(64, ok.pkg.image.size)
        assertEquals(64, ok.pkg.signature.size)
        assertEquals(256, ok.pkg.totalSize)
        // BEGIN = 01 + header + signature, 193 bytes
        val begin = ok.pkg.beginCommand()
        assertEquals(193, begin.size)
        assertEquals(1, begin[0].toInt())
        assertArrayEquals(PackageBuilder.CONTRACT_VECTOR.copyOfRange(0, 128), begin.copyOfRange(1, 129))
        assertArrayEquals(PackageBuilder.CONTRACT_VECTOR.copyOfRange(192, 256), begin.copyOfRange(129, 193))
    }

    @Test
    fun goodPackageAndPeek() {
        val bytes = build()
        assertNotNull((OtaPackageParser.parse(bytes) as OtaParse.Ok).pkg)
        val peek = OtaPackageParser.peek(bytes.copyOf(128), bytes.size.toLong())
        assertNull(peek.problem)
        assertEquals("1.0.0", peek.header?.versionStr)
    }

    @Test
    fun mockFlagIsAllowed() {
        val ok = OtaPackageParser.parse(build(flags = 2)) as OtaParse.Ok
        assertTrue(ok.pkg.header.mockBuild)
    }

    @Test
    fun tooShortAndBadMagic() {
        assertEquals(OtaPackageProblem.TOO_SHORT, problemOf(ByteArray(0)))
        assertEquals(OtaPackageProblem.TOO_SHORT, problemOf(ByteArray(127)))
        assertEquals(OtaPackageProblem.BAD_MAGIC, problemOf(build { it[0] = 'X'.code.toByte() }))
        assertEquals(OtaPackageProblem.BAD_MAGIC, problemOf(ByteArray(300)))
    }

    @Test
    fun formatRules() {
        assertEquals(OtaPackageProblem.BAD_FORMAT, problemOf(build { it[8] = 2 }))
        assertEquals(OtaPackageProblem.BAD_FORMAT, problemOf(build { it[10] = 120.toByte() }))
        assertEquals(OtaPackageProblem.BAD_FORMAT, problemOf(build { it[29] = 2 }))
    }

    @Test
    fun boardRules() {
        assertEquals(OtaPackageProblem.UNKNOWN_BOARD, problemOf(build(board = 3)))
        assertEquals(OtaPackageProblem.UNKNOWN_BOARD, problemOf(build(board = 0)))
        assertEquals(OtaPackageProblem.UNKNOWN_BOARD, problemOf(build(board = 99)))
        val h = (OtaPackageParser.parse(build(board = 2)) as OtaParse.Ok).pkg.header
        assertEquals(OtaPackageProblem.BOARD_MISMATCH, OtaPackageParser.boardProblem(h, 1))
        assertNull(OtaPackageParser.boardProblem(h, 2))
        assertNull(OtaPackageParser.boardProblem(h, null))
    }

    @Test
    fun txEnabledIsAlwaysRefused() {
        assertEquals(OtaPackageProblem.TX_ENABLED, problemOf(build(flags = 1)))
        assertEquals(OtaPackageProblem.TX_ENABLED, problemOf(build(flags = 3)))
        assertEquals(OtaPackageProblem.BAD_FLAGS, problemOf(build(flags = 4)))
        assertEquals(OtaPackageProblem.BAD_FLAGS, problemOf(build(flags = 0x80000000L)))
    }

    @Test
    fun reservedFieldsAndVersionString() {
        assertEquals(OtaPackageProblem.BAD_FIELDS, problemOf(build(key = 0)))
        assertEquals(OtaPackageProblem.BAD_FIELDS, problemOf(build { it[30] = 1 }))
        assertEquals(OtaPackageProblem.BAD_FIELDS, problemOf(build { it[100] = 1 }))
        assertEquals(OtaPackageProblem.BAD_FIELDS, problemOf(build { it[64] = 0 })) // empty version string
        assertEquals(OtaPackageProblem.BAD_FIELDS, problemOf(build { it[64] = 0x07 })) // not printable
        assertEquals(OtaPackageProblem.BAD_FIELDS, problemOf(build { it[90] = 'x'.code.toByte() })) // junk after the NUL
        assertEquals(OtaPackageProblem.BAD_FIELDS, problemOf(build(str = "x".repeat(32)))) // no terminating NUL
        assertNull(problemOf(build(str = "x".repeat(31))))
    }

    @Test
    fun imageSizeLimits() {
        assertEquals(OtaPackageProblem.BAD_IMAGE_SIZE, problemOf(build { putLen(it, 63) }))
        assertEquals(OtaPackageProblem.BAD_IMAGE_SIZE, problemOf(build { putLen(it, 1_048_577) }))
        assertEquals(OtaPackageProblem.BAD_IMAGE_SIZE, problemOf(build { putLen(it, 0xFFFFFFFFL) }))
        assertNull(problemOf(build(len = 64)))
    }

    private fun putLen(h: ByteArray, v: Long) {
        for (i in 0 until 4) h[20 + i] = ((v shr (8 * i)) and 0xFF).toByte()
    }

    @Test
    fun truncatedAndOversizedFiles() {
        val good = build(len = 400)
        assertEquals(OtaPackageProblem.TRUNCATED, problemOf(good.copyOf(good.size - 1)))
        assertEquals(OtaPackageProblem.TRUNCATED, problemOf(good.copyOf(200)))
        assertEquals(OtaPackageProblem.SIZE_MISMATCH, problemOf(good + byteArrayOf(0)))
        assertEquals(OtaPackageProblem.TRUNCATED, OtaPackageParser.peek(good.copyOf(128), good.size - 5L).problem)
        assertEquals(OtaPackageProblem.SIZE_MISMATCH, OtaPackageParser.peek(good.copyOf(128), good.size + 5L).problem)
    }

    @Test
    fun hashMismatch() {
        val img = PackageBuilder.image(300)
        val h = PackageBuilder.header(img, sha = ByteArray(32) { 9 })
        assertEquals(OtaPackageProblem.HASH_MISMATCH, problemOf(PackageBuilder.file(img, h)))
        // one changed image byte
        val good = build(len = 300)
        good[128 + 10] = (good[128 + 10].toInt() xor 1).toByte()
        assertEquals(OtaPackageProblem.HASH_MISMATCH, problemOf(good))
    }

    @Test
    fun signatureIsNotCheckedByTheApp() {
        val img = PackageBuilder.image(300)
        val bytes = PackageBuilder.file(img, PackageBuilder.header(img), ByteArray(64))
        assertTrue(OtaPackageParser.parse(bytes) is OtaParse.Ok)
    }

    @Test
    fun scannerListsFoldersWithStatus() {
        val dir = tmp.newFolder("fw")
        val a = java.io.File(dir, "a.cnota").apply { writeBytes(build(version = 5, str = "0.5.0")) }
        java.io.File(dir, "b.CNOTA").apply { writeBytes(build(version = 9, str = "0.9.0")) }
        java.io.File(dir, "cut.cnota").apply { writeBytes(build().copyOf(150)) }
        java.io.File(dir, "junk.cnota").apply { writeBytes(ByteArray(300)) }
        java.io.File(dir, "empty.cnota").apply { writeBytes(ByteArray(0)) }
        java.io.File(dir, "readme.txt").apply { writeText("x") }
        val second = tmp.newFolder("stick")
        java.io.File(second, "c.cnota").apply { writeBytes(build(version = 7, str = "0.7.0")) }
        val list = OtaPackageScanner.scan(listOf(OtaFolder(dir, OtaSource.INTERNAL), OtaFolder(second, OtaSource.STICK), OtaFolder(java.io.File(dir, "none"), OtaSource.APP_FILES)))
        assertEquals(listOf("b.CNOTA", "c.cnota", "a.cnota"), list.filter { it.usable }.map { it.name })
        assertEquals(OtaSource.STICK, list.first { it.name == "c.cnota" }.source)
        assertEquals(OtaPackageProblem.TRUNCATED, list.first { it.name == "cut.cnota" }.problem)
        assertEquals(OtaPackageProblem.BAD_MAGIC, list.first { it.name == "junk.cnota" }.problem)
        assertEquals(OtaPackageProblem.TOO_SHORT, list.first { it.name == "empty.cnota" }.problem)
        assertEquals(6, list.size)
        // usable ones come first, newest first
        assertTrue(list.take(3).all { it.usable })
        // the load reads the whole file and checks the hash
        assertTrue(OtaPackageScanner.load(a) is OtaParse.Ok)
        val info = OtaInfo(1, 0, 1, 0, 0, 1, 6, 1, 0, 0, 0)
        assertFalse(list.first { it.name == "a.cnota" }.isNewerThan(info))
        assertTrue(list.first { it.name == "c.cnota" }.isNewerThan(info))
    }

    @Test
    fun headerIsReadInPiecesWithoutApi33() {
        // a stream that hands out one byte per read (USB sticks and FUSE can return short reads)
        val data = ByteArray(300) { it.toByte() }
        val trickle = object : java.io.InputStream() {
            var pos = 0
            override fun read(): Int = if (pos < data.size) data[pos++].toInt() and 0xFF else -1
            override fun read(b: ByteArray, off: Int, len: Int): Int {
                if (pos >= data.size) return -1
                if (len == 0) return 0
                b[off] = data[pos++]
                return 1
            }
        }
        assertArrayEquals(data.copyOf(128), OtaPackageScanner.readUpTo(trickle, 128))
        // shorter than asked: what is there
        assertArrayEquals(data.copyOf(10), OtaPackageScanner.readUpTo(java.io.ByteArrayInputStream(data.copyOf(10)), 128))
        assertEquals(0, OtaPackageScanner.readUpTo(java.io.ByteArrayInputStream(ByteArray(0)), 128).size)
    }

    @Test
    fun loadReportsHashAndUnreadable() {
        val img = PackageBuilder.image(100)
        val bad = java.io.File(tmp.root, "bad.cnota").apply { writeBytes(PackageBuilder.file(img, PackageBuilder.header(img, sha = ByteArray(32)))) }
        assertEquals(OtaPackageProblem.HASH_MISMATCH, (OtaPackageScanner.load(bad) as OtaParse.Bad).problem)
        assertEquals(OtaPackageProblem.UNREADABLE, (OtaPackageScanner.load(java.io.File(tmp.root, "missing.cnota")) as OtaParse.Bad).problem)
    }
}
