package com.smsoft.carnavigationhelper.data.transfer

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.Files

class FileQueueAndProbeTest {
    private lateinit var dir: File
    private lateinit var server: FakeServer
    private val data = FakeServer.randomBytes(700_000)
    private val config = TransferConfig(kMax = 4, startStreams = 3, windowMs = 100, readTimeoutMs = 3_000)

    @Before
    fun setUp() {
        dir = Files.createTempDirectory("queue").toFile()
        server = FakeServer(data)
    }

    @After
    fun tearDown() {
        server.stop()
        dir.deleteRecursively()
    }

    // ---- FileFetcher ----

    @Test
    fun fetchCopiesTheBodyHashesItAndWritesInBigBlocks() {
        val writes = ArrayList<Int>()
        val out = object : java.io.OutputStream() {
            val bytes = ByteArrayOutputStream()
            override fun write(b: Int) = bytes.write(b)
            override fun write(b: ByteArray, off: Int, len: Int) {
                writes += len
                bytes.write(b, off, len)
            }
        }
        val result = FileFetcher(TransferHttp(), config).fetch(server.url, out, TransferCancel(), wantHash = true)
        assertEquals(data.size.toLong(), result.bytes)
        assertEquals(FakeServer.sha(data), result.sha256)
        assertTrue(out.bytes.toByteArray().contentEquals(data))
        assertEquals("\"v1\"", result.etag)
        // 700000 bytes: one 1 MiB buffer is never full, so a single write; never the 8 KiB of one socket read
        assertTrue("writes: $writes", writes.size <= 2 && writes.max() >= 256 * 1024)
    }

    @Test
    fun fetchReportsAnHttpStatusAsAFailure() {
        server.faultSkip = 0
        server.fail503.set(1)
        try {
            FileFetcher(TransferHttp(), config).fetch(server.url, ByteArrayOutputStream(), TransferCancel())
            fail("expected a failure")
        } catch (e: HttpFailure) {
            assertEquals(503, e.code)
        }
    }

    @Test
    fun aTargetFailureIsNotMistakenForTheNetwork() {
        val out = object : java.io.OutputStream() {
            override fun write(b: Int) = throw IllegalStateException("storage full")
            override fun write(b: ByteArray, off: Int, len: Int) = throw IllegalStateException("storage full")
        }
        try {
            FileFetcher(TransferHttp(), config).fetch(server.url, out, TransferCancel())
            fail("expected a failure")
        } catch (e: IllegalStateException) {
            assertEquals("storage full", e.message)
        }
    }

    @Test
    fun fetchStopsWhenCancelled() {
        server.data = FakeServer.randomBytes(8 * 1024 * 1024)
        server.chunkSleepMs = 20
        val cancel = TransferCancel()
        var got = 0L
        val t = Thread {
            try {
                FileFetcher(TransferHttp(), config).fetch(server.url, ByteArrayOutputStream(), cancel) { got += it }
            } catch (_: Exception) {
            }
        }
        t.start()
        Thread.sleep(400)
        cancel.cancel()
        t.join(5_000)
        assertFalse(t.isAlive)
        assertTrue(got < 8L * 1024 * 1024)
    }

    // ---- FileQueueDownloader ----

    @Test
    fun manyFilesRunInParallelOverFewKeepAliveConnections() = runBlocking {
        server.chunkSleepMs = 3
        val cancel = TransferCancel()
        val session = TransferSession("test", config, tracker = null)
        session.start(3)
        val queue = FileQueueDownloader<Int, Long>(session, cancel, workers = 4) { _ ->
            FileFetcher(TransferHttp(), config).fetch(server.url, ByteArrayOutputStream(), cancel).bytes
        }
        queue.start()
        val files = 24
        for (i in 0 until files) queue.submit(i)
        var done = 0
        var bytes = 0L
        for (r in queue.results) {
            bytes += r.result.getOrThrow()
            if (++done == files) break
        }
        queue.close()
        session.close()
        assertEquals(files * data.size.toLong(), bytes)
        assertTrue("files ran in parallel: ${server.maxConcurrent.get()}", server.maxConcurrent.get() >= 2)
        // Keep-alive: 24 files over only a handful of client sockets
        val sockets = server.ports.toSet().size
        assertTrue("sockets: $sockets for $files files", sockets <= 8)
    }

    @Test
    fun theGateLimitsTheFilesInProgress() = runBlocking {
        server.chunkSleepMs = 3
        val cancel = TransferCancel()
        val session = TransferSession("test", config.copy(windowMs = 60_000), tracker = null)
        session.start(1)
        val queue = FileQueueDownloader<Int, Long>(session, cancel, workers = 4) { _ ->
            FileFetcher(TransferHttp(), config).fetch(server.url, ByteArrayOutputStream(), cancel).bytes
        }
        queue.start()
        repeat(6) { queue.submit(it) }
        var done = 0
        for (r in queue.results) {
            r.result.getOrThrow()
            if (++done == 6) break
        }
        queue.close()
        session.close()
        assertEquals(1, server.maxConcurrent.get())
    }

    @Test
    fun aFailedFileIsReportedAndTheOthersGoOn() = runBlocking {
        val cancel = TransferCancel()
        val session = TransferSession("test", config, tracker = null)
        session.start(2)
        val queue = FileQueueDownloader<Int, Long>(session, cancel, workers = 2) { n ->
            if (n == 1) throw java.io.IOException("lost")
            FileFetcher(TransferHttp(), config).fetch(server.url, ByteArrayOutputStream(), cancel).bytes
        }
        queue.start()
        repeat(4) { queue.submit(it) }
        val results = ArrayList<FileQueueDownloader.Completed<Int, Long>>()
        for (r in queue.results) {
            results += r
            if (results.size == 4) break
        }
        queue.close()
        session.close()
        assertEquals(1, results.count { it.result.isFailure })
        assertEquals(3, results.count { it.result.isSuccess })
    }

    // ---- the session ----

    @Test
    fun theSessionClimbsWithTheGoodputAndClosesCleanly() {
        val session = TransferSession("climb", config.copy(windowMs = 50, kMax = 4), tracker = null)
        session.start(1)
        val end = System.currentTimeMillis() + 3_000
        while (System.currentTimeMillis() < end && session.streams < 3) {
            // goodput grows with the streams: 10 MB/s each
            session.noteBytes((session.streams * 10L * 1048576 * 50) / 1000)
            Thread.sleep(10)
        }
        assertTrue("climbed: ${session.streams}", session.streams >= 3)
        session.close()
        assertEquals(0, session.streams)
    }

    @Test
    fun navigationKeepsTheSessionAtOneStream() {
        val session = TransferSession("nav", config.copy(windowMs = 50), { TransferSignals(navigationActive = true) }, null)
        session.start(4)
        assertEquals(1, session.streams)
        session.close()
    }

    // ---- the probe ----

    @Test
    fun theProbeMeasuresTheLinkAndPicksTheSmallestStreamCountNearTheBest() {
        val probe = BandwidthProbe(TransferHttp(), server.base, stageMs = 300)
        val r = probe.measure(TransferCancel(), kMax = 4)!!
        assertTrue(r.supported)
        assertTrue(r.r1 > 0 && r.r2 > 0 && r.r4 > 0)
        assertEquals(maxOf(r.r1, r.r2, r.r4), r.cNet, 1.0)
        assertTrue(r.k0 in listOf(1, 2, 4))
        assertEquals(8, r.serverMaxStreams)
    }

    @Test
    fun anOlderAddOnWithoutAProbeIsNotAnError() {
        server.noProbe()
        val r = BandwidthProbe(TransferHttp(), server.base, stageMs = 100).measure(TransferCancel())
        assertNotNull(r)
        assertFalse(r!!.supported)
    }

    @Test
    fun noProbeWhileNavigatingOrDriving() {
        val probe = BandwidthProbe(TransferHttp(), server.base, { TransferSignals(driving = true) }, 100)
        assertNull(probe.measure(TransferCancel()))
        assertEquals(0, server.probeBytes.get())
    }

    @Test
    fun theDiskProbeWritesAndRemovesItsFile() {
        val rate = BandwidthProbe.diskWrite(dir, 8)
        assertTrue(rate > 0)
        assertEquals(0, dir.listFiles()!!.size)
        val out = ByteArrayOutputStream()
        assertTrue(BandwidthProbe.diskWrite(out, 2) > 0)
        assertEquals(2 * 1024 * 1024, out.size())
    }

    @Test
    fun runTransferCancelsTheBlockedWork() = runBlocking {
        server.data = FakeServer.randomBytes(8 * 1024 * 1024)
        server.chunkSleepMs = 30
        val scope = CoroutineScope(Dispatchers.Default)
        val job = scope.launch {
            runTransfer { cancel -> FileFetcher(TransferHttp(), config).fetch(server.url, ByteArrayOutputStream(), cancel) }
        }
        delay(300)
        job.cancel()
        withTimeout(5_000) { job.join() }
        assertTrue(job.isCancelled)
    }
}
