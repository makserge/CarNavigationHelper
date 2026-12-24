package com.smsoft.carnavigationhelper.data.maps

import com.smsoft.carnavigationhelper.nav.RoutingFiles
import com.smsoft.carnavigationhelper.nav.RoutingTileDir
import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.InetSocketAddress
import java.nio.file.Files
import java.security.MessageDigest
import java.util.concurrent.CopyOnWriteArrayList
import java.util.zip.GZIPOutputStream

class RegionPackDownloaderTest {
    private lateinit var root: File
    private lateinit var server: HttpServer
    private val mapData = ByteArray(120_000) { (it * 7).toByte() }
    private val tarData = ByteArray(80_000) { (it * 13 + 1).toByte() }
    private val dbData = ByteArray(40_000) { (it * 5 + 2).toByte() }
    private val tarGz = gzip(tarData)
    private val paths = CopyOnWriteArrayList<String>()
    private val ranges = CopyOnWriteArrayList<String?>()
    private var changes = 0

    private val serverUrl get() = "http://127.0.0.1:${server.address.port}"
    private val dirs: KindDirs = { File(root, it.dirName).also { d -> d.mkdirs() } }

    private fun sha(b: ByteArray) =
        MessageDigest.getInstance("SHA-256").digest(b).joinToString("") { "%02x".format(it) }

    private fun gzip(bytes: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        GZIPOutputStream(out).use { it.write(bytes) }
        return out.toByteArray()
    }

    // The routing file offered compressed too
    private fun compressedPack() = pack().let { p ->
        p.copy(files = p.files.map {
            if (it.kind == RegionFileKind.ROUTING) it.copy(transfer = RegionTransfer("gzip", "r-tiles.tar.gz", tarGz.size.toLong(), sha(tarGz))) else it
        })
    }

    private fun pack(dbSha: String = sha(dbData)) = RegionPack(
        "r", "R",
        listOf(
            RegionFile(RegionFileKind.MAP, "r.pmtiles", "r.pmtiles", mapData.size.toLong(), sha(mapData)),
            RegionFile(RegionFileKind.ROUTING, "r-tiles.tar", "r-tiles.tar", tarData.size.toLong(), sha(tarData)),
            RegionFile(RegionFileKind.PLACES, "r-places.sqlite", "r-places.sqlite", dbData.size.toLong(), dbSha),
        )
    )

    private fun downloader(free: Long = Long.MAX_VALUE) =
        RegionPackDownloader(dirs, freeSpace = { free }, onChanged = { changes++ }, readTimeoutMs = 5_000)

    private fun run(p: RegionPack = pack(), free: Long = Long.MAX_VALUE) =
        runBlocking { downloader(free).download(p, serverUrl).toList() }

    @Before
    fun setUp() {
        root = Files.createTempDirectory("pack").toFile()
        server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { ex -> handle(ex) }
        server.start()
    }

    @After
    fun tearDown() {
        server.stop(0)
        root.deleteRecursively()
    }

    private fun handle(ex: HttpExchange) {
        try {
            paths.add(ex.requestURI.path)
            val range = ex.requestHeaders.getFirst("Range")
            ranges.add(range)
            val content = when (ex.requestURI.path) {
                "/r.pmtiles" -> mapData
                "/r-tiles.tar" -> tarData
                "/r-places.sqlite" -> dbData
                "/r-tiles.tar.gz" -> tarGz
                else -> {
                    ex.sendResponseHeaders(404, -1)
                    return
                }
            }
            val start = if (range != null) Regex("bytes=(\\d+)-").find(range)!!.groupValues[1].toInt() else 0
            if (start > 0) {
                ex.responseHeaders.add("Content-Range", "bytes $start-${content.size - 1}/${content.size}")
                ex.sendResponseHeaders(206, (content.size - start).toLong())
            } else {
                ex.sendResponseHeaders(200, content.size.toLong())
            }
            ex.responseBody.use { it.write(content, start, content.size - start) }
        } catch (_: Exception) {
            // The client went away
        } finally {
            ex.close()
        }
    }

    @Test
    fun downloadsAllFilesInOrderIntoTheirFolders() {
        val states = run()
        assertEquals(PackDownloadState.Done, states.last())
        assertEquals(listOf("/r.pmtiles", "/r-tiles.tar", "/r-places.sqlite"), paths.toList())
        assertTrue(File(root, "maps/r.pmtiles").readBytes().contentEquals(mapData))
        assertTrue(File(root, "routing/r-tiles.tar").readBytes().contentEquals(tarData))
        assertTrue(File(root, "places/r-places.sqlite").readBytes().contentEquals(dbData))
        assertEquals(3, changes)
        assertEquals(RegionFileKind.entries.toSet(), RegionStore.installedKinds(dirs, pack()))
    }

    @Test
    fun progressCoversTheWholePackAndEndsAtTotal() {
        val total = pack().totalBytes
        val progress = run().filterIsInstance<PackDownloadState.Progress>()
        assertTrue(progress.all { it.totalBytes == total })
        assertEquals(total, progress.maxOf { it.bytesDone })
    }

    @Test
    fun completesAPartialPackWithoutRefetchingInstalledFiles() {
        File(dirs(RegionFileKind.MAP), "r.pmtiles").writeBytes(mapData)
        File(dirs(RegionFileKind.ROUTING), "r-tiles.tar.part").writeBytes(tarData.copyOf(30_000))
        File(dirs(RegionFileKind.ROUTING), "r-tiles.tar.part.meta").writeText(PartMeta(sha(tarData), tarData.size.toLong()).encode())
        val states = run()
        assertEquals(PackDownloadState.Done, states.last())
        assertEquals(listOf("/r-tiles.tar", "/r-places.sqlite"), paths.toList())
        assertEquals("bytes=30000-", ranges[0])
        assertEquals(2, changes)
        // Progress counts the installed map from the start
        val first = states.filterIsInstance<PackDownloadState.Progress>().first()
        assertTrue(first.bytesDone >= mapData.size)
    }

    @Test
    fun alreadyCompletePackDoesNothing() {
        run()
        paths.clear()
        assertEquals(listOf<PackDownloadState>(PackDownloadState.Done), run())
        assertTrue(paths.isEmpty())
    }

    @Test
    fun spaceCheckCountsTheTotalRemaining() {
        val p = pack()
        val needed = p.totalBytes + RegionDownloader.RESERVE_BYTES
        val states = run(p, free = needed - 1)
        assertEquals(
            listOf<PackDownloadState>(PackDownloadState.Failed(null, RegionDownloadError.NotEnoughSpace(needed))),
            states
        )
        assertTrue(paths.isEmpty())
        assertEquals(PackDownloadState.Done, run(p, free = needed).last())
    }

    @Test
    fun remainingBytesIgnoreInstalledFilesAndCountParts() {
        File(dirs(RegionFileKind.MAP), "r.pmtiles").writeBytes(mapData)
        File(dirs(RegionFileKind.ROUTING), "r-tiles.tar.part").writeBytes(ByteArray(10_000))
        assertEquals(
            (tarData.size - 10_000 + dbData.size).toLong(),
            RegionPackDownloader.remainingBytes(pack(), dirs)
        )
    }

    @Test
    fun failureStopsThePackAndKeepsInstalledFiles() {
        val states = run(pack(dbSha = "0".repeat(64)))
        assertEquals(
            PackDownloadState.Failed(RegionFileKind.PLACES, RegionDownloadError.HashMismatch),
            states.last()
        )
        assertEquals(setOf(RegionFileKind.MAP, RegionFileKind.ROUTING), RegionStore.installedKinds(dirs, pack()))
        assertFalse(File(root, "places/r-places.sqlite").exists())
        assertFalse(File(root, "places/r-places.sqlite.part").exists())
    }

    @Test
    fun aCompressedFileIsDownloadedAsGzipAndInstalledPlain() {
        assertTrue(tarGz.size < tarData.size)
        val p = compressedPack()
        val states = run(p)
        assertEquals(PackDownloadState.Done, states.last())
        assertEquals(listOf("/r.pmtiles", "/r-tiles.tar.gz", "/r-places.sqlite"), paths.toList())
        assertTrue(File(root, "routing/r-tiles.tar").readBytes().contentEquals(tarData))
        assertEquals(listOf("r-tiles.tar"), File(root, "routing").list()!!.toList())
        // progress in installed bytes, ending at the size of the pack
        val progress = states.filterIsInstance<PackDownloadState.Progress>()
        assertTrue(progress.all { it.totalBytes == p.totalBytes && it.bytesDone <= p.totalBytes })
        assertEquals(p.totalBytes, progress.maxOf { it.bytesDone })
    }

    @Test
    fun spaceCheckOfACompressedFileCountsTheGzipAndTheUnpackedFile() {
        val p = compressedPack()
        val compressedNeed = mapData.size + (tarGz.size + tarData.size) + dbData.size + RegionDownloader.RESERVE_BYTES
        val plainNeed = mapData.size + tarData.size + dbData.size + RegionDownloader.RESERVE_BYTES
        // the pack check uses the lower need: RegionDownloader falls back to the plain file when only that fits
        assertEquals(plainNeed - RegionDownloader.RESERVE_BYTES, RegionPackDownloader.neededSpace(p, dirs))
        val tooLittle = run(p, free = plainNeed - 1)
        assertEquals(listOf<PackDownloadState>(PackDownloadState.Failed(null, RegionDownloadError.NotEnoughSpace(plainNeed))), tooLittle)
        assertTrue(paths.isEmpty())
        // exactly the plain need passes the pack check; each file then picks the variant that fits (RegionDownloaderTest)
        assertTrue(compressedNeed > plainNeed)
        val states = run(p, free = plainNeed)
        assertEquals(PackDownloadState.Done, states.last())
        assertTrue(File(root, "routing/r-tiles.tar").readBytes().contentEquals(tarData))
    }

    @Test
    fun remainingAndNeededBytesAboveFourGibAreExactLongs() {
        val gib = 1L shl 30
        val plain = 5 * gib
        val gz = 2 * gib
        val big = RegionPack(
            "r", "R",
            listOf(
                RegionFile(RegionFileKind.MAP, "r.pmtiles", "r.pmtiles", 100, sha(mapData)),
                RegionFile(
                    RegionFileKind.ROUTING, "r-tiles.tar", "r-tiles.tar", plain, sha(tarData),
                    RegionTransfer("gzip", "r-tiles.tar.gz", gz, sha(tarGz)),
                ),
            ),
        )
        // a small partial download of the compressed file (no real big files)
        File(dirs(RegionFileKind.ROUTING), "r-tiles.tar.gz.part").writeBytes(ByteArray(1000))
        // remaining: in installed units, the compressed part counted with its share (1000 / 2 GiB of 5 GiB = 2500)
        assertEquals(100 + plain - 2500, RegionPackDownloader.remainingBytes(big, dirs))
        // needed: the unpacked file and, once the compressed one is gone, its tile folder
        val tiles = RoutingTileDir.unpackSpace(plain)
        assertEquals(100 + (tiles - 1000) + plain, RegionPackDownloader.neededSpace(big, dirs))
        // the map is there: only the routing file counts
        File(dirs(RegionFileKind.MAP), "r.pmtiles").writeBytes(ByteArray(100))
        assertEquals((tiles - 1000) + plain, RegionPackDownloader.neededSpace(big, dirs))
        // a plain download of the routing file under way (and no compressed part) is finished plain
        RegionStore.deletePart(dirs(RegionFileKind.ROUTING), "r-tiles.tar")
        File(dirs(RegionFileKind.ROUTING), "r-tiles.tar.part").writeBytes(ByteArray(3000))
        File(dirs(RegionFileKind.ROUTING), "r-tiles.tar.part.meta").writeText(PartMeta(sha(tarData), plain).encode())
        assertEquals(plain - 3000, RegionPackDownloader.remainingBytes(big, dirs))
        assertEquals(plain - 3000 + tiles, RegionPackDownloader.neededSpace(big, dirs))
    }

    @Test
    fun routingPicksTheLargestTar() {
        val d = Files.createTempDirectory("routing").toFile()
        try {
            val a = File(d, "a.tar").also { it.writeBytes(ByteArray(10)) }
            val b = File(d, "b.tar").also { it.writeBytes(ByteArray(30)) }
            File(d, "c.tar.part").writeBytes(ByteArray(99))
            File(d, "d.txt").writeBytes(ByteArray(99))
            assertEquals(b, RoutingFiles.largest(d.listFiles()!!.toList()))
            assertEquals(a, RoutingFiles.largest(listOf(a)))
            assertNull(RoutingFiles.largest(emptyList()))
        } finally {
            d.deleteRecursively()
        }
    }
}
