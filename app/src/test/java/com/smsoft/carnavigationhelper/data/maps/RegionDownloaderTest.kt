package com.smsoft.carnavigationhelper.data.maps

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.InetSocketAddress
import java.nio.file.Files
import java.security.MessageDigest
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.zip.GZIPOutputStream

class RegionDownloaderTest {
    private lateinit var dir: File
    private lateinit var server: HttpServer
    private val data = ByteArray(300_000) { (it * 31 + it / 7).toByte() }
    private val requests = AtomicInteger()
    private val rangeHeaders = CopyOnWriteArrayList<String?>()
    private var changes = 0

    // How the test server answers /r.pmtiles
    @Volatile
    private var honourRange = true

    @Volatile
    private var body: ByteArray = data

    // The compressed copy of data, served at /r.pmtiles.gz
    private val gzData = gzip(data)

    @Volatile
    private var gzBody: ByteArray = gzData
    private val paths = CopyOnWriteArrayList<String>()

    @Volatile
    private var stall: CountDownLatch? = null

    private val serverUrl get() = "http://127.0.0.1:${server.address.port}"

    private fun sha(bytes: ByteArray) =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    private fun gzip(bytes: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        GZIPOutputStream(out).use { it.write(bytes) }
        return out.toByteArray()
    }

    private fun region(content: ByteArray = data, sha: String = sha(content)) = MapRegion(
        id = "r", name = "R", fileName = "r.pmtiles", sizeBytes = content.size.toLong(), sha256 = sha, urlPath = "r.pmtiles"
    )

    private fun downloader(free: Long = Long.MAX_VALUE) =
        RegionDownloader(dir, freeSpace = { free }, onChanged = { changes++ }, readTimeoutMs = 5_000)

    private fun part() = File(dir, "r.pmtiles.part")

    // A partial file is only continued when its meta file ties it to the catalogue entry
    private fun writeMeta(r: MapRegion = region(), etag: String? = null) =
        File(dir, "r.pmtiles.part.meta").writeText(PartMeta(r.sha256, r.sizeBytes, etag).encode())
    private fun target() = File(dir, "r.pmtiles")

    @Before
    fun setUp() {
        dir = Files.createTempDirectory("regions").toFile()
        server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/r.pmtiles") { ex -> handle(ex, body) }
        server.createContext("/r.pmtiles.gz") { ex -> handle(ex, gzBody) }
        server.start()
    }

    @After
    fun tearDown() {
        stall?.countDown()
        server.stop(0)
        dir.deleteRecursively()
    }

    private fun handle(ex: HttpExchange, content: ByteArray) {
        try {
            requests.incrementAndGet()
            paths.add(ex.requestURI.path)
            val range = ex.requestHeaders.getFirst("Range")
            rangeHeaders.add(range)
            val start = if (honourRange && range != null) {
                Regex("bytes=(\\d+)-").find(range)!!.groupValues[1].toInt()
            } else 0
            if (start >= content.size) {
                ex.sendResponseHeaders(416, -1)
                return
            }
            if (start > 0) {
                ex.responseHeaders.add("Content-Range", "bytes $start-${content.size - 1}/${content.size}")
                ex.sendResponseHeaders(206, (content.size - start).toLong())
            } else {
                ex.sendResponseHeaders(200, content.size.toLong())
            }
            val out = ex.responseBody
            val latch = stall
            if (latch != null) {
                // Sends a first piece, then waits (a download that hangs)
                out.write(content, start, 100_000)
                out.flush()
                latch.await(20, TimeUnit.SECONDS)
            } else {
                out.write(content, start, content.size - start)
            }
            out.close()
        } catch (_: Exception) {
            // The client went away
        } finally {
            ex.close()
        }
    }

    private fun run(
        region: MapRegion = region(),
        free: Long = Long.MAX_VALUE,
        url: String = serverUrl,
    ): List<RegionDownloadState> = runBlocking { downloader(free).download(region, url).toList() }

    @Test
    fun downloadsVerifiesAndInstalls() {
        val states = run()
        assertEquals(RegionDownloadState.Done, states.last())
        assertTrue(states.contains(RegionDownloadState.Verifying))
        assertTrue(states.any { it is RegionDownloadState.Progress && it.bytesDone == data.size.toLong() })
        assertTrue(target().readBytes().contentEquals(data))
        assertFalse(part().exists())
        assertEquals(1, changes)
        assertEquals(listOf<String?>(null), rangeHeaders.toList())
    }

    @Test
    fun bumpsStoreVersionByDefault() {
        val before = RegionStore.version.value
        runBlocking { RegionDownloader(dir, freeSpace = { Long.MAX_VALUE }).download(region(), serverUrl).toList() }
        assertEquals(before + 1, RegionStore.version.value)
    }

    @Test
    fun resumesWithRangeHeader() {
        part().writeBytes(data.copyOfRange(0, 120_000))
        writeMeta()
        val states = run()
        assertEquals(RegionDownloadState.Done, states.last())
        assertEquals(listOf<String?>("bytes=120000-"), rangeHeaders.toList())
        assertTrue(target().readBytes().contentEquals(data))
        assertFalse(part().exists())
    }

    @Test
    fun serverIgnoringRangeRestartsFromZero() {
        honourRange = false
        // A wrong partial file must not stay in the result
        part().writeBytes(ByteArray(50_000) { 9 })
        writeMeta()
        val states = run()
        assertEquals(RegionDownloadState.Done, states.last())
        assertEquals(listOf<String?>("bytes=50000-"), rangeHeaders.toList())
        assertTrue(target().readBytes().contentEquals(data))
    }

    @Test
    fun completePartIsVerifiedWithoutNetwork() {
        part().writeBytes(data)
        writeMeta()
        val states = run()
        assertEquals(RegionDownloadState.Done, states.last())
        assertEquals(0, requests.get())
        assertTrue(target().isFile)
    }

    @Test
    fun partLargerThanTheFileStartsOver() {
        part().writeBytes(ByteArray(data.size + 10))
        val states = run()
        assertEquals(RegionDownloadState.Done, states.last())
        assertEquals(listOf<String?>(null), rangeHeaders.toList())
    }

    @Test
    fun corruptedDownloadIsDeletedAndReported() {
        val corrupted = data.copyOf().also { it[1000] = (it[1000] + 1).toByte() }
        body = corrupted
        val states = run()
        assertEquals(RegionDownloadState.Failed(RegionDownloadError.HashMismatch), states.last())
        assertFalse(part().exists())
        assertFalse(target().exists())
        assertEquals(0, changes)
    }

    @Test
    fun tooLargeDownloadIsDeletedAndReported() {
        body = data + ByteArray(1000)
        val states = run()
        assertEquals(RegionDownloadState.Failed(RegionDownloadError.SizeMismatch), states.last())
        assertFalse(part().exists())
        assertFalse(target().exists())
    }

    @Test
    fun shortDownloadKeepsPartForResume() {
        body = data.copyOf(200_000)
        // The server promises the size of its own (shorter) file, the catalogue wants more
        val states = run()
        assertEquals(RegionDownloadState.Failed(RegionDownloadError.Network), states.last())
        assertTrue(part().isFile)
        assertEquals(200_000L, part().length())
        assertFalse(target().exists())
        // The next run continues behind the 200000 bytes
        body = data
        val again = run()
        assertEquals(RegionDownloadState.Done, again.last())
        assertEquals("bytes=200000-", rangeHeaders.last())
        assertTrue(target().readBytes().contentEquals(data))
    }

    @Test
    fun checksOnlyTheHashWhenSizeIsRight() {
        val states = run(region(sha = "0".repeat(64)))
        assertEquals(RegionDownloadState.Failed(RegionDownloadError.HashMismatch), states.last())
    }

    @Test
    fun shaComparisonIgnoresCase() {
        val states = run(region(sha = sha(data).uppercase()))
        assertEquals(RegionDownloadState.Done, states.last())
    }

    @Test
    fun notEnoughSpaceStopsBeforeAnyRequest() {
        val needed = RegionDownloader.neededSpace(data.size.toLong(), 0)
        val states = run(free = needed - 1)
        assertEquals(listOf<RegionDownloadState>(RegionDownloadState.Failed(RegionDownloadError.NotEnoughSpace(needed))), states)
        assertEquals(0, requests.get())
        assertFalse(part().exists())
    }

    @Test
    fun exactlyEnoughSpaceIsAccepted() {
        val needed = RegionDownloader.neededSpace(data.size.toLong(), 0)
        assertEquals(RegionDownloadState.Done, run(free = needed).last())
    }

    @Test
    fun spaceRuleCountsReserveAndExistingPart() {
        val mb = 1024L * 1024
        assertEquals(50 * mb, RegionDownloader.RESERVE_BYTES)
        assertEquals(100 * mb + 50 * mb, RegionDownloader.neededSpace(100 * mb, 0))
        assertEquals(40 * mb + 50 * mb, RegionDownloader.neededSpace(100 * mb, 60 * mb))
        assertTrue(RegionDownloader.hasEnoughSpace(100 * mb, 0, 150 * mb))
        assertFalse(RegionDownloader.hasEnoughSpace(100 * mb, 0, 150 * mb - 1))
        assertTrue(RegionDownloader.hasEnoughSpace(100 * mb, 60 * mb, 90 * mb))
    }

    @Test
    fun httpErrorIsReported() {
        val states = run(url = serverUrl + "/missing")
        assertEquals(RegionDownloadState.Failed(RegionDownloadError.Http(404)), states.last())
        assertFalse(target().exists())
    }

    @Test
    fun invalidServerAddressIsReported() {
        assertEquals(
            RegionDownloadState.Failed(RegionDownloadError.InvalidServerUrl),
            run(url = "ftp://host").last()
        )
        assertEquals(
            RegionDownloadState.Failed(RegionDownloadError.InvalidServerUrl),
            run(url = "").last()
        )
    }

    @Test
    fun unreachableServerIsANetworkError() {
        val dead = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val port = dead.address.port
        dead.stop(0)
        val states = run(url = "http://127.0.0.1:$port")
        assertEquals(RegionDownloadState.Failed(RegionDownloadError.Network), states.last())
    }

    @Test
    fun cancelKeepsPartAndInstallsNothing() {
        stall = CountDownLatch(1)
        val progressSeen = CompletableDeferred<Unit>()
        runBlocking {
            val job: Job = launch {
                downloader().download(region(), serverUrl).collect {
                    if (it is RegionDownloadState.Progress && it.bytesDone >= 100_000) progressSeen.complete(Unit)
                }
            }
            withTimeout(10_000) { progressSeen.await() }
            job.cancel()
            // The blocked read must end at once, not after the server gives up
            withTimeout(5_000) { job.join() }
            assertTrue(job.isCancelled)
        }
        assertTrue(part().isFile)
        assertEquals(100_000L, part().length())
        assertFalse(target().exists())
        assertEquals(0, changes)
        stall?.countDown()
        stall = null

        // And the next download continues from the partial file
        val states = run()
        assertEquals(RegionDownloadState.Done, states.last())
        assertEquals("bytes=100000-", rangeHeaders.last())
        assertNotNull(target())
        assertTrue(target().readBytes().contentEquals(data))
    }

    @Test
    fun contentRangeStartIsParsed() {
        assertEquals(100L, RegionDownloader.contentRangeStart("bytes 100-999/1000"))
        assertEquals(null, RegionDownloader.contentRangeStart(null))
        assertEquals(null, RegionDownloader.contentRangeStart("items 1-2"))
    }

    // Compressed transfers: r.pmtiles.gz is downloaded, checked, unpacked, checked and installed as r.pmtiles

    private fun compressed(
        gz: ByteArray = gzData,
        gzSha: String = sha(gz),
        plainSha: String = sha(data),
        encoding: String = "gzip",
    ) = region(sha = plainSha).copy(transfer = RegionTransfer(encoding, "r.pmtiles.gz", gz.size.toLong(), gzSha))

    private fun temps() = dir.list().orEmpty().filter { it != "r.pmtiles" }

    @Test
    fun aCompressedFileIsDownloadedAsGzipAndInstalledPlain() {
        assertTrue(gzData.size < data.size)
        val states = run(compressed())
        assertEquals(RegionDownloadState.Done, states.last())
        assertEquals(listOf("/r.pmtiles.gz"), paths.toList())
        assertTrue(target().readBytes().contentEquals(data))
        assertEquals(emptyList<String>(), temps())
        assertEquals(1, changes)
        // progress in installed bytes, ending at the installed size
        val progress = states.filterIsInstance<RegionDownloadState.Progress>()
        assertTrue(progress.all { it.totalBytes == data.size.toLong() && it.bytesDone <= data.size })
        assertEquals(data.size.toLong(), progress.maxOf { it.bytesDone })
        assertTrue(states.contains(RegionDownloadState.Verifying))
    }

    @Test
    fun aWrongGzipHashFallsBackToThePlainFile() {
        // the gzip never matches its hash: it is not unpacked, the plain file (checked against its own hash) is fetched
        val states = run(compressed(gzSha = "0".repeat(64)))
        assertEquals(RegionDownloadState.Done, states.last())
        assertEquals("/r.pmtiles.gz", paths.first())
        assertEquals("/r.pmtiles", paths.last())
        assertTrue(target().readBytes().contentEquals(data))
        assertEquals(emptyList<String>(), temps())
        assertEquals(1, changes)
    }

    @Test
    fun aGzipThatDoesNotUnpackToThePlainFileIsDropped() {
        // the server's pair does not fit: the gzip is right, the plain hash is another
        val states = run(compressed(plainSha = "0".repeat(64)))
        assertEquals(RegionDownloadState.Failed(RegionDownloadError.HashMismatch), states.last())
        assertFalse(target().exists())
        assertEquals(emptyList<String>(), temps())
        // a gzip of other bytes of the same size is not installed either: the plain file is fetched instead
        val other = gzip(ByteArray(data.size) { 1 })
        gzBody = other
        paths.clear()
        val again = run(compressed(gz = other))
        assertEquals(RegionDownloadState.Done, again.last())
        assertEquals("/r.pmtiles", paths.last())
        assertTrue(target().readBytes().contentEquals(data))
        assertEquals(emptyList<String>(), temps())
    }

    @Test
    fun anInterruptedGzipDownloadResumesWithARange() {
        gzBody = gzData.copyOf(gzData.size / 2)
        val first = run(compressed())
        assertEquals(RegionDownloadState.Failed(RegionDownloadError.Network), first.last())
        assertEquals((gzData.size / 2).toLong(), File(dir, "r.pmtiles.gz.part").length())
        assertFalse(File(dir, "r.pmtiles.part").exists())
        gzBody = gzData
        val states = run(compressed())
        assertEquals(RegionDownloadState.Done, states.last())
        assertEquals("bytes=${gzData.size / 2}-", rangeHeaders.last())
        assertEquals("/r.pmtiles.gz", paths.last())
        assertTrue(target().readBytes().contentEquals(data))
        assertEquals(emptyList<String>(), temps())
    }

    @Test
    fun aCompleteGzipPartIsUnpackedWithoutNetwork() {
        // a run that was cancelled while it unpacked: the verified gzip is kept, an unpacked leftover is not used
        File(dir, "r.pmtiles.gz.part").writeBytes(gzData)
        File(dir, "r.pmtiles.gz.part.meta").writeText(PartMeta(sha(gzData), gzData.size.toLong()).encode())
        File(dir, "r.pmtiles.unpack").writeBytes(ByteArray(10))
        val states = run(compressed())
        assertEquals(RegionDownloadState.Done, states.last())
        assertEquals(0, requests.get())
        assertTrue(target().readBytes().contentEquals(data))
        assertEquals(emptyList<String>(), temps())
    }

    @Test
    fun anUnknownEncodingOrABiggerCopyFetchesThePlainFile() {
        assertEquals(RegionDownloadState.Done, run(compressed(encoding = "zstd")).last())
        assertEquals(listOf("/r.pmtiles"), paths.toList())
        target().delete()
        paths.clear()
        val bigger = region().copy(transfer = RegionTransfer("gzip", "r.pmtiles.gz", data.size.toLong(), sha(gzData)))
        assertEquals(RegionDownloadState.Done, run(bigger).last())
        assertEquals(listOf("/r.pmtiles"), paths.toList())
    }

    @Test
    fun aPlainDownloadUnderWayIsFinishedPlain() {
        part().writeBytes(data.copyOfRange(0, 120_000))
        writeMeta()
        val states = run(compressed())
        assertEquals(RegionDownloadState.Done, states.last())
        assertEquals(listOf("/r.pmtiles"), paths.toList())
        assertEquals(listOf<String?>("bytes=120000-"), rangeHeaders.toList())
        assertTrue(target().readBytes().contentEquals(data))
    }

    @Test
    fun theSpaceCheckOfACompressedDownloadCountsTheUnpackedFile() {
        val needed = RegionDownloader.neededSpaceCompressed(gzData.size.toLong(), 0, data.size.toLong())
        val plainNeeded = data.size.toLong() + RegionDownloader.RESERVE_BYTES
        // too little for gzip + unpacked file, but enough for the plain file: plain is downloaded
        assertEquals(RegionDownloadState.Done, run(compressed(), free = needed - 1).last())
        assertEquals(listOf("/r.pmtiles"), paths.toList())
        target().delete()
        paths.clear()
        // too little for either: the compressed need is reported, nothing is fetched
        val states = run(compressed(), free = plainNeeded - 1)
        assertEquals(listOf<RegionDownloadState>(RegionDownloadState.Failed(RegionDownloadError.NotEnoughSpace(needed))), states)
        assertTrue(paths.isEmpty())
        // enough for both: the gzip is used
        assertEquals(RegionDownloadState.Done, run(compressed(), free = needed).last())
        assertEquals(listOf("/r.pmtiles.gz"), paths.toList())
    }

    @Test
    fun deletePartRemovesTheTempFilesOfBothVariants() {
        val names = listOf(
            "r.pmtiles.part", "r.pmtiles.part.meta", "r.pmtiles.part.meta.tmp", "r.pmtiles.part.etag",
            "r.pmtiles.gz.part", "r.pmtiles.gz.part.meta", "r.pmtiles.gz.part.meta.tmp", "r.pmtiles.gz.part.etag",
            "r.pmtiles.unpack",
        )
        for (name in names) File(dir, name).writeText("x")
        target().writeText("installed")
        RegionStore.deletePart(dir, "r.pmtiles")
        assertEquals(listOf("r.pmtiles"), dir.list()!!.toList())
    }
}
