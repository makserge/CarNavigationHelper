package com.smsoft.carnavigationhelper.data.maps

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.net.InetSocketAddress
import java.nio.file.Files
import java.security.MessageDigest
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

// Downloads from the Home Assistant add-on: bearer header, Range with If-Range / ETag, SHA-256 check, atomic replace
class RegionDownloaderHaTest {
    private lateinit var dir: File
    private lateinit var server: HttpServer
    private var data = ByteArray(200_000) { (it * 17 + it / 5).toByte() }
    private val seenAuth = CopyOnWriteArrayList<String?>()
    private val seenRange = CopyOnWriteArrayList<String?>()
    private val seenIfRange = CopyOnWriteArrayList<String?>()

    @Volatile
    private var etag = "\"v1\""

    private val base get() = "http://127.0.0.1:${server.address.port}"
    private val headers = mapOf("Authorization" to "Bearer secret")

    private fun sha(bytes: ByteArray) =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    private fun region(content: ByteArray = data) = MapRegion(
        "r", "R", "r.pmtiles", content.size.toLong(), sha(content), "/api/regions/files/r/map.pmtiles",
    )

    private fun downloader(replace: Boolean = false, withHeaders: Boolean = true) = RegionDownloader(
        dir, freeSpace = { Long.MAX_VALUE }, onChanged = {}, readTimeoutMs = 5_000,
        headers = if (withHeaders) headers else emptyMap(), replaceExisting = replace,
    )

    private fun run(d: RegionDownloader = downloader(), r: MapRegion = region()) =
        runBlocking { d.download(r, base).toList() }

    private fun part() = File(dir, "r.pmtiles.part")
    private fun target() = File(dir, "r.pmtiles")
    private fun metaFile() = File(dir, "r.pmtiles.part.meta")

    // The meta file a partial download of [r] leaves behind
    private fun writeMeta(etag: String?, sha256: String = sha(data), size: Long = data.size.toLong()) =
        metaFile().writeText(PartMeta(sha256, size, etag).encode())

    // A routing archive that two regions share (served slowly so that the two requests overlap)
    private val sharedData = ByteArray(300_000) { (it * 7 + it / 3).toByte() }
    private val sharedRequests = AtomicInteger()
    private val sharedRange = CopyOnWriteArrayList<String?>()

    private fun handleShared(ex: HttpExchange) {
        try {
            sharedRequests.incrementAndGet()
            sharedRange.add(ex.requestHeaders.getFirst("Range"))
            ex.sendResponseHeaders(200, sharedData.size.toLong())
            ex.responseBody.use { out ->
                var at = 0
                while (at < sharedData.size) {
                    val n = minOf(20_000, sharedData.size - at)
                    out.write(sharedData, at, n)
                    out.flush()
                    at += n
                    Thread.sleep(40)
                }
            }
        } catch (_: Exception) {
        } finally {
            ex.close()
        }
    }

    private fun sharedRegion(id: String) = MapRegion(
        id, id, "shared-tiles.tar", sharedData.size.toLong(), sha(sharedData), "/api/regions/files/shared/routing.tar",
    )

    @Before
    fun setUp() {
        dir = Files.createTempDirectory("ha-regions").toFile()
        server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/api/regions/files/r/map.pmtiles") { ex -> handle(ex) }
        server.createContext("/api/regions/files/shared/routing.tar") { ex -> handleShared(ex) }
        server.start()
    }

    @After
    fun tearDown() {
        server.stop(0)
        dir.deleteRecursively()
    }

    private fun handle(ex: HttpExchange) {
        try {
            val auth = ex.requestHeaders.getFirst("Authorization")
            seenAuth.add(auth)
            if (auth != "Bearer secret") {
                ex.sendResponseHeaders(401, -1)
                return
            }
            val range = ex.requestHeaders.getFirst("Range")
            val ifRange = ex.requestHeaders.getFirst("If-Range")
            seenRange.add(range)
            seenIfRange.add(ifRange)
            ex.responseHeaders.add("ETag", etag)
            // RFC 9110: a Range request is honoured only when If-Range (if sent) matches the current ETag
            val honour = range != null && (ifRange == null || ifRange == etag)
            val start = if (honour) Regex("bytes=(\\d+)-").find(range!!)!!.groupValues[1].toInt() else 0
            if (start > 0) {
                ex.responseHeaders.add("Content-Range", "bytes $start-${data.size - 1}/${data.size}")
                ex.sendResponseHeaders(206, (data.size - start).toLong())
            } else {
                ex.sendResponseHeaders(200, data.size.toLong())
            }
            ex.responseBody.use { it.write(data, start, data.size - start) }
        } catch (_: Exception) {
        } finally {
            ex.close()
        }
    }

    @Test
    fun sendsBearerTokenAndInstallsVerifiedFile() {
        val states = run()
        assertEquals(RegionDownloadState.Done, states.last())
        assertEquals(listOf<String?>("Bearer secret"), seenAuth.toList())
        assertTrue(target().readBytes().contentEquals(data))
        assertFalse(part().exists())
        assertFalse(metaFile().exists())
    }

    @Test
    fun withoutTheTokenTheServerRefusesWith401() {
        val states = run(downloader(withHeaders = false))
        assertEquals(RegionDownloadState.Failed(RegionDownloadError.Http(401)), states.last())
        assertFalse(target().exists())
    }

    @Test
    fun resumesWithRangeAndIfRangeFromTheSavedEtag() {
        part().writeBytes(data.copyOfRange(0, 80_000))
        writeMeta("\"v1\"")
        val states = run()
        assertEquals(RegionDownloadState.Done, states.last())
        assertEquals(listOf<String?>("bytes=80000-"), seenRange.toList())
        assertEquals(listOf<String?>("\"v1\""), seenIfRange.toList())
        assertTrue(target().readBytes().contentEquals(data))
    }

    @Test
    fun changedFileOnTheServerRestartsFromZeroInsteadOfCorruptingTheFile() {
        // The partial file belongs to version v0 (other bytes); the server is at v1 and answers 200 to If-Range
        part().writeBytes(ByteArray(80_000) { 1 })
        writeMeta("\"v0\"")
        val states = run()
        assertEquals(RegionDownloadState.Done, states.last())
        assertEquals(listOf<String?>("\"v0\""), seenIfRange.toList())
        assertTrue(target().readBytes().contentEquals(data))
    }

    @Test
    fun weakEtagRestartsWithoutRange() {
        part().writeBytes(data.copyOfRange(0, 80_000))
        writeMeta("W/\"v1\"")
        val states = run()
        assertEquals(RegionDownloadState.Done, states.last())
        assertEquals(listOf<String?>(null), seenRange.toList())
    }

    @Test
    fun wrongHashIsRejectedAndNothingIsInstalled() {
        val bad = region().copy(sha256 = "0".repeat(64))
        val states = run(r = bad)
        assertEquals(RegionDownloadState.Failed(RegionDownloadError.HashMismatch), states.last())
        assertFalse(target().exists())
        assertFalse(part().exists())
        assertFalse(metaFile().exists())
        // A fresh download that does not match is a real failure: no second try
        assertEquals(1, seenRange.size)
    }

    @Test
    fun partWithoutMetaIsStartedAgainNotContinued() {
        part().writeBytes(data.copyOfRange(0, 80_000))
        val states = run()
        assertEquals(RegionDownloadState.Done, states.last())
        assertEquals(listOf<String?>(null), seenRange.toList())
        assertTrue(target().readBytes().contentEquals(data))
    }

    @Test
    fun partOfAnotherCatalogueShaIsStartedAgain() {
        // Same name and size, but the meta file says the part belongs to other content
        part().writeBytes(data.copyOfRange(0, 80_000))
        writeMeta("\"v1\"", sha256 = "c".repeat(64))
        val states = run()
        assertEquals(RegionDownloadState.Done, states.last())
        assertEquals(listOf<String?>(null), seenRange.toList())
        assertTrue(target().readBytes().contentEquals(data))
    }

    @Test
    fun completePartWithAnotherShaIsNotInstalledAndNotTrusted() {
        // A complete .part that was left from older content: no request is skipped, the new file is fetched
        part().writeBytes(ByteArray(data.size) { 5 })
        writeMeta("\"v0\"", sha256 = "d".repeat(64))
        val states = run()
        assertEquals(RegionDownloadState.Done, states.last())
        assertEquals(1, seenRange.size)
        assertTrue(target().readBytes().contentEquals(data))
    }

    @Test
    fun completePartWithMatchingMetaIsVerifiedWithoutARequest() {
        part().writeBytes(data)
        writeMeta("\"v1\"")
        val states = run()
        assertEquals(RegionDownloadState.Done, states.last())
        assertTrue(seenRange.isEmpty())
        assertTrue(target().readBytes().contentEquals(data))
    }

    @Test
    fun completeCorruptPartThatMatchesItsMetaIsRetriedOnceFromZero() {
        // Meta says it is this entry but the bytes are wrong (disk error): hash mismatch, then once from zero
        part().writeBytes(ByteArray(data.size) { 5 })
        writeMeta("\"v1\"")
        val states = run()
        assertEquals(RegionDownloadState.Done, states.last())
        assertEquals(listOf<String?>(null), seenRange.toList())
        assertTrue(target().readBytes().contentEquals(data))
    }

    @Test
    fun hashMismatchAfterAResumeIsRetriedOnceFromZero() {
        // The prefix is wrong although the meta file matches: the resume ends in a mismatch, then one clean download
        part().writeBytes(ByteArray(80_000) { 1 })
        writeMeta("\"v1\"")
        val states = run()
        assertEquals(RegionDownloadState.Done, states.last())
        assertEquals(listOf<String?>("bytes=80000-", null), seenRange.toList())
        assertTrue(target().readBytes().contentEquals(data))
    }

    @Test
    fun hashMismatchAfterAResumeAndAgainFromZeroIsAFailure() {
        part().writeBytes(ByteArray(80_000) { 1 })
        val bad = region().copy(sha256 = "0".repeat(64))
        PartMeta(bad.sha256, bad.sizeBytes, "\"v1\"").let { metaFile().writeText(it.encode()) }
        val states = run(r = bad)
        assertEquals(RegionDownloadState.Failed(RegionDownloadError.HashMismatch), states.last())
        assertEquals(2, seenRange.size)
        assertFalse(target().exists())
        assertFalse(part().exists())
    }

    @Test
    fun freshTransferWritesMetaBeforeTheFirstByteIsKept() {
        val region = sharedRegion("a")
        val worker = kotlin.concurrent.thread {
            runBlocking {
                RegionDownloader(dir, freeSpace = { Long.MAX_VALUE }, onChanged = {}, readTimeoutMs = 5_000, headers = headers)
                    .download(region, base).toList()
            }
        }
        val meta = File(dir, "shared-tiles.tar.part.meta")
        val deadline = System.currentTimeMillis() + 30_000
        // The downloader replaces the meta file while it runs (rename) and deletes it at the end: on Windows a read
        // at that moment fails with "used by another process", so the read is tried again
        var decoded: PartMeta? = null
        while (decoded == null && System.currentTimeMillis() < deadline) {
            decoded = runCatching { PartMeta.decode(meta.readText()) }.getOrNull()
            if (decoded == null) Thread.sleep(10)
        }
        decoded!!
        assertEquals(region.sha256, decoded.sha256)
        assertEquals(region.sizeBytes, decoded.size)
        worker.join(10_000)
        assertTrue(File(dir, "shared-tiles.tar").isFile)
        assertFalse(meta.exists())
    }

    // ---- B1: two regions share one routing archive ----

    @Test
    fun twoDownloadsOfTheSameFileFetchItOnce() {
        val results = runBlocking {
            listOf("a", "b").map { id ->
                async(kotlinx.coroutines.Dispatchers.Default) {
                    RegionDownloader(dir, freeSpace = { Long.MAX_VALUE }, onChanged = {}, readTimeoutMs = 5_000, headers = headers)
                        .download(sharedRegion(id), base).toList().last()
                }
            }.awaitAll()
        }
        assertEquals(listOf<RegionDownloadState>(RegionDownloadState.Done, RegionDownloadState.Done), results)
        assertEquals(1, sharedRequests.get())
        assertTrue(File(dir, "shared-tiles.tar").readBytes().contentEquals(sharedData))
        assertFalse(File(dir, "shared-tiles.tar.part").exists())
        assertFalse(File(dir, "shared-tiles.tar.part.meta").exists())
    }

    @Test
    fun twoPacksThatShareARoutingFileInstallItOnce() {
        val mapDirs = mapOf(RegionFileKind.MAP to File(dir, "maps"), RegionFileKind.ROUTING to File(dir, "routing"))
        mapDirs.values.forEach { it.mkdirs() }
        fun pack(id: String): RegionPack {
            val mapBytes = ByteArray(1000) { (it + id.length).toByte() }
            File(dir, "$id.src").writeBytes(mapBytes)
            return RegionPack(
                id, id,
                listOf(
                    RegionFile(RegionFileKind.ROUTING, "shared-tiles.tar", "/api/regions/files/shared/routing.tar", sharedData.size.toLong(), sha(sharedData)),
                ),
                source = RegionSource.HOME_ASSISTANT,
            )
        }
        val results = runBlocking {
            listOf("a", "b").map { id ->
                async(kotlinx.coroutines.Dispatchers.Default) {
                    RegionPackDownloader({ mapDirs.getValue(it) }, freeSpace = { Long.MAX_VALUE }, onChanged = {}, readTimeoutMs = 5_000)
                        .download(pack(id), base, headers).toList().last()
                }
            }.awaitAll()
        }
        assertEquals(listOf<PackDownloadState>(PackDownloadState.Done, PackDownloadState.Done), results)
        assertEquals(1, sharedRequests.get())
        assertTrue(File(mapDirs.getValue(RegionFileKind.ROUTING), "shared-tiles.tar").readBytes().contentEquals(sharedData))
    }

    @Test
    fun aFileInstalledByAnotherWriterIsVerifiedNotTrusted() {
        // A caller that planned the download while the file was missing finds a damaged file there now
        File(dir, "r.pmtiles").writeBytes(ByteArray(data.size) { 9 })
        val d = RegionDownloader(dir, freeSpace = { Long.MAX_VALUE }, onChanged = {}, readTimeoutMs = 5_000, headers = headers, verifyExisting = true)
        assertEquals(RegionDownloadState.Done, run(d).last())
        assertTrue(target().readBytes().contentEquals(data))
        assertEquals(1, seenRange.size)
    }

    @Test
    fun aGoodFileInstalledByAnotherWriterIsKept() {
        File(dir, "r.pmtiles").writeBytes(data)
        val d = RegionDownloader(dir, freeSpace = { Long.MAX_VALUE }, onChanged = {}, readTimeoutMs = 5_000, headers = headers, verifyExisting = true)
        assertEquals(RegionDownloadState.Done, run(d).last())
        assertTrue(seenRange.isEmpty())
    }

    @Test
    fun outdatedFileIsReplacedOnlyAfterVerification() {
        val old = ByteArray(1000) { 9 }
        target().writeBytes(old)
        // Without replace the existing file is kept (nothing to do)
        assertEquals(RegionDownloadState.Done, run().last())
        assertTrue(target().readBytes().contentEquals(old))
        assertTrue(seenAuth.isEmpty())
        // A damaged download leaves the old file untouched
        val bad = region().copy(sha256 = "0".repeat(64))
        assertEquals(RegionDownloadState.Failed(RegionDownloadError.HashMismatch), run(downloader(replace = true), bad).last())
        assertTrue(target().readBytes().contentEquals(old))
        // The good one replaces it
        assertEquals(RegionDownloadState.Done, run(downloader(replace = true)).last())
        assertTrue(target().readBytes().contentEquals(data))
    }

    @Test
    fun packDownloaderReplacesOnlyStaleKinds() {
        val mapDir = File(dir, "maps").also { it.mkdirs() }
        val placesDir = File(dir, "places").also { it.mkdirs() }
        File(mapDir, "r.pmtiles").writeBytes(ByteArray(10) { 3 })
        val placesBytes = ByteArray(10) { 4 }
        File(placesDir, "r-places.sqlite").writeBytes(placesBytes)
        val pack = RegionPack(
            "r", "R",
            listOf(
                RegionFile(RegionFileKind.MAP, "r.pmtiles", "/api/regions/files/r/map.pmtiles", data.size.toLong(), sha(data)),
                RegionFile(RegionFileKind.PLACES, "r-places.sqlite", "/api/regions/files/r/places.sqlite", 10, sha(placesBytes)),
            ),
            source = RegionSource.HOME_ASSISTANT,
        )
        val installed = CopyOnWriteArrayList<RegionFileKind>()
        val states = runBlocking {
            RegionPackDownloader({ if (it == RegionFileKind.MAP) mapDir else placesDir }, freeSpace = { Long.MAX_VALUE }, onChanged = {})
                .download(pack, base, headers, stale = setOf(RegionFileKind.MAP), onInstalled = { installed.add(it.kind) })
                .toList()
        }
        assertEquals(PackDownloadState.Done, states.last())
        assertEquals(listOf(RegionFileKind.MAP), installed.toList())
        assertTrue(File(mapDir, "r.pmtiles").readBytes().contentEquals(data))
        assertTrue(File(placesDir, "r-places.sqlite").readBytes().contentEquals(placesBytes))
        assertEquals(1, seenAuth.size)
    }

    // ---- resumable installs: the connection dies again and again (the car goes to sleep) ----

    private val flakyData = ByteArray(2_000_000) { (it * 31 + it / 7).toByte() }
    private val flakyRange = CopyOnWriteArrayList<String?>()

    // Honours Range, but cuts the connection after CUT bytes of every answer
    private fun handleFlaky(ex: HttpExchange) {
        try {
            val range = ex.requestHeaders.getFirst("Range")
            flakyRange.add(range)
            ex.responseHeaders.add("ETag", "\"f1\"")
            val start = range?.let { Regex("bytes=(\\d+)-").find(it)!!.groupValues[1].toInt() } ?: 0
            val cut = minOf(300_000, flakyData.size - start)
            if (start > 0) {
                ex.responseHeaders.add("Content-Range", "bytes $start-${flakyData.size - 1}/${flakyData.size}")
                ex.sendResponseHeaders(206, (flakyData.size - start).toLong())
            } else {
                ex.sendResponseHeaders(200, flakyData.size.toLong())
            }
            ex.responseBody.write(flakyData, start, cut)
            ex.responseBody.flush()
            // No clean end: the socket is closed with bytes missing
            ex.close()
        } catch (_: Exception) {
        }
    }

    private fun flakyRegion() = MapRegion(
        "f", "F", "f.pmtiles", flakyData.size.toLong(), sha(flakyData), "/api/regions/files/f/map.pmtiles",
    )

    @Test
    fun connectionKilledManyTimesStillFinishesWithTheRightSha() {
        server.createContext("/api/regions/files/f/map.pmtiles") { ex -> handleFlaky(ex) }
        var interruptions = 0
        var last: RegionDownloadState? = null
        while (interruptions < 30) {
            last = run(downloader(), flakyRegion()).last()
            if (last == RegionDownloadState.Done) break
            assertEquals(RegionDownloadState.Failed(RegionDownloadError.Network), last)
            interruptions++
        }
        assertEquals(RegionDownloadState.Done, last)
        assertTrue("killed at least 5 times", interruptions >= 5)
        assertTrue(File(dir, "f.pmtiles").readBytes().contentEquals(flakyData))
        assertFalse(File(dir, "f.pmtiles.part").exists())
        assertFalse(File(dir, "f.pmtiles.part.meta").exists())
        // Every request after the first continued where the partial file ended (strictly growing offsets)
        val offsets = flakyRange.drop(1).map { it!!.removePrefix("bytes=").removeSuffix("-").toInt() }
        assertEquals(offsets.sorted().distinct(), offsets)
        assertEquals(null, flakyRange.first())
    }

    @Test
    fun bytesBehindTheSyncedLengthAreCutOffAndFetchedAgain() {
        // A power cut left garbage behind the last synced byte: the resume continues at the synced length
        part().writeBytes(data.copyOfRange(0, 80_000) + ByteArray(20_000) { 7 })
        metaFile().writeText(PartMeta(sha(data), data.size.toLong(), "\"v1\"", null, 80_000).encode())
        val states = run()
        assertEquals(RegionDownloadState.Done, states.last())
        assertEquals(listOf<String?>("bytes=80000-"), seenRange.toList())
        assertTrue(target().readBytes().contentEquals(data))
    }
}
