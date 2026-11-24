package com.smsoft.carnavigationhelper.data.transfer

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicBoolean

class ParallelRangeDownloaderTest {
    private lateinit var dir: File
    private lateinit var server: FakeServer
    private val mib = 1024 * 1024
    private val data = FakeServer.randomBytes(16 * mib)

    private val config = TransferConfig(
        kMax = 4, startStreams = 4, windowMs = 200, parallelMinBytes = mib.toLong(), segmentMinBytes = mib.toLong(),
        segmentMaxBytes = 2L * mib, stealMinBytes = 512L * 1024, backoffMs = 20, readTimeoutMs = 4_000,
        syncEveryBytes = 2L * mib, syncEveryMs = 200, writeLingerMs = 5,
    )

    private fun part() = File(dir, "f.part")
    private fun meta() = File(dir, "f.part.meta")

    @Before
    fun setUp() {
        dir = Files.createTempDirectory("transfer").toFile()
        server = FakeServer(data)
    }

    @After
    fun tearDown() {
        server.stop()
        dir.deleteRecursively()
    }

    private fun job(
        size: Int = data.size,
        initial: RangeMap = RangeMap(),
        ifRange: String? = null,
        expectedSha: String? = null,
        onProgress: (Long) -> Unit = {},
    ) = RangeJob(server.url, size.toLong(), part(), meta(), "identity", initial, ifRange, expectedSha, onProgress)

    private fun downloader(cfg: TransferConfig = config, parallel: Boolean = true) =
        ParallelRangeDownloader(TransferHttp(readTimeoutMs = cfg.readTimeoutMs), cfg, allowParallel = parallel)

    private fun run(job: RangeJob = job(), cancel: TransferCancel = TransferCancel(), d: ParallelRangeDownloader = downloader()) =
        d.download(job, cancel)

    @Test
    fun parallelRangesAssembleTheSameBytesAndTheHashIsReadyWithoutASecondPass() {
        server.chunkSleepMs = 2
        val result = run() as RangeResult.Ok
        assertTrue(result.parallel)
        assertEquals(FakeServer.sha(data), result.sha256)
        assertTrue(part().readBytes().contentEquals(data))
        assertTrue("several streams ran at once: ${server.maxConcurrent.get()}", server.maxConcurrent.get() >= 2)
        assertTrue(server.requests.all { it.startsWith("bytes=") })
        assertTrue(server.requests.all { it.endsWith("|\"v1\"") || it.endsWith("|-") })
        val saved = PartFiles.loadMeta(meta())!!
        assertTrue(saved.ranges!!.isComplete(data.size.toLong()))
        assertEquals("\"v1\"", saved.etag)
    }

    @Test
    fun noByteIsWrittenBeyondTheSize() {
        run()
        assertEquals(data.size.toLong(), part().length())
    }

    @Test
    fun serverMaxStreamsLimitsTheStreams() {
        server.maxStreams = 2
        server.chunkSleepMs = 2
        val result = run() as RangeResult.Ok
        assertTrue(result.parallel)
        assertTrue("at most 2 at once: ${server.maxConcurrent.get()}", server.maxConcurrent.get() <= 2)
        assertTrue(part().readBytes().contentEquals(data))
    }

    @Test
    fun anOlderAddOnWithoutMaxStreamsHeaderGetsTheLegacyLimit() {
        server.maxStreams = null
        server.chunkSleepMs = 2
        val result = run() as RangeResult.Ok
        assertTrue(result.parallel)
        assertTrue("legacy limit 2: ${server.maxConcurrent.get()}", server.maxConcurrent.get() <= config.legacyMaxStreams)
        assertTrue(part().readBytes().contentEquals(data))
    }

    @Test
    fun serverWithoutRangeSupportFallsBackToTheSingleStream() {
        server.ranges = false
        val result = run() as RangeResult.Ok
        assertFalse(result.parallel)
        assertEquals(FakeServer.sha(data), result.sha256)
        assertTrue(part().readBytes().contentEquals(data))
        assertEquals(1, server.requests.size)
    }

    @Test
    fun withoutAValidatorTheTransferStaysOnOneStream() {
        server.etag = null
        server.chunkSleepMs = 1
        val result = run() as RangeResult.Ok
        assertFalse(result.parallel)
        assertEquals(1, server.maxConcurrent.get())
        assertTrue(part().readBytes().contentEquals(data))
    }

    @Test
    fun aKnownHashAllowsParallelRangesWithoutAnEtag() {
        server.etag = null
        server.chunkSleepMs = 2
        val result = run(job(expectedSha = FakeServer.sha(data))) as RangeResult.Ok
        assertTrue(result.parallel)
        assertTrue(part().readBytes().contentEquals(data))
    }

    @Test
    fun aFreshSingleStreamSendsNoRangeHeader() {
        val small = FakeServer.randomBytes(300_000)
        server.data = small
        val result = run(job(size = small.size), d = downloader(config.copy(parallelMinBytes = 32L * mib))) as RangeResult.Ok
        assertFalse(result.parallel)
        assertEquals(listOf("-|-"), server.requests.toList())
        assertEquals(FakeServer.sha(small), result.sha256)
    }

    @Test
    fun aResumedSingleStreamSendsAnOpenEndedRange() {
        val small = FakeServer.randomBytes(300_000)
        server.data = small
        part().writeBytes(small.copyOf(120_000))
        val initial = RangeMap().also { it.add(0, 120_000) }
        val result = run(job(size = small.size, initial = initial, ifRange = "\"v1\""), d = downloader(config.copy(parallelMinBytes = 32L * mib))) as RangeResult.Ok
        assertEquals(listOf("bytes=120000-|\"v1\""), server.requests.toList())
        assertEquals(FakeServer.sha(small), result.sha256)
        assertTrue(part().readBytes().contentEquals(small))
    }

    @Test
    fun serverIgnoringARangeRestartsFromZeroAndOverwritesTheOldBytes() {
        val small = FakeServer.randomBytes(300_000)
        server.data = small
        server.ranges = false
        part().writeBytes(ByteArray(50_000) { 9 })
        val initial = RangeMap().also { it.add(0, 50_000) }
        val result = run(job(size = small.size, initial = initial), d = downloader(config.copy(parallelMinBytes = 32L * mib))) as RangeResult.Ok
        assertTrue(result.fromZero)
        assertTrue(part().readBytes().contentEquals(small))
        assertEquals(FakeServer.sha(small), result.sha256)
    }

    @Test
    fun a503OnAnExtraStreamIsRetriedAfterItsRetryAfter() {
        server.fail503.set(2)
        server.chunkSleepMs = 2
        val result = run() as RangeResult.Ok
        assertTrue(result.parallel)
        assertTrue(part().readBytes().contentEquals(data))
        assertEquals(FakeServer.sha(data), result.sha256)
    }

    @Test
    fun a503OnTheFirstRequestIsRetriedAfterItsRetryAfter() {
        server.faultSkip = 0
        server.fail503.set(2)
        val result = run() as RangeResult.Ok
        assertTrue(part().readBytes().contentEquals(data))
        assertEquals(FakeServer.sha(data), result.sha256)
        assertEquals(2, server.requests.count { it.startsWith("bytes=0-") } - 1)
    }

    @Test
    fun aServerThatStaysBusyFailsWith503AfterTheRetries() {
        server.faultSkip = 0
        server.fail503.set(100)
        val result = run()
        assertEquals(RangeResult.Failed(RangeResult.Kind.HTTP, 503), result)
        // The first request and config.retries (3) more
        assertEquals(1 + config.retries, server.requests.size)
    }

    @Test
    fun droppedConnectionsInsideSegmentsAreRetriedWithTheRestOfTheSegment() {
        server.dropBudget.set(4)
        server.dropAfterBytes = 300_000
        server.chunkSleepMs = 1
        val result = run() as RangeResult.Ok
        assertTrue(part().readBytes().contentEquals(data))
        assertEquals(FakeServer.sha(data), result.sha256)
    }

    @Test
    fun aDroppedSingleStreamFailsAtOnceAndKeepsWhatArrived() {
        val small = FakeServer.randomBytes(1_000_000)
        server.data = small
        server.faultSkip = 0
        server.dropBudget.set(1)
        server.dropAfterBytes = 400_000
        val result = run(job(size = small.size), d = downloader(config.copy(parallelMinBytes = 32L * mib)))
        assertEquals(RangeResult.Failed(RangeResult.Kind.NETWORK), result)
        val kept = PartFiles.loadMeta(meta())!!.ranges!!.prefix()
        assertTrue("kept $kept", kept in 300_000..500_000)
        assertTrue(small.copyOf(kept.toInt()).contentEquals(part().readBytes().copyOf(kept.toInt())))
    }

    @Test
    fun aChangedEtagInTheMiddleStopsTheTransferAsChanged() {
        server.etagChangesAfter = 3
        server.chunkSleepMs = 2
        val result = run()
        assertEquals(RangeResult.Failed(RangeResult.Kind.CHANGED), result)
    }

    @Test
    fun aWrongHashIsReportedByTheReturnedDigest() {
        val corrupted = data.copyOf().also { it[5 * mib] = (it[5 * mib] + 1).toByte() }
        server.data = corrupted
        val result = run() as RangeResult.Ok
        assertNotEquals(FakeServer.sha(data), result.sha256)
        assertEquals(FakeServer.sha(corrupted), result.sha256)
    }

    @Test
    fun moreBytesThanTheSizeIsAnOverrun() {
        val small = FakeServer.randomBytes(300_000)
        server.data = small
        server.extraBytes = 1000
        val result = run(job(size = small.size), d = downloader(config.copy(parallelMinBytes = 32L * mib)))
        assertEquals(RangeResult.Failed(RangeResult.Kind.OVERRUN), result)
    }

    @Test
    fun aShortBodyIsANetworkFailureWithThePartKept() {
        val small = FakeServer.randomBytes(200_000)
        server.data = small
        val result = run(job(size = 300_000), d = downloader(config.copy(parallelMinBytes = 32L * mib)))
        assertEquals(RangeResult.Failed(RangeResult.Kind.NETWORK), result)
        assertEquals(200_000L, part().length())
        assertEquals(200_000L, PartFiles.loadMeta(meta())!!.ranges!!.prefix())
    }

    @Test
    fun resumeFetchesOnlyTheMissingRanges() {
        part().writeBytes(ByteArray(data.size).also { System.arraycopy(data, 0, it, 0, 6 * mib) })
        val initial = RangeMap().also { it.add(0, 6L * mib) }
        server.chunkSleepMs = 1
        val result = run(job(initial = initial, ifRange = "\"v1\"")) as RangeResult.Ok
        val firstStarts = server.requests.map { it.substringAfter("bytes=").substringBefore('-').toLong() }
        assertTrue("nothing before 6 MiB was asked for: $firstStarts", firstStarts.all { it >= 6L * mib })
        assertTrue(part().readBytes().contentEquals(data))
        assertEquals(FakeServer.sha(data), result.sha256)
    }

    @Test
    fun cancelKeepsTheRangeMapAndTheNextRunFinishesTheFile() {
        server.chunkSleepMs = 3
        val cancel = TransferCancel()
        val fired = AtomicBoolean()
        val first = run(job(onProgress = { done -> if (done >= 4L * mib && fired.compareAndSet(false, true)) cancel.cancel() }), cancel)
        assertEquals(RangeResult.Failed(RangeResult.Kind.CANCELLED), first)
        val saved = PartFiles.loadMeta(meta())!!
        val done = saved.ranges!!.total()
        assertTrue("some but not all: $done", done in 1 until data.size.toLong())
        // The saved ranges are really on the disk
        for (r in saved.ranges!!.ranges()) {
            val s = r.first.toInt()
            val e = (r.last + 1).toInt()
            assertTrue(data.copyOfRange(s, e).contentEquals(part().readBytes().copyOfRange(s, e)))
        }
        server.requests.clear()
        server.chunkSleepMs = 0
        val second = run(job(initial = saved.doneRanges(), ifRange = saved.etag)) as RangeResult.Ok
        assertEquals(FakeServer.sha(data), second.sha256)
        assertTrue(part().readBytes().contentEquals(data))
        val missingBytes = data.size - done
        assertTrue(missingBytes > 0)
    }

    @Test
    fun progressCountsResumedAndNewBytesAndEndsAtTheSize() {
        val seen = java.util.concurrent.CopyOnWriteArrayList<Long>()
        part().writeBytes(ByteArray(data.size).also { System.arraycopy(data, 0, it, 0, 2 * mib) })
        val initial = RangeMap().also { it.add(0, 2L * mib) }
        run(job(initial = initial, ifRange = "\"v1\"", onProgress = { seen.add(it) }))
        assertTrue(seen.first() > 2L * mib)
        assertEquals(data.size.toLong(), seen.max())
    }

    @Test
    fun theWriterKeepsMemoryBounded() {
        // 16 MiB through a 4 stream transfer: the writer never holds more than its budget, which is a few buffers
        val file = File(dir, "bounded.bin")
        java.io.RandomAccessFile(file, "rw").use { raf ->
            val map = RangeMap()
            val cancel = TransferCancel()
            val writer = PartWriter(raf.channel, map, config, cancel, budgetBytes = 4 * config.readBufferBytes, onWritten = {}, persist = {})
            writer.start()
            val pool = BufferPool(config.readBufferBytes)
            var offset = 0L
            while (offset < 8L * mib) {
                val buf = pool.take()
                writer.submit(Slice(buf, 0, buf.data.size, offset))
                buf.release()
                offset += buf.data.size
            }
            assertNull(writer.finish())
            assertTrue("queued at most the budget: ${writer.maxQueuedBytes}", writer.maxQueuedBytes <= 4L * config.readBufferBytes + config.readBufferBytes)
            assertEquals(8L * mib, map.total())
        }
    }

    @Test
    fun unreachableServerIsANetworkFailure() {
        val dead = FakeServer(data)
        val url = dead.url
        dead.stop()
        val result = downloader().download(RangeJob(url, data.size.toLong(), part(), meta(), "id"), TransferCancel())
        assertEquals(RangeResult.Failed(RangeResult.Kind.NETWORK), result)
    }
}
