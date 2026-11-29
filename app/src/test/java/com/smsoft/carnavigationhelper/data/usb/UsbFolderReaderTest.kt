package com.smsoft.carnavigationhelper.data.usb

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

// The pack folder is the HA regions folder layout (files.json layout 1). It is never trusted: kinds, names, sizes and
// hashes are checked, one bad file or folder is skipped, a pack of the old MANIFEST.json kind is "a format not known"
class UsbFolderReaderTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private val sha = "a".repeat(64)
    private val shaB = "b".repeat(64)

    private fun part(file: String, bytes: Long, hash: String = sha) = "{\"file\":\"$file\",\"bytes\":$bytes,\"sha256\":\"$hash\"}"

    // One descriptor entry; parts = (name, bytes) pairs; storedBytes = their sum unless given
    private fun entry(
        kind: String,
        bytes: Long,
        encoding: String,
        parts: List<Pair<String, Long>>,
        storedBytes: Long? = null,
        storedSha: String = if (encoding == "identity") sha else shaB,
    ): String {
        val sum = storedBytes ?: parts.sumOf { it.second }
        val list = parts.joinToString(",") { part(it.first, it.second) }
        return "{\"kind\":\"$kind\",\"bytes\":$bytes,\"sha256\":\"$sha\"," +
            "\"storage\":{\"encoding\":\"$encoding\",\"bytes\":$sum,\"sha256\":\"$storedSha\",\"parts\":[$list]}}"
    }

    private fun map(bytes: Long = 1000) = "\"map.pmtiles\":" + entry("map", bytes, "identity", listOf("map.pmtiles" to bytes))
    private fun places() = "\"places.sqlite\":" + entry("places", 5000, "gzip", listOf("places.sqlite.gz" to 2000L))
    private fun routing(parts: List<Pair<String, Long>> = listOf("routing.tar.gz.001" to 2000L, "routing.tar.gz.002" to 1000L)) =
        "\"routing.tar\":" + entry("routing", 9000, "gzip", parts)

    private fun descriptor(vararg files: String, layout: String = "1", created: String = "2026-11-25T10:00:00Z") =
        "{\"layout\":$layout,\"created\":\"$created\",\"writer\":\"test\",\"files\":{${files.joinToString(",")}}}"

    private fun region(id: String, descriptor: String?, manifest: String? = null, packDir: File = pack): File {
        val dir = File(packDir, id).also { it.mkdirs() }
        descriptor?.let { File(dir, "files.json").writeText(it) }
        manifest?.let { File(dir, "manifest.json").writeText(it) }
        return dir
    }

    private val pack: File get() = File(tmp.root, "carnav-update").also { it.mkdirs() }

    private fun manifest(version: String = "2026-11-24", group: String? = null) =
        "{\"id\":\"x\",\"version\":\"$version\"" + (group?.let { ",\"routingGroup\":\"$it\"" } ?: "") + "}"

    private fun read() = UsbPackFiles.read(pack)

    private fun found() = (read() as UsbPackFiles.ReadResult.Found).manifest

    private fun parse(text: String, chargers: Boolean = false) = UsbFolderReader.parseDescriptor(text, chargers)

    @Test
    fun aRegionFolderGivesItsItemsWithTheInstalledNamesAndTheStoredParts() {
        region("oberpfalz", descriptor(map(), places(), routing()), manifest("2026-11-24"))
        val m = found()
        assertEquals("2026-11-25T10:00:00Z", m.created)
        val byKind = m.items.associateBy { it.kind }
        assertEquals("oberpfalz.pmtiles", byKind.getValue(UsbKind.MAP).file)
        assertEquals("oberpfalz-places.sqlite", byKind.getValue(UsbKind.PLACES).file)
        assertEquals("oberpfalz-tiles.tar", byKind.getValue(UsbKind.ROUTING).file)
        assertEquals("2026-11-24", byKind.getValue(UsbKind.MAP).version)
        val routing = byKind.getValue(UsbKind.ROUTING)
        assertEquals(3000L, routing.sourceBytes)
        assertEquals(9000L, routing.bytes)
        assertEquals(listOf("routing.tar.gz.001", "routing.tar.gz.002"), routing.storage.parts.map { it.file })
        assertTrue(routing.storage.gzip)
        assertEquals("oberpfalz", routing.folder)
        assertEquals(3, m.items.size)
    }

    @Test
    fun theVersionFallsBackToTheDescriptorDate() {
        region("oberpfalz", descriptor(map(), created = "2026-11-20T08:00:00Z"), manifest = null)
        assertEquals("2026-11-20", found().items.single().version)
    }

    @Test
    fun aGroupRoutingFileIsOneItemOfTheProviderRegion() {
        region("bayern", descriptor(map(), routing()), manifest(group = "germany"))
        region("hessen", descriptor(map()), manifest(group = "germany"))
        // a second folder of the group with a routing entry is ignored
        region("zzz-other", descriptor(routing()), manifest(group = "germany"))
        val m = found()
        val routing = m.items.single { it.kind == UsbKind.ROUTING }
        assertEquals("germany", routing.id)
        assertEquals("germany-" + sha.take(8) + "-tiles.tar", routing.file)
        assertEquals("bayern", routing.folder)
        assertTrue(m.skipped.any { it.startsWith("zzz-other/routing.tar") })
        assertEquals(setOf("bayern", "hessen"), m.items.filter { it.kind == UsbKind.MAP }.map { it.id }.toSet())
    }

    @Test
    fun theChargersFolderIsReadAndItsFilesAreItems() {
        val dir = File(File(pack, ".resources"), "chargers").also { it.mkdirs() }
        File(dir, "files.json").writeText(
            descriptor("\"chargers-de.sqlite\":" + entry("chargers", 5000, "identity", listOf("chargers-de.sqlite" to 5000L))),
        )
        val item = found().items.single()
        assertEquals(UsbKind.CHARGERS, item.kind)
        assertEquals("chargers-de.sqlite", item.id)
        assertEquals(".resources/chargers", item.folder)
        assertEquals("", item.version)
    }

    @Test
    fun haOnlyFilesAndFoldersAreIgnored() {
        region("oberpfalz", descriptor(map()))
        File(pack, "want.json").writeText("{}")
        File(pack, ".devices").mkdirs()
        File(File(pack, ".devices"), "files.json").writeText("not json")
        region("Bad Name", descriptor(map()))
        File(pack, "x.part").writeText("temp")
        File(File(pack, "oberpfalz"), ".store-cache.json").writeText("{}")
        assertEquals(listOf("oberpfalz"), found().items.map { it.id })
        assertTrue(found().skipped.isEmpty())
    }

    @Test
    fun anOldManifestOnlyPackIsAFormatThisAppDoesNotKnow() {
        File(pack, "MANIFEST.json").writeText("{\"formatVersion\":2,\"items\":[]}")
        File(pack, "oberpfalz.pmtiles").writeBytes(ByteArray(10))
        val result = read() as UsbPackFiles.ReadResult.Bad
        assertEquals(ManifestProblem.FORMAT_VERSION, result.problem)
    }

    @Test
    fun anEmptyOrUnrelatedFolderIsNoPack() {
        assertEquals(UsbPackFiles.ReadResult.NoPack, read())
        File(pack, "want.json").writeText("{}")
        assertEquals(UsbPackFiles.ReadResult.NoPack, read())
        assertEquals(UsbPackFiles.ReadResult.NoPack, UsbPackFiles.read(File(tmp.root, "missing")))
    }

    @Test
    fun anUnknownLayoutOrANonJsonDescriptorIsReportedAndOtherFoldersStayUsable() {
        region("aaa", descriptor(map(), layout = "2"))
        region("bbb", "not json")
        assertEquals(ManifestProblem.FORMAT_VERSION, (read() as UsbPackFiles.ReadResult.Bad).problem)
        region("ccc", descriptor(map()))
        val m = found()
        assertEquals(listOf("ccc"), m.items.map { it.id })
        assertEquals(2, m.skipped.size)
        // the layout is an integer 1, a string or a missing key is not
        assertTrue(parse(descriptor(map(), layout = "\"1\"")) is UsbFolderReader.DescriptorResult.Bad)
        assertTrue(parse("{\"files\":{}}") is UsbFolderReader.DescriptorResult.Bad)
        assertEquals(ManifestProblem.NOT_JSON, (parse("[]") as UsbFolderReader.DescriptorResult.Bad).problem)
    }

    private fun problems(vararg files: String): List<String> = (parse(descriptor(*files)) as UsbFolderReader.DescriptorResult.Ok).problems

    private fun entries(vararg files: String) = (parse(descriptor(*files)) as UsbFolderReader.DescriptorResult.Ok).entries

    @Test
    fun aBadEntryIsLeftOutAndTheOthersStay() {
        val ok = map()
        // wrong kind for the name
        assertEquals(1, problems(ok, "\"places.sqlite\":" + entry("map", 5000, "gzip", listOf("places.sqlite.gz" to 100L))).size)
        // unknown file name, unknown encoding, bad size, bad hash
        assertEquals(1, problems("\"x.pmtiles\":" + entry("map", 10, "identity", listOf("x.pmtiles" to 10L))).size)
        assertEquals(1, problems("\"map.pmtiles\":" + entry("map", 10, "zstd", listOf("map.pmtiles.zst" to 10L))).size)
        assertEquals(1, problems("\"map.pmtiles\":" + entry("map", 0, "identity", listOf("map.pmtiles" to 10L))).size)
        assertEquals(1, problems("\"map.pmtiles\":" + entry("map", 10, "identity", listOf("map.pmtiles" to 10L)).replace(sha, "xyz")).size)
        assertEquals(listOf("map.pmtiles"), entries(ok).map { it.plainName })
        // one bad does not reject the good
        val mixed = parse(descriptor(ok, "\"routing.tar\":{\"kind\":\"routing\"}")) as UsbFolderReader.DescriptorResult.Ok
        assertEquals(1, mixed.entries.size)
        assertEquals(1, mixed.problems.size)
    }

    @Test
    fun partNamesSizesAndSumsAreChecked() {
        // a single file is never numbered, a split object is numbered from 001 without gaps
        assertEquals(1, problems(routing(listOf("routing.tar.gz.001" to 2000L))).size)
        assertEquals(1, problems(routing(listOf("routing.tar.gz.001" to 2000L, "routing.tar.gz.003" to 1000L))).size)
        assertEquals(1, problems(routing(listOf("routing.tar.gz.002" to 2000L, "routing.tar.gz.001" to 1000L))).size)
        assertEquals(1, problems(routing(listOf("../routing.tar.gz" to 3000L))).size)
        // a part has to be 1 byte .. FAT32 max
        assertEquals(1, problems(routing(listOf("routing.tar.gz.001" to 0L, "routing.tar.gz.002" to 10L))).size)
        assertEquals(1, problems(routing(listOf("routing.tar.gz" to UsbLimits.FAT32_MAX_BYTES + 1))).size)
        assertEquals(0, problems(routing(listOf("routing.tar.gz" to UsbLimits.FAT32_MAX_BYTES))).size)
        // storage.bytes is the sum of the parts
        assertEquals(1, problems("\"routing.tar\":" + entry("routing", 9000, "gzip", listOf("routing.tar.gz" to 3000L), storedBytes = 3001L)).size)
        // an identity entry stores exactly the plain file
        assertEquals(1, problems("\"map.pmtiles\":" + entry("map", 1000, "identity", listOf("map.pmtiles" to 999L))).size)
        assertEquals(1, problems("\"map.pmtiles\":" + entry("map", 1000, "identity", listOf("map.pmtiles" to 1000L), storedSha = shaB)).size)
        // up to 999 parts
        val many = (1..999).map { "map.pmtiles.%03d".format(it) to 10L }
        assertEquals(0, problems("\"map.pmtiles\":" + entry("map", 9990, "identity", many, storedSha = sha)).size)
        val tooMany = (1..1000).map { "map.pmtiles.%03d".format(it) to 10L }
        assertEquals(1, problems("\"map.pmtiles\":" + entry("map", 10000, "identity", tooMany, storedSha = sha)).size)
    }

    @Test
    fun sizeCapsApplyToThePlainFile() {
        fun gz(bytes: Long) = "\"map.pmtiles\":" + entry("map", bytes, "gzip", listOf("map.pmtiles.gz" to 100L))
        assertEquals(0, problems(gz(UsbLimits.MAX_UNPACKED_BYTES)).size)
        assertEquals(1, problems(gz(UsbLimits.MAX_UNPACKED_BYTES + 1)).size)
        // a charger database is small
        val big = "\"c.sqlite\":" + entry("chargers", 600L * 1024 * 1024, "identity", listOf("c.sqlite" to 600L * 1024 * 1024))
        assertEquals(1, (parse(descriptor(big), chargers = true) as UsbFolderReader.DescriptorResult.Ok).problems.size)
    }

    @Test
    fun aDescriptorOfAnotherSizeThanTheLimitIsRefused() {
        val text = descriptor(map()) + " ".repeat(UsbLimits.MAX_DESCRIPTOR_BYTES)
        assertEquals(ManifestProblem.TOO_LARGE, (parse(text) as UsbFolderReader.DescriptorResult.Bad).problem)
    }

    @Test
    fun namesAreChecked() {
        assertTrue(UsbFolderReader.isPlainFileName("oberpfalz.pmtiles"))
        assertTrue(!UsbFolderReader.isPlainFileName("../x"))
        assertTrue(!UsbFolderReader.isPlainFileName("a/b"))
        assertTrue(!UsbFolderReader.isPlainFileName("a..b"))
        assertTrue(!UsbFolderReader.isPlainFileName("C:x"))
        assertTrue(UsbFolderReader.isExpectedName(UsbKind.ROUTING, "germany", "germany-0123456789abcdef-tiles.tar"))
        assertTrue(!UsbFolderReader.isExpectedName(UsbKind.MAP, "oberpfalz", "oberbayern.pmtiles"))
        assertTrue(UsbFolderReader.isValidFolder("oberpfalz"))
        assertTrue(UsbFolderReader.isValidFolder(".resources/chargers"))
        assertTrue(!UsbFolderReader.isValidFolder("../x"))
        assertTrue(!UsbFolderReader.isValidFolder(".devices"))
    }

    @Test
    fun regionManifestGivesVersionAndGroupAndDropsBadValues() {
        val info = UsbFolderReader.parseRegionManifest(manifest("v12", "germany"))
        assertEquals("v12", info.version)
        assertEquals("germany", info.group)
        assertNull(UsbFolderReader.parseRegionManifest("{\"routingGroup\":\"../x\"}").group)
        assertEquals("", UsbFolderReader.parseRegionManifest("{\"version\":\"a|b\"}").version)
        assertEquals(UsbFolderReader.RegionInfo("", null), UsbFolderReader.parseRegionManifest(null))
        assertEquals(UsbFolderReader.RegionInfo("", null), UsbFolderReader.parseRegionManifest("nope"))
    }

    @Test
    fun partFilesAreFoundInsideTheItemFolderOnly() {
        region("oberpfalz", descriptor(map(), routing()), manifest())
        val m = found()
        val item = m.items.single { it.kind == UsbKind.ROUTING }
        val files = UsbPackFiles.sourceParts(pack, item)!!
        assertEquals(listOf("routing.tar.gz.001", "routing.tar.gz.002"), files.map { it.name })
        assertTrue(files.all { it.parentFile == File(pack, "oberpfalz") })
        // an item that names a folder or part outside is refused
        val evil = item.copy(folder = "../x")
        assertNull(UsbPackFiles.sourceParts(pack, evil))
        val evilPart = item.copy(storage = item.storage.copy(parts = listOf(UsbPart("../x", 1, sha))))
        assertNull(UsbPackFiles.sourceParts(pack, evilPart))
    }

    @Test
    fun tooManyFilesAreRefused() {
        for (i in 0..(UsbLimits.MAX_ITEMS / 3)) region("r%03d".format(i), descriptor(map(), places(), routing()))
        assertEquals(ManifestProblem.TOO_MANY_ITEMS, (read() as UsbPackFiles.ReadResult.Bad).problem)
    }
}
