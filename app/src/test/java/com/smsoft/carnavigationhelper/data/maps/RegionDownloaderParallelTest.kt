package com.smsoft.carnavigationhelper.data.maps

import com.smsoft.carnavigationhelper.data.transfer.FakeServer
import com.smsoft.carnavigationhelper.data.transfer.PartFiles
import com.smsoft.carnavigationhelper.data.transfer.TransferConfig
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
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.net.InetSocketAddress
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

// The region downloader on the transfer engine for files that come as parallel ranges (a small threshold stands in for the
// 32 MiB of production)
class RegionDownloaderParallelTest {
    private lateinit var dir: File
    private lateinit var server: FakeServer
    private val mib = 1024 * 1024
    private val data = FakeServer.randomBytes(10 * mib)

    private val config = TransferConfig(
        kMax = 4, startStreams = 4, windowMs = 200, parallelMinBytes = mib.toLong(), segmentMinBytes = mib.toLong(),
        segmentMaxBytes = 2L * mib, stealMinBytes = 512L * 1024, backoffMs = 20, readTimeoutMs = 4_000,
        syncEveryBytes = 2L * mib, syncEveryMs = 200, writeLingerMs = 5,
    )

    private fun region(content: ByteArray = data) = MapRegion(
        id = "r", name = "R", fileName = "r.pmtiles", sizeBytes = content.size.toLong(), sha256 = FakeServer.sha(content), urlPath = "f",
    )

    private fun downloader() = RegionDownloader(
        dir, freeSpace = { Long.MAX_VALUE }, onChanged = {}, readTimeoutMs = 4_000, transferConfig = config,
    )

    private fun part() = File(dir, "r.pmtiles.part")
    private fun meta() = File(dir, "r.pmtiles.part.meta")
    private fun target() = File(dir, "r.pmtiles")

    @Before
    fun setUp() {
        dir = Files.createTempDirectory("regions-par").toFile()
        server = FakeServer(data)
    }

    @After
    fun tearDown() {
        server.stop()
        dir.deleteRecursively()
    }

    @Test
    fun aBigFileComesAsParallelRangesAndIsInstalledWithoutASecondHashPass() {
        server.chunkSleepMs = 2
        val states = runBlocking { downloader().download(region(), server.base).toList() }
        assertEquals(RegionDownloadState.Done, states.last())
        assertTrue(target().readBytes().contentEquals(data))
        assertFalse(part().exists())
        assertFalse(meta().exists())
        assertTrue("several streams: ${server.maxConcurrent.get()}", server.maxConcurrent.get() >= 2)
        assertTrue(states.any { it is RegionDownloadState.Progress && it.bytesDone == data.size.toLong() })
    }

    @Test
    fun noRangeAddOnGetsTheSingleStreamAndTheSameResult() {
        server.ranges = false
        val states = runBlocking { downloader().download(region(), server.base).toList() }
        assertEquals(RegionDownloadState.Done, states.last())
        assertTrue(target().readBytes().contentEquals(data))
        assertEquals(1, server.requests.size)
    }

    @Test
    fun aWrongHashAfterParallelRangesIsRejectedAndNothingIsInstalled() {
        val bad = region().copy(sha256 = "0".repeat(64))
        val states = runBlocking { downloader().download(bad, server.base).toList() }
        assertEquals(RegionDownloadState.Failed(RegionDownloadError.HashMismatch), states.last())
        assertFalse(target().exists())
        assertFalse(part().exists())
    }

    @Test
    fun cancelKeepsTheWrittenRangesAndTheNextDownloadContinuesThem() {
        server.chunkSleepMs = 3
        val seen = CompletableDeferred<Unit>()
        runBlocking {
            val job: Job = launch {
                downloader().download(region(), server.base).collect {
                    if (it is RegionDownloadState.Progress && it.bytesDone >= 4L * mib) seen.complete(Unit)
                }
            }
            withTimeout(15_000) { seen.await() }
            job.cancel()
            withTimeout(5_000) { job.join() }
        }
        RegionDownloader.awaitTransferStopped(part(), 15_000)
        val saved = PartFiles.loadMeta(meta())!!
        assertTrue("ranges were saved", saved.ranges!!.total() >= 1)
        // The preallocated part is as long as the file, but the bytes really there come from the ranges
        assertEquals(data.size.toLong(), part().length())
        assertEquals(saved.ranges!!.total(), RegionStore.partBytes(dir, "r.pmtiles", data.size.toLong()))
        assertTrue(RegionStore.partBytes(dir, "r.pmtiles", data.size.toLong()) < data.size)

        server.requests.clear()
        server.chunkSleepMs = 0
        val states = runBlocking { downloader().download(region(), server.base).toList() }
        assertEquals(RegionDownloadState.Done, states.last())
        assertTrue(target().readBytes().contentEquals(data))
        // The ranges that were written are not fetched again
        val starts = server.requests.map { it.substringAfter("bytes=").substringBefore('-').toLong() }
        for (r in saved.ranges!!.ranges()) assertTrue("range $r fetched again", starts.none { it in r })
    }

    @Test
    fun theChangedFileMidTransferRestartsFromZeroOnOneStream() {
        server.etagChangesAfter = 3
        server.chunkSleepMs = 2
        val states = runBlocking { downloader().download(region(), server.base).toList() }
        assertEquals(RegionDownloadState.Done, states.last())
        assertTrue(target().readBytes().contentEquals(data))
    }

    @Test
    fun theSpaceCheckCountsOnlyTheRangesReallyThere() {
        // A preallocated part is as long as the whole file: only its meta file says what is in it
        part().writeBytes(ByteArray(data.size))
        meta().writeText(
            com.smsoft.carnavigationhelper.data.transfer.RangeMeta(
                FakeServer.sha(data), data.size.toLong(), "\"v1\"", null,
                com.smsoft.carnavigationhelper.data.transfer.RangeMap().also { it.add(0, 2L * mib) },
            ).encode()
        )
        assertEquals(2L * mib, RegionStore.partBytes(dir, "r.pmtiles", data.size.toLong()))
        // Without ranges (an older build) the length counts as before
        meta().writeText(PartMeta(FakeServer.sha(data), data.size.toLong(), synced = 5L).encode())
        assertEquals(data.size.toLong(), RegionStore.partBytes(dir, "r.pmtiles", data.size.toLong()))
        // A part longer than the file is nothing
        part().writeBytes(ByteArray(data.size + 1))
        assertEquals(0L, RegionStore.partBytes(dir, "r.pmtiles", data.size.toLong()))
    }

    @Test
    fun aFullLengthPartWithoutAMetaFileCountsAsNothingAndIsStartedFromZero() {
        // The sparse part of a parallel transfer killed before its first meta file (L3)
        part().writeBytes(ByteArray(data.size))
        assertEquals(0L, RegionStore.partBytes(dir, "r.pmtiles", data.size.toLong()))
        val states = runBlocking { downloader().download(region(), server.base).toList() }
        assertEquals(RegionDownloadState.Done, states.last())
        assertTrue(target().readBytes().contentEquals(data))
        // No byte of the zeros was trusted: nothing was asked for from the middle of the file first
        assertTrue(server.requests.first().startsWith("bytes=0-"))
    }

    // ---- a pack with its files at the same time ----

    private lateinit var packServer: HttpServer
    private val packFiles = mapOf(
        "/m.pmtiles" to FakeServer.randomBytes(3 * mib),
        "/t.tar" to FakeServer.randomBytes(1 * mib),
        "/p.sqlite" to FakeServer.randomBytes(200_000),
    )
    private val active = AtomicInteger()
    private val maxActive = AtomicInteger()
    private val packPaths = CopyOnWriteArrayList<String>()

    private fun startPackServer(fail: String? = null) {
        packServer = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        packServer.executor = Executors.newFixedThreadPool(8) { r -> Thread(r).also { it.isDaemon = true } }
        packServer.createContext("/") { ex -> handlePack(ex, fail) }
        packServer.start()
    }

    private fun handlePack(ex: HttpExchange, fail: String?) {
        val now = active.incrementAndGet()
        maxActive.accumulateAndGet(now) { a, b -> maxOf(a, b) }
        try {
            packPaths.add(ex.requestURI.path)
            val content = packFiles[ex.requestURI.path]
            if (content == null || ex.requestURI.path == fail) {
                ex.sendResponseHeaders(if (content == null) 404 else 500, -1)
                return
            }
            val range = ex.requestHeaders.getFirst("Range")
            val start = range?.let { Regex("bytes=(\\d+)-").find(it)!!.groupValues[1].toInt() } ?: 0
            if (start > 0) {
                ex.responseHeaders.add("Content-Range", "bytes $start-${content.size - 1}/${content.size}")
                ex.sendResponseHeaders(206, (content.size - start).toLong())
            } else {
                ex.sendResponseHeaders(200, content.size.toLong())
            }
            ex.responseBody.use { out ->
                var at = start
                while (at < content.size) {
                    val n = minOf(32 * 1024, content.size - at)
                    out.write(content, at, n)
                    out.flush()
                    at += n
                    Thread.sleep(2)
                }
            }
        } catch (_: Exception) {
        } finally {
            active.decrementAndGet()
            ex.close()
        }
    }

    private fun pack(): RegionPack = RegionPack(
        "r", "R",
        listOf(
            RegionFile(RegionFileKind.MAP, "m.pmtiles", "m.pmtiles", packFiles.getValue("/m.pmtiles").size.toLong(), FakeServer.sha(packFiles.getValue("/m.pmtiles"))),
            RegionFile(RegionFileKind.ROUTING, "t.tar", "t.tar", packFiles.getValue("/t.tar").size.toLong(), FakeServer.sha(packFiles.getValue("/t.tar"))),
            RegionFile(RegionFileKind.PLACES, "p.sqlite", "p.sqlite", packFiles.getValue("/p.sqlite").size.toLong(), FakeServer.sha(packFiles.getValue("/p.sqlite"))),
        )
    )

    private val dirs: KindDirs get() = { File(dir, it.dirName).also { d -> d.mkdirs() } }

    @Test
    fun theFilesOfAPackRunAtTheSameTimeAndAllGetInstalled() {
        startPackServer()
        try {
            val installed = CopyOnWriteArrayList<RegionFileKind>()
            val states = runBlocking {
                RegionPackDownloader(dirs, freeSpace = { Long.MAX_VALUE }, onChanged = {}, readTimeoutMs = 4_000, concurrentFiles = 3, transferConfig = config)
                    .download(pack(), "http://127.0.0.1:${packServer.address.port}", onInstalled = { installed += it.kind }).toList()
            }
            assertEquals(PackDownloadState.Done, states.last())
            assertEquals(RegionFileKind.entries.toSet(), installed.toSet())
            assertEquals(3, installed.size)
            for ((path, bytes) in packFiles) {
                val kind = when (path) {
                    "/m.pmtiles" -> RegionFileKind.MAP
                    "/t.tar" -> RegionFileKind.ROUTING
                    else -> RegionFileKind.PLACES
                }
                assertTrue(File(dirs(kind), path.removePrefix("/")).readBytes().contentEquals(bytes))
            }
            val progress = states.filterIsInstance<PackDownloadState.Progress>()
            assertEquals(pack().totalBytes, progress.maxOf { it.bytesDone })
            assertTrue("files overlapped: ${maxActive.get()}", maxActive.get() >= 2)
        } finally {
            packServer.stop(0)
        }
    }

    @Test
    fun oneFailingFileStopsThePackAndTheInstalledOnesStay() {
        startPackServer(fail = "/t.tar")
        try {
            val states = runBlocking {
                RegionPackDownloader(dirs, freeSpace = { Long.MAX_VALUE }, onChanged = {}, readTimeoutMs = 4_000, concurrentFiles = 3, transferConfig = config)
                    .download(pack(), "http://127.0.0.1:${packServer.address.port}").toList()
            }
            val last = states.last() as PackDownloadState.Failed
            assertEquals(RegionFileKind.ROUTING, last.kind)
            assertEquals(RegionDownloadError.Http(500), last.error)
            assertFalse(File(dirs(RegionFileKind.ROUTING), "t.tar").exists())
        } finally {
            packServer.stop(0)
        }
    }

    @Test
    fun withTheDefaultTheFilesStillGoOneAfterTheOther() {
        startPackServer()
        try {
            val states = runBlocking {
                RegionPackDownloader(dirs, freeSpace = { Long.MAX_VALUE }, onChanged = {}, readTimeoutMs = 4_000, transferConfig = config.copy(parallelMinBytes = 1L shl 30))
                    .download(pack(), "http://127.0.0.1:${packServer.address.port}").toList()
            }
            assertEquals(PackDownloadState.Done, states.last())
            assertEquals(1, maxActive.get())
        } finally {
            packServer.stop(0)
        }
    }

    @Test
    fun aCompressedFileComesAsParallelRangesOfTheGzip() {
        // about 6 MiB that gzip to about half: the gzip is above the parallel threshold
        val random = java.util.Random(5)
        val plain = ByteArray(6 * mib) { (random.nextInt(16) + 'a'.code).toByte() }
        val out = java.io.ByteArrayOutputStream()
        java.util.zip.GZIPOutputStream(out).use { it.write(plain) }
        val gz = out.toByteArray()
        assertTrue(gz.size > mib && gz.size < plain.size)
        server.data = gz
        server.chunkSleepMs = 1
        val unit = region(plain).copy(urlPath = "plain-not-served", transfer = RegionTransfer("gzip", "f", gz.size.toLong(), FakeServer.sha(gz)))
        val states = runBlocking { downloader().download(unit, server.base).toList() }
        assertEquals(RegionDownloadState.Done, states.last())
        assertTrue(target().readBytes().contentEquals(plain))
        assertTrue("several streams: ${server.maxConcurrent.get()}", server.maxConcurrent.get() >= 2)
        assertEquals(listOf("r.pmtiles"), dir.list()!!.toList())
        // progress is in installed bytes
        assertTrue(states.all { it !is RegionDownloadState.Progress || (it.totalBytes == plain.size.toLong() && it.bytesDone <= plain.size) })
    }
}
