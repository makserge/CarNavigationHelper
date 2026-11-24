package com.smsoft.carnavigationhelper.data.usb

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

// The pack manifest is never trusted: kinds, ids, names, sizes and hashes are checked, one bad entry rejects it all
class UsbManifestTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private val sha = "a".repeat(64)

    private fun item(
        kind: String = "map",
        id: String? = "oberpfalz",
        version: String = "2026-11-19",
        file: String = "oberpfalz.pmtiles",
        bytes: String = "1000",
        hash: String = sha,
    ): String = buildString {
        append("{\"kind\":\"").append(kind).append("\"")
        if (id != null) append(",\"regionId\":\"").append(id).append("\"")
        append(",\"version\":\"").append(version).append("\",\"file\":\"").append(file).append("\"")
        append(",\"bytes\":").append(bytes).append(",\"sha256\":\"").append(hash).append("\"}")
    }

    private fun manifest(vararg items: String, format: String = "1") =
        "{\"formatVersion\":$format,\"created\":\"2026-11-19T10:00:00Z\",\"items\":[${items.joinToString(",")}]}"

    private fun problem(text: String): ManifestProblem? = (UsbManifestParser.parse(text) as? ManifestResult.Bad)?.problem

    @Test
    fun aValidManifestOfAllKindsIsAccepted() {
        val text = manifest(
            item(),
            item("places", "oberpfalz", file = "oberpfalz-places.sqlite"),
            item("routing", "germany", file = "germany-0123456789abcdef-tiles.tar", bytes = "2450000000"),
            item("routing", "oberpfalz", file = "oberpfalz-tiles.tar"),
            "{\"kind\":\"chargers\",\"version\":\"7\",\"file\":\"chargers-de.sqlite\",\"bytes\":5000,\"sha256\":\"$sha\"}",
        )
        val result = UsbManifestParser.parse(text) as ManifestResult.Ok
        assertEquals(5, result.manifest.items.size)
        assertEquals("2026-11-19T10:00:00Z", result.manifest.created)
        val chargers = result.manifest.items.single { it.kind == UsbKind.CHARGERS }
        assertEquals("chargers-de.sqlite", chargers.id)
        assertEquals("chargers:chargers-de.sqlite", chargers.key)
    }

    @Test
    fun anUnknownKindIsRejected() {
        assertEquals(ManifestProblem.BAD_KIND, problem(manifest(item(kind = "apk", file = "x.apk"))))
        assertEquals(ManifestProblem.BAD_KIND, problem(manifest(item(kind = "MAP"))))
        assertEquals(ManifestProblem.BAD_KIND, problem(manifest(item(kind = ""))))
    }

    @Test
    fun pathTraversalAndNonPlainFileNamesAreRejected() {
        val bad = listOf(
            "../oberpfalz.pmtiles", "..\\oberpfalz.pmtiles", "a/oberpfalz.pmtiles", "/oberpfalz.pmtiles", "C:\\oberpfalz.pmtiles",
            "C:oberpfalz.pmtiles", "..", ".", ".hidden.pmtiles", "oberpfalz..pmtiles", "ober pfalz.pmtiles", "", "oberpfalz.pmtiles/",
            "oberpfalz.pmtiles\u0000.png", "%2e%2e%2foberpfalz.pmtiles", "a".repeat(200) + ".pmtiles",
        )
        for (name in bad) {
            assertEquals(name, ManifestProblem.BAD_FILE, problem(manifest(item(file = name.replace("\\", "\\\\").replace("\u0000", "")))))
            assertFalse(name, UsbManifestParser.isPlainFileName(name))
        }
        assertTrue(UsbManifestParser.isPlainFileName("oberpfalz.pmtiles"))
    }

    @Test
    fun theFileNameMustBeTheNameTheCatalogueGivesTheKindAndId() {
        // another region's file, a wrong extension, a map name for a places item
        assertEquals(ManifestProblem.BAD_FILE, problem(manifest(item(id = "oberpfalz", file = "oberbayern.pmtiles"))))
        assertEquals(ManifestProblem.BAD_FILE, problem(manifest(item(file = "oberpfalz.sqlite"))))
        assertEquals(ManifestProblem.BAD_FILE, problem(manifest(item("places", file = "oberpfalz.pmtiles"))))
        assertEquals(ManifestProblem.BAD_FILE, problem(manifest(item("routing", "germany", file = "austria-tiles.tar"))))
        assertEquals(ManifestProblem.BAD_FILE, problem(manifest(item("chargers", null, file = "chargers.pmtiles"))))
    }

    @Test
    fun badRegionIdsAreRejected() {
        for (id in listOf("Oberpfalz", "ober pfalz", "../x", "a", "-x", "x".repeat(60), "")) {
            assertEquals(id, ManifestProblem.BAD_ID, problem(manifest(item(id = id))))
        }
        assertEquals(ManifestProblem.BAD_ID, problem(manifest(item(id = null))))
    }

    @Test
    fun unknownFormatVersionIsRejected() {
        assertEquals(ManifestProblem.FORMAT_VERSION, problem(manifest(item(), format = "3")))
        assertEquals(ManifestProblem.FORMAT_VERSION, problem(manifest(item(), format = "\"2\"")))
        assertEquals(ManifestProblem.FORMAT_VERSION, problem(manifest(item(), format = "0")))
        assertEquals(ManifestProblem.FORMAT_VERSION, problem(manifest(item(), format = "\"1\"")))
        assertEquals(ManifestProblem.FORMAT_VERSION, problem("{\"items\":[${item()}]}"))
    }

    @Test
    fun duplicatesAreRejected() {
        assertEquals(ManifestProblem.DUPLICATE, problem(manifest(item(), item())))
        // the same file under another id is impossible (the name must fit the id), a case-only difference is a duplicate
        assertEquals(ManifestProblem.DUPLICATE, problem(manifest(item("routing", "germany", file = "germany-tiles.tar"), item("routing", "germany", file = "germany-tiles.tar", version = "2"))))
    }

    @Test
    fun sizesAreChecked() {
        assertEquals(ManifestProblem.BAD_SIZE, problem(manifest(item(bytes = "0"))))
        assertEquals(ManifestProblem.BAD_SIZE, problem(manifest(item(bytes = "-5"))))
        assertEquals(ManifestProblem.BAD_SIZE, problem(manifest(item(bytes = "\"1000\""))))
        assertEquals(ManifestProblem.BAD_SIZE, problem(manifest(item(bytes = "1.5"))))
        // FAT32: 4 GiB or more is refused for the region kinds
        assertEquals(ManifestProblem.BAD_SIZE, problem(manifest(item(bytes = (4L * 1024 * 1024 * 1024).toString()))))
        assertNull(problem(manifest(item(bytes = UsbLimits.FAT32_MAX_BYTES.toString()))))
        // chargers have a smaller cap
        val big = "{\"kind\":\"chargers\",\"file\":\"c.sqlite\",\"bytes\":${UsbLimits.maxBytes(UsbKind.CHARGERS) + 1},\"sha256\":\"$sha\"}"
        assertEquals(ManifestProblem.BAD_SIZE, problem(manifest(big)))
    }

    @Test
    fun hashesAreChecked() {
        assertEquals(ManifestProblem.BAD_HASH, problem(manifest(item(hash = "abc"))))
        assertEquals(ManifestProblem.BAD_HASH, problem(manifest(item(hash = "g".repeat(64)))))
        assertEquals(ManifestProblem.BAD_HASH, problem(manifest(item(hash = "a".repeat(65)))))
        val upper = UsbManifestParser.parse(manifest(item(hash = "ABCDEF0123456789".repeat(4)))) as ManifestResult.Ok
        assertEquals("abcdef0123456789".repeat(4), upper.manifest.items.single().sha256)
    }

    @Test
    fun versionsAreChecked() {
        assertEquals(ManifestProblem.BAD_VERSION, problem(manifest(item(version = ""))))
        assertEquals(ManifestProblem.BAD_VERSION, problem(manifest(item(version = "a|b"))))
        assertEquals(ManifestProblem.BAD_VERSION, problem(manifest(item(version = "a;b"))))
        assertEquals(ManifestProblem.BAD_VERSION, problem(manifest(item(version = "v".repeat(100)))))
    }

    @Test
    fun brokenOrEmptyManifestsAreRejected() {
        assertEquals(ManifestProblem.NOT_JSON, problem("not json"))
        assertEquals(ManifestProblem.NOT_JSON, problem("[1,2]"))
        assertEquals(ManifestProblem.NOT_JSON, problem(""))
        assertEquals(ManifestProblem.NO_ITEMS, problem("{\"formatVersion\":1}"))
        assertEquals(ManifestProblem.NO_ITEMS, problem(manifest()))
        assertEquals(ManifestProblem.BAD_ITEM, problem("{\"formatVersion\":1,\"items\":[1]}"))
        val many = (1..UsbLimits.MAX_ITEMS + 1).map { item(id = "reg$it", file = "reg$it.pmtiles") }.toTypedArray()
        assertEquals(ManifestProblem.TOO_MANY_ITEMS, problem(manifest(*many)))
        assertEquals(ManifestProblem.TOO_LARGE, problem(" ".repeat(UsbLimits.MAX_MANIFEST_BYTES + 1)))
    }

    @Test
    fun oneBadItemRejectsTheWholeManifest() {
        assertTrue(UsbManifestParser.parse(manifest(item(), item("places", file = "oberpfalz-places.sqlite", hash = "x"))) is ManifestResult.Bad)
    }

    @Test
    fun packFolderIsReadFromDisk() {
        val dir = tmp.newFolder("carnav-update")
        assertTrue(UsbPackFiles.read(File(dir, "nope")) is UsbPackFiles.ReadResult.NoPack)
        assertTrue(UsbPackFiles.read(dir) is UsbPackFiles.ReadResult.NoPack)
        File(dir, "MANIFEST.json").writeText("\uFEFF" + manifest(item()))
        val found = UsbPackFiles.read(dir) as UsbPackFiles.ReadResult.Found
        assertEquals(1, found.manifest.items.size)
        File(dir, "MANIFEST.json").writeText("{}")
        assertTrue(UsbPackFiles.read(dir) is UsbPackFiles.ReadResult.Bad)
    }

    @Test
    fun sourceFileMustBeDirectlyInsideThePackFolder() {
        val dir = tmp.newFolder("pack")
        val ok = UsbItem(UsbKind.MAP, "oberpfalz", "1", "oberpfalz.pmtiles", 1, sha)
        assertEquals(File(dir, "oberpfalz.pmtiles"), UsbPackFiles.sourceFile(dir, ok))
        assertNull(UsbPackFiles.sourceFile(dir, ok.copy(file = "../oberpfalz.pmtiles")))
        assertNull(UsbPackFiles.sourceFile(dir, ok.copy(file = "sub/oberpfalz.pmtiles")))
        assertNull(UsbPackFiles.sourceFile(dir, ok.copy(file = "/etc/passwd")))
    }

    // A compressed item of format 2: "<file>.gz.001".. parts with their sizes and hashes, bytes = the sum
    private fun compressed(
        file: String = "germany-0123456789abcdef-tiles.tar",
        bytes: String = "5000",
        parts: List<String> = listOf(part(file, 1, 2000), part(file, 2, 1000)),
        total: String = "3000",
        encoding: String = "\"gzip\"",
        kind: String = "routing",
        id: String? = "germany",
    ): String = item(kind, id, file = file, bytes = bytes).removeSuffix("}") +
        ",\"transfer\":{\"encoding\":$encoding,\"bytes\":$total,\"parts\":[${parts.joinToString(",")}]}}"

    private fun part(file: String, n: Int, bytes: Long, name: String = file + ".gz." + "%03d".format(n), hash: String = sha) =
        "{\"file\":\"$name\",\"bytes\":$bytes,\"sha256\":\"$hash\"}"

    @Test
    fun formatTwoWithACompressedItemIsAccepted() {
        val result = UsbManifestParser.parse(manifest(compressed(), item(), format = "2")) as ManifestResult.Ok
        assertEquals(2, result.manifest.formatVersion)
        val routing = result.manifest.items.single { it.kind == UsbKind.ROUTING }
        val transfer = routing.transfer!!
        assertEquals(UsbLimits.GZIP, transfer.encoding)
        assertEquals(3000L, transfer.bytes)
        assertEquals(3000L, routing.sourceBytes)
        assertEquals(5000L, routing.bytes)
        assertEquals(
            listOf("germany-0123456789abcdef-tiles.tar.gz.001", "germany-0123456789abcdef-tiles.tar.gz.002"),
            transfer.parts.map { it.file },
        )
        // a plain item of a format 2 pack
        val map = result.manifest.items.single { it.kind == UsbKind.MAP }
        assertNull(map.transfer)
        assertEquals(1000L, map.sourceBytes)
        // format 1 still reads
        assertEquals(1, (UsbManifestParser.parse(manifest(item())) as ManifestResult.Ok).manifest.formatVersion)
    }

    @Test
    fun aTransferKeyInFormatOneIsIgnored() {
        val result = UsbManifestParser.parse(manifest(compressed(bytes = "1000"), format = "1")) as ManifestResult.Ok
        assertNull(result.manifest.items.single().transfer)
        // as a plain item the FAT32 cap applies
        assertEquals(ManifestProblem.BAD_SIZE, problem(manifest(compressed(bytes = (5L shl 30).toString()), format = "1")))
    }

    @Test
    fun compressedItemsMayBeLargerThanFat32() {
        val gib = 1L shl 30
        val file = "germany-0123456789abcdef-tiles.tar"
        // a plain item of 5 GiB can not be on FAT32
        assertEquals(
            ManifestProblem.BAD_SIZE,
            problem(manifest(item("routing", "germany", file = file, bytes = (5 * gib).toString()), format = "2")),
        )
        // compressed: 5 GiB installed, parts 2 + 2 + 1 GiB (sums as Long)
        val parts = listOf(part(file, 1, 2 * gib), part(file, 2, 2 * gib), part(file, 3, gib))
        val ok = UsbManifestParser.parse(
            manifest(compressed(bytes = (5 * gib).toString(), parts = parts, total = (5 * gib).toString()), format = "2"),
        )
        val item = (ok as ManifestResult.Ok).manifest.items.single()
        assertEquals(5 * gib, item.bytes)
        assertEquals(5 * gib, item.transfer!!.bytes)
        // a part of 4 GiB is too big for FAT32
        val big = listOf(part(file, 1, 4 * gib), part(file, 2, gib))
        assertEquals(
            ManifestProblem.BAD_SIZE,
            problem(manifest(compressed(bytes = (5 * gib).toString(), parts = big, total = (5 * gib).toString()), format = "2")),
        )
        // installed size above the cap
        assertEquals(
            ManifestProblem.BAD_SIZE,
            problem(manifest(compressed(bytes = (UsbLimits.MAX_UNPACKED_BYTES + 1).toString()), format = "2")),
        )
        // chargers keep their small cap even compressed
        val chargers = compressed(
            file = "chargers-de.sqlite", kind = "chargers", id = null,
            bytes = (UsbLimits.maxBytes(UsbKind.CHARGERS) + 1).toString(),
        )
        assertEquals(ManifestProblem.BAD_SIZE, problem(manifest(chargers, format = "2")))
    }

    @Test
    fun partNamesMustBeNumberedInOrderWithoutGaps() {
        val file = "germany-0123456789abcdef-tiles.tar"
        fun check(vararg parts: String) = problem(manifest(compressed(parts = parts.toList()), format = "2"))
        assertEquals(ManifestProblem.BAD_FILE, check(part(file, 2, 2000), part(file, 1, 1000)))
        assertEquals(ManifestProblem.BAD_FILE, check(part(file, 1, 2000), part(file, 3, 1000)))
        assertEquals(ManifestProblem.BAD_FILE, check(part(file, 1, 2000, name = "other.tar.gz.001"), part(file, 2, 1000)))
        assertEquals(ManifestProblem.BAD_FILE, check(part(file, 1, 2000, name = "../$file.gz.001"), part(file, 2, 1000)))
        assertEquals(ManifestProblem.BAD_FILE, check(part(file, 1, 2000, name = "$file.gz.1"), part(file, 2, 1000)))
        assertEquals(ManifestProblem.BAD_FILE, problem(manifest(compressed(parts = emptyList(), total = "0"), format = "2")))
        assertEquals(ManifestProblem.BAD_FILE, check("1", part(file, 2, 1000)))
        // a single part is numbered too
        assertNull(problem(manifest(compressed(parts = listOf(part(file, 1, 3000))), format = "2")))
    }

    @Test
    fun transferSizesAndHashesAreChecked() {
        val file = "germany-0123456789abcdef-tiles.tar"
        // the sum of the parts is not transfer.bytes
        assertEquals(ManifestProblem.BAD_SIZE, problem(manifest(compressed(total = "2999"), format = "2")))
        assertEquals(ManifestProblem.BAD_SIZE, problem(manifest(compressed(total = "\"3000\""), format = "2")))
        assertEquals(
            ManifestProblem.BAD_SIZE,
            problem(manifest(compressed(parts = listOf(part(file, 1, 0), part(file, 2, 3000))), format = "2")),
        )
        assertEquals(
            ManifestProblem.BAD_HASH,
            problem(manifest(compressed(parts = listOf(part(file, 1, 2000, hash = "x"), part(file, 2, 1000))), format = "2")),
        )
        val notAnObject = item("routing", "germany", file = file).removeSuffix("}") + ",\"transfer\":\"gzip\"}"
        assertEquals(ManifestProblem.BAD_ITEM, problem(manifest(notAnObject, format = "2")))
    }

    @Test
    fun anUnknownEncodingAsksForANewerApp() {
        assertEquals(ManifestProblem.FORMAT_VERSION, problem(manifest(compressed(encoding = "\"zstd\""), format = "2")))
        assertEquals(ManifestProblem.FORMAT_VERSION, problem(manifest(compressed(encoding = "1"), format = "2")))
    }

    @Test
    fun aCompressedItemTwiceIsADuplicate() {
        val file = "germany-0123456789abcdef-tiles.tar"
        // the same item twice (same key, same file, same part names): never both
        val first = compressed(id = "germany", file = file)
        val second = compressed(kind = "routing", id = "germany", file = file).replace("\"version\":\"2026-11-19\"", "\"version\":\"2\"")
        assertEquals(ManifestProblem.DUPLICATE, problem(manifest(first, second, format = "2")))
    }

    @Test
    fun sourcePartsAndSizeComeFromThePackFolder() {
        val dir = tmp.newFolder("parts")
        val file = "germany-0123456789abcdef-tiles.tar"
        val item = (UsbManifestParser.parse(manifest(compressed(), format = "2")) as ManifestResult.Ok).manifest.items.single()
        assertNull(UsbPackFiles.sourceSize(dir, item))
        File(dir, "$file.gz.001").writeBytes(ByteArray(2000))
        assertNull(UsbPackFiles.sourceSize(dir, item))
        File(dir, "$file.gz.002").writeBytes(ByteArray(999))
        assertEquals(-1L, UsbPackFiles.sourceSize(dir, item))
        File(dir, "$file.gz.002").writeBytes(ByteArray(1000))
        assertEquals(3000L, UsbPackFiles.sourceSize(dir, item))
        assertEquals(listOf(File(dir, "$file.gz.001"), File(dir, "$file.gz.002")), UsbPackFiles.sourceParts(dir, item))
        val evil = item.copy(transfer = item.transfer!!.copy(parts = listOf(UsbPart("../x.gz.001", 3000, sha))))
        assertNull(UsbPackFiles.sourceParts(dir, evil))
    }

    @Test
    fun versionsCompareByNumberAndText() {
        assertTrue(VersionOrder.compare("2026-11-19", "2026-11-02") > 0)
        assertTrue(VersionOrder.compare("2026-9-1", "2026-10-1") < 0)
        assertTrue(VersionOrder.compare("v10", "v9") > 0)
        assertEquals(0, VersionOrder.compare("v010", "v10"))
        assertEquals(0, VersionOrder.compare("a", "a"))
        assertTrue(VersionOrder.compare("1.2", "1.2.1") < 0)
    }
}
