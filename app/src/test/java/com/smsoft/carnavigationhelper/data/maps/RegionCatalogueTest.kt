package com.smsoft.carnavigationhelper.data.maps

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class RegionCatalogueTest {
    private val hash = "a".repeat(64)

    private fun entry(
        id: String = "x",
        fileName: String = "x.pmtiles",
        size: Long = 10,
        sha: String = hash,
        urlPath: String = "x.pmtiles",
    ) = """{"id":"$id","name":"Name $id","fileName":"$fileName","sizeBytes":$size,"sha256":"$sha","urlPath":"$urlPath"}"""

    private fun catalogue(vararg entries: String) = """{"regions":[${entries.joinToString(",")}]}"""

    @Test
    fun parsesEntry() {
        val list = RegionCatalogue.parse(catalogue(entry(id = "oberpfalz", fileName = "oberpfalz.pmtiles")))
        assertEquals(1, list.size)
        assertEquals(
            MapRegion("oberpfalz", "Name oberpfalz", "oberpfalz.pmtiles", 10, hash, "x.pmtiles"),
            list[0]
        )
    }

    @Test
    fun ignoresUnknownKeys() {
        val text = """{"version":2,"regions":[{"id":"a","name":"A","fileName":"a.pmtiles","sizeBytes":1,"sha256":"$hash","urlPath":"a.pmtiles","extra":true}]}"""
        assertEquals(1, RegionCatalogue.parse(text).size)
    }

    @Test
    fun skipsUnsafeOrIncompleteEntries() {
        val list = RegionCatalogue.parse(
            catalogue(
                entry(id = "ok", fileName = "ok.pmtiles"),
                entry(id = "path", fileName = "../evil.pmtiles"),
                entry(id = "slash", fileName = "sub/dir.pmtiles"),
                entry(id = "ext", fileName = "a.txt"),
                entry(id = "size", fileName = "s.pmtiles", size = 0),
                entry(id = "sha", fileName = "h.pmtiles", sha = "abc"),
                entry(id = "url", fileName = "u.pmtiles", urlPath = "../u.pmtiles"),
                entry(id = "scheme", fileName = "c.pmtiles", urlPath = "http://other/c.pmtiles"),
            )
        )
        assertEquals(listOf("ok"), list.map { it.id })
    }

    @Test
    fun skipsRepeatedIds() {
        val list = RegionCatalogue.parse(catalogue(entry(id = "a"), entry(id = "a", fileName = "b.pmtiles")))
        assertEquals(1, list.size)
    }

    @Test(expected = IllegalArgumentException::class)
    fun malformedJsonThrows() {
        RegionCatalogue.parse("not json")
    }

    @Test
    fun emptyObjectGivesNoRegions() {
        assertTrue(RegionCatalogue.parse("{}").isEmpty())
    }

    @Test
    fun downloadUrlJoinsWithOneSlash() {
        assertEquals("http://h:1/a/b.pmtiles", RegionCatalogue.downloadUrl("http://h:1/a/", "b.pmtiles"))
        assertEquals("http://h:1/b.pmtiles", RegionCatalogue.downloadUrl("http://h:1", "/b.pmtiles"))
    }

    @Test
    fun serverUrlAcceptsOnlyHttpAndHttps() {
        assertEquals("http://192.168.1.2:8080", MapServerUrl.normalize(" http://192.168.1.2:8080/ "))
        assertEquals("https://maps.example.org/m", MapServerUrl.normalize("HTTPS://maps.example.org/m"))
        assertEquals("", MapServerUrl.normalize("   "))
        assertNull(MapServerUrl.normalize("ftp://host/x"))
        assertNull(MapServerUrl.normalize("192.168.1.2"))
        assertNull(MapServerUrl.normalize("http://"))
        assertNull(MapServerUrl.normalize("http://bad host"))
    }

    private fun file(kind: String = "map", name: String = "x.pmtiles", url: String = "x.pmtiles", bytes: Long = 10, sha: String = hash) =
        """{"kind":"$kind","name":"$name","url":"$url","bytes":$bytes,"sha256":"$sha"}"""

    private fun pack(id: String, vararg files: String) =
        """{"id":"$id","name":"Name $id","files":[${files.joinToString(",")}]}"""

    @Test
    fun parsesV2PackInKindOrder() {
        val text = catalogue(
            pack(
                "p",
                file("places", "p.sqlite", "p.sqlite", 3),
                file("map", "p.pmtiles", "dir/p.pmtiles", 1),
                file("routing", "p-tiles.tar", "p-tiles.tar", 2),
            )
        )
        val packs = RegionCatalogue.parsePacks(text)
        assertEquals(1, packs.size)
        assertEquals(
            listOf(RegionFileKind.MAP, RegionFileKind.ROUTING, RegionFileKind.PLACES),
            packs[0].files.map { it.kind }
        )
        assertEquals(6L, packs[0].totalBytes)
        assertEquals("dir/p.pmtiles", packs[0].file(RegionFileKind.MAP)!!.urlPath)
        // The v1 view still lists the map file
        assertEquals(listOf("p.pmtiles"), RegionCatalogue.parse(text).map { it.fileName })
    }

    @Test
    fun v1EntryBecomesMapOnlyPack() {
        val packs = RegionCatalogue.parsePacks(catalogue(entry(id = "a", fileName = "a.pmtiles", size = 7)))
        assertEquals(1, packs.size)
        assertEquals(listOf(RegionFileKind.MAP), packs[0].files.map { it.kind })
        assertEquals(7L, packs[0].totalBytes)
    }

    @Test
    fun v1AndV2MayBeMixed() {
        val packs = RegionCatalogue.parsePacks(
            catalogue(entry(id = "a", fileName = "a.pmtiles"), pack("b", file(name = "b.pmtiles", url = "b.pmtiles")))
        )
        assertEquals(listOf("a", "b"), packs.map { it.id })
    }

    @Test
    fun v2RejectsUnsafeEntriesAsAWhole() {
        val packs = RegionCatalogue.parsePacks(
            catalogue(
                pack("ok", file()),
                pack("kind", file(), file("sound", "a.mp3", "a.mp3")),
                pack("ext", file("routing", "t.pmtiles", "t.pmtiles")),
                pack("trav", file("routing", "../t.tar", "t.tar")),
                pack("slash", file("places", "sub/p.sqlite", "p.sqlite")),
                pack("size", file(bytes = 0)),
                pack("neg", file(bytes = -5)),
                pack("sha", file(sha = "xyz")),
                pack("urltrav", file(url = "../x.pmtiles")),
                pack("urlscheme", file(url = "http://evil/x.pmtiles")),
                pack("dup", file(), file(name = "y.pmtiles", url = "y.pmtiles")),
                pack("none"),
                pack("ok", file(name = "again.pmtiles", url = "again.pmtiles")),
            )
        )
        assertEquals(listOf("ok"), packs.map { it.id })
        assertEquals("x.pmtiles", packs[0].files[0].name)
    }

    @Test
    fun bundledCatalogueHasThreeFilePack() {
        val file = listOf("src/main/assets/regions.json", "app/src/main/assets/regions.json")
            .map { File(it) }.first { it.isFile }
        val pack = RegionCatalogue.parsePacks(file.readText()).first { it.id == "oberpfalz" }
        assertEquals("oberpfalz", pack.id)
        assertEquals(RegionFileKind.entries.toList(), pack.files.map { it.kind })
        assertEquals("oberpfalz-tiles.tar", pack.file(RegionFileKind.ROUTING)!!.name)
        assertEquals("oberpfalz-places.sqlite", pack.file(RegionFileKind.PLACES)!!.name)
    }

    @Test
    fun bundledMittelfrankenPackHasCombinedRoutingTiles() {
        val file = listOf("src/main/assets/regions.json", "app/src/main/assets/regions.json")
            .map { File(it) }.first { it.isFile }
        val pack = RegionCatalogue.parsePacks(file.readText()).first { it.id == "mittelfranken" }
        assertEquals(RegionFileKind.entries.toList(), pack.files.map { it.kind })
        assertEquals("oberpfalz-mittelfranken-tiles.tar", pack.file(RegionFileKind.ROUTING)!!.name)
        assertEquals("mittelfranken-places.sqlite", pack.file(RegionFileKind.PLACES)!!.name)
        assertEquals("mittelfranken.pmtiles", pack.file(RegionFileKind.MAP)!!.name)
        pack.files.forEach { assertTrue(it.bytes > 0 && it.sha256.length == 64) }
    }

    @Test
    fun packStatusAndMissingKinds() {
        val pack = RegionCatalogue.parsePacks(
            catalogue(pack("p", file("map", "p.pmtiles"), file("routing", "p.tar", "p.tar")))
        ).single()
        assertEquals(PackStatus.NOT_INSTALLED, PackState.status(pack, emptySet()))
        assertEquals(PackStatus.PARTIAL, PackState.status(pack, setOf(RegionFileKind.MAP)))
        assertEquals(listOf(RegionFileKind.ROUTING), PackState.missing(pack, setOf(RegionFileKind.MAP)))
        assertEquals(PackStatus.COMPLETE, PackState.status(pack, setOf(RegionFileKind.MAP, RegionFileKind.ROUTING)))
    }

    @Test
    fun aCentralEuropeRoutingFileCountsAsTheRoutingOfARegion() {
        val root = java.nio.file.Files.createTempDirectory("packs").toFile()
        try {
            val dirs: KindDirs = { File(root, it.dirName).also { d -> d.mkdirs() } }
            val pack = RegionCatalogue.parsePacks(
                catalogue(pack("p", file("map", "p.pmtiles"), file("routing", "p.tar", "p.tar"), file("places", "p.sqlite", "p.sqlite")))
            ).single()
            File(dirs(RegionFileKind.MAP), "p.pmtiles").writeText("m")
            File(dirs(RegionFileKind.PLACES), "p.sqlite").writeText("s")
            assertEquals(PackStatus.PARTIAL, PackState.status(pack, RegionStore.installedKinds(dirs, pack)))
            // another group's or a malformed name does not count
            File(dirs(RegionFileKind.ROUTING), "germany-1b010426-tiles.tar").writeText("x")
            File(dirs(RegionFileKind.ROUTING), "centraleurope-tiles.tar").writeText("x")
            assertEquals(PackStatus.PARTIAL, PackState.status(pack, RegionStore.installedKinds(dirs, pack)))
            File(dirs(RegionFileKind.ROUTING), "centraleurope-1b010426-tiles.tar").writeText("x")
            assertEquals(PackStatus.COMPLETE, PackState.status(pack, RegionStore.installedKinds(dirs, pack)))
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun deletePackRemovesAllFilesAndParts() {
        val root = java.nio.file.Files.createTempDirectory("packs").toFile()
        try {
            val dirs: KindDirs = { File(root, it.dirName).also { d -> d.mkdirs() } }
            val pack = RegionCatalogue.parsePacks(
                catalogue(pack("p", file("map", "p.pmtiles"), file("routing", "p.tar", "p.tar"), file("places", "p.sqlite", "p.sqlite")))
            ).single()
            File(dirs(RegionFileKind.MAP), "p.pmtiles").writeText("m")
            File(dirs(RegionFileKind.ROUTING), "p.tar.part").writeText("r")
            File(dirs(RegionFileKind.PLACES), "p.sqlite").writeText("s")
            File(dirs(RegionFileKind.PLACES), "other.sqlite").writeText("keep")
            assertEquals(
                setOf(RegionFileKind.MAP, RegionFileKind.PLACES),
                RegionStore.installedKinds(dirs, pack)
            )
            val before = RegionStore.version.value
            assertTrue(RegionStore.deletePack(dirs, pack))
            assertEquals(before + 1, RegionStore.version.value)
            assertTrue(RegionStore.installedKinds(dirs, pack).isEmpty())
            assertFalse(File(dirs(RegionFileKind.ROUTING), "p.tar.part").exists())
            assertTrue(File(dirs(RegionFileKind.PLACES), "other.sqlite").exists())
        } finally {
            root.deleteRecursively()
        }
    }

    // The bundled catalogue must stay readable and point at a valid entry
    @Test
    fun bundledCatalogueIsValid() {
        val file = listOf("src/main/assets/regions.json", "app/src/main/assets/regions.json")
            .map { File(it) }.first { it.isFile }
        val list = RegionCatalogue.parse(file.readText())
        assertEquals(setOf("oberpfalz", "mittelfranken"), list.map { it.id }.toSet())
        val region = list.first { it.id == "oberpfalz" }
        assertEquals("oberpfalz", region.id)
        assertEquals("oberpfalz.pmtiles", region.fileName)
        assertEquals(65959026L, region.sizeBytes)
        assertFalse(region.sha256.isBlank())
    }

    @Test
    fun installedFilesSkipsPartAndSorts() {
        val dir = java.nio.file.Files.createTempDirectory("regions").toFile()
        try {
            File(dir, "b.pmtiles").writeText("b")
            File(dir, "a.pmtiles").writeText("a")
            File(dir, "c.pmtiles.part").writeText("c")
            File(dir, "notes.txt").writeText("n")
            assertEquals(listOf("a.pmtiles", "b.pmtiles"), RegionStore.installedFiles(dir).map { it.name })
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun deleteBumpsVersionAndRemovesPart() {
        val dir = java.nio.file.Files.createTempDirectory("regions").toFile()
        try {
            File(dir, "a.pmtiles").writeText("a")
            File(dir, "a.pmtiles.part").writeText("p")
            val before = RegionStore.version.value
            assertTrue(RegionStore.delete(dir, "a.pmtiles"))
            assertEquals(before + 1, RegionStore.version.value)
            assertTrue(dir.listFiles()!!.isEmpty())
        } finally {
            dir.deleteRecursively()
        }
    }

    private fun gz(url: String = "p-tiles.tar.gz", bytes: String = "4", sha: String = "b".repeat(64), encoding: String = "\"gzip\"") =
        """{"encoding":$encoding,"url":"$url","bytes":$bytes,"sha256":"$sha"}"""

    private fun withTransfer(file: String, transfer: String) = file.removeSuffix("}") + ""","transfer":$transfer}"""

    @Test
    fun aTransferBlockIsParsedAndThePlainFieldsStayTheSame() {
        val plain = file("routing", "p-tiles.tar", "p-tiles.tar", 10)
        val text = catalogue(pack("p", file("map", "p.pmtiles", "p.pmtiles"), withTransfer(plain, gz())))
        val routing = RegionCatalogue.parsePacks(text).single().file(RegionFileKind.ROUTING)!!
        assertEquals(RegionTransfer("gzip", "p-tiles.tar.gz", 4, "b".repeat(64)), routing.transfer)
        val without = RegionCatalogue.parsePacks(catalogue(pack("p", file("map", "p.pmtiles", "p.pmtiles"), plain))).single()
        assertEquals(without.file(RegionFileKind.ROUTING)!!.copy(transfer = routing.transfer), routing)
        assertNull(without.file(RegionFileKind.ROUTING)!!.transfer)
        // the download unit carries it
        val pack = RegionCatalogue.parsePacks(text).single()
        assertEquals(routing.transfer, pack.unit(routing).transfer)
        // the plain map file has none
        assertNull(pack.file(RegionFileKind.MAP)!!.transfer)
    }

    @Test
    fun aBadTransferBlockKeepsTheFilePlainAndTheRegionListed() {
        val plain = file("routing", "p-tiles.tar", "p-tiles.tar", 10)
        val bad = listOf(
            "\"gzip\"", "[1,2]", "null", "7", gz(encoding = "\"zstd\""), gz(bytes = "\"4\""), gz(bytes = "0"), gz(bytes = "-1"),
            gz(sha = "xyz"), gz(url = "../p.tar.gz"), gz(url = "http://evil/p.tar.gz"), gz(bytes = "1.5"),
        )
        for (transfer in bad) {
            val packs = RegionCatalogue.parsePacks(catalogue(pack("p", file("map", "p.pmtiles", "p.pmtiles"), withTransfer(plain, transfer))))
            assertEquals(transfer, 1, packs.size)
            val routing = packs.single().file(RegionFileKind.ROUTING)!!
            assertNull(transfer, routing.transfer)
            assertEquals("p-tiles.tar", routing.urlPath)
            assertEquals(10L, routing.bytes)
        }
    }

    @Test
    fun theHomeAssistantCatalogueCarriesTransfers() {
        val routing = withTransfer(
            """{"kind":"routing","url":"/api/regions/files/p/routing.tar","sizeBytes":10,"sha256":"$hash"}""",
            gz(url = "/api/regions/files/p/routing.tar.gz"),
        )
        val map = """{"kind":"map","url":"/api/regions/files/p/map.pmtiles","sizeBytes":10,"sha256":"$hash"}"""
        // no file names: the add-on's defaults "pp.pmtiles", "pp-routing.tar"
        val pack = RegionCatalogue.parseHaPacks(catalogue(pack("pp", map, routing))).single()
        assertEquals("pp-routing.tar", pack.file(RegionFileKind.ROUTING)!!.name)
        val file = pack.file(RegionFileKind.ROUTING)!!
        assertEquals("/api/regions/files/p/routing.tar.gz", file.transfer!!.urlPath)
        assertEquals(10L, file.bytes)
        assertEquals("/api/regions/files/p/routing.tar", file.urlPath)
    }

    @Test
    fun v1EntriesHaveNoTransfer() {
        assertNull(RegionCatalogue.parse(catalogue(entry())).single().transfer)
    }
}
