package com.smsoft.carnavigationhelper.data.transfer

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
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
import java.io.IOException
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

// Tests of the fixes of the Android fast-sync review (ANDROID-FASTSYNC-REVIEW.md): the finding is named at each test
class FastSyncFixesTest {
    private lateinit var dir: File
    private lateinit var server: FakeServer
    private val mib = 1024 * 1024
    private val data = FakeServer.randomBytes(16 * mib)

    private val config = TransferConfig(
        kMax = 4, startStreams = 4, windowMs = 100, parallelMinBytes = mib.toLong(), segmentMinBytes = mib.toLong(),
        segmentMaxBytes = 2L * mib, stealMinBytes = 512L * 1024, backoffMs = 20, readTimeoutMs = 4_000,
        syncEveryBytes = 2L * mib, syncEveryMs = 200, writeLingerMs = 5,
    )

    @Before
    fun setUp() {
        dir = Files.createTempDirectory("fixes").toFile()
        server = FakeServer(data)
    }

    @After
    fun tearDown() {
        server.stop()
        dir.deleteRecursively()
    }

    private fun part(name: String = "f") = File(dir, "$name.part")
    private fun meta(name: String = "f") = File(dir, "$name.part.meta")

    private fun job(name: String = "f", size: Int = data.size, initial: RangeMap = RangeMap(), ifRange: String? = null, onProgress: (Long) -> Unit = {}) =
        RangeJob(server.url, size.toLong(), part(name), meta(name), "identity", initial, ifRange, null, onProgress)

    private fun downloader(cfg: TransferConfig = config, signals: SignalSource = NoSignals, http: TransferHttp = TransferHttp(readTimeoutMs = cfg.readTimeoutMs)) =
        ParallelRangeDownloader(http, cfg, signals, allowParallel = true)

    // Runs a body on a thread and fails the test when it does not end in time (a hang is the failure)
    private fun <T> within(seconds: Long, body: () -> T): T {
        val result = AtomicReference<Result<T>>()
        val t = Thread { result.set(runCatching(body)) }
        t.isDaemon = true
        t.start()
        t.join(seconds * 1000)
        if (t.isAlive) {
            t.interrupt()
            fail("did not finish within $seconds s")
        }
        return result.get().getOrThrow()
    }

    // ---- H1: parked workers do not hold the transfer after the last byte ----

    @Test
    fun h1_parkedRangeWorkersLetTheTransferEndWhileNavigationKeepsOneStream() {
        val restricted = AtomicBoolean()
        // 4 workers are spawned but only 1 is allowed to start; once navigation runs the gate stays at 1 for ever
        val signals = SignalSource { TransferSignals(navigationActive = restricted.get()) }
        server.chunkSleepMs = 1
        val cfg = config.copy(startStreams = 1)
        val started = System.currentTimeMillis()
        val result = within(20) {
            downloader(cfg, signals).download(job(onProgress = { if (it >= mib) restricted.set(true) }), TransferCancel())
        }
        assertTrue("result $result", result is RangeResult.Ok)
        assertTrue(part().readBytes().contentEquals(data))
        // Old code: the parked workers were joined for ever (while navigating); here it ends with the last byte
        assertTrue("took ${System.currentTimeMillis() - started} ms", System.currentTimeMillis() - started < 15_000)
    }

    @Test
    fun h1_aClosedGateReleasesItsWaiters() {
        val gate = StreamGate(1)
        val cancel = TransferCancel()
        val answer = AtomicReference<Boolean>()
        val t = Thread { answer.set(gate.awaitAllowed(3, cancel)) }
        t.start()
        Thread.sleep(100)
        assertTrue(t.isAlive)
        gate.close()
        t.join(2_000)
        assertFalse(t.isAlive)
        assertEquals(false, answer.get())
        assertFalse(gate.awaitAllowed(0, cancel))
    }

    // ---- M1: one stream budget per host ----

    @Test
    fun m1_hostBudgetIsSharedAndFollowsTheServer() {
        val a = HostStreamBudget.forUrl("http://192.168.8.233:8100/api/v1/files")
        val b = HostStreamBudget.forUrl("http://192.168.8.233:8100/api/probe")
        assertTrue(a === b)
        assertFalse(a === HostStreamBudget.forUrl("http://192.168.8.233:8101/x"))
        val budget = HostStreamBudget(8)
        assertEquals(8, budget.capacity)
        budget.setCapacity(3)
        assertEquals(3, budget.capacity)
        repeat(3) { budget.acquire(null) }
        assertEquals(3, budget.inUse)
        // The fourth waits; a cancel ends the wait
        val cancel = TransferCancel()
        val blocked = AtomicReference<Throwable?>()
        val t = Thread {
            try {
                budget.acquire(cancel)
            } catch (e: Throwable) {
                blocked.set(e)
            }
        }
        t.start()
        Thread.sleep(250)
        assertTrue(t.isAlive)
        cancel.cancel()
        t.join(2_000)
        assertTrue(blocked.get() is CancellationException)
        budget.release()
        budget.setCapacity(8)
        assertEquals(8, budget.capacity)
        assertEquals(2, budget.inUse)
    }

    @Test
    fun m1_threeDownloadsAtOnceNeverExceedTheAddOnsPerClientLimit() {
        // The server advertises 4 streams and answers 503 above 5 (one more than the budget: the server counts a finished
        // stream a moment longer than the client's permit lives)
        server.maxStreams = 4
        server.enforceLimit = 5
        server.chunkSleepMs = 2
        val ok = AtomicInteger()
        val threads = (1..3).map { n ->
            Thread {
                val r = downloader().download(job("f$n"), TransferCancel())
                if (r is RangeResult.Ok) ok.incrementAndGet()
            }.also { it.start() }
        }
        threads.forEach { it.join(60_000) }
        assertEquals(3, ok.get())
        assertEquals("no 503 at all: the budget held the streams back", 0, server.rejected.get())
        assertTrue("about 4 at once: ${server.maxConcurrent.get()}", server.maxConcurrent.get() <= 5)
        for (n in 1..3) assertTrue(part("f$n").readBytes().contentEquals(data))
    }

    @Test
    fun m1_aRepliesPermitIsGivenBackWhenItIsClosed() {
        val http = TransferHttp()
        val budget = HostStreamBudget.forUrl(server.url)
        val before = budget.inUse
        val reply = http.get(server.url)
        assertEquals(before + 1, budget.inUse)
        reply.close()
        assertEquals(before, budget.inUse)
        // Also when the request fails
        val dead = FakeServer(data)
        val deadUrl = dead.url
        dead.stop()
        val deadBudget = HostStreamBudget.forUrl(deadUrl)
        val deadBefore = deadBudget.inUse
        try {
            http.get(deadUrl)
            fail("expected a failure")
        } catch (_: IOException) {
        }
        assertEquals(deadBefore, deadBudget.inUse)
    }

    // ---- M4: a stop is not a failure ----

    @Test
    fun m4_aStopEndsTheFetchAsACancellationNotAnIoFailure() {
        server.data = FakeServer.randomBytes(8 * mib)
        server.chunkSleepMs = 20
        val cancel = TransferCancel()
        val thrown = AtomicReference<Throwable?>()
        val t = Thread {
            try {
                FileFetcher(TransferHttp(), config).fetch(server.url, ByteArrayOutputStream(), cancel)
            } catch (e: Throwable) {
                thrown.set(e)
            }
        }
        t.start()
        Thread.sleep(300)
        cancel.cancel()
        t.join(5_000)
        assertFalse(t.isAlive)
        assertTrue("was ${thrown.get()}", thrown.get() is CancellationException)
    }

    @Test
    fun m4_filesInFlightAtAStopAreCancelledAndNotCountedAsNetworkErrors() = runBlocking {
        server.data = FakeServer.randomBytes(8 * mib)
        server.chunkSleepMs = 20
        val cancel = TransferCancel()
        val session = TransferSession("stop", config.copy(windowMs = 60_000), tracker = null)
        session.start(4)
        val queue = FileQueueDownloader<Int, Long>(session, cancel, workers = 4) { _ ->
            FileFetcher(TransferHttp(), config).fetch(server.url, ByteArrayOutputStream(), cancel).bytes
        }
        queue.start()
        repeat(4) { queue.submit(it) }
        Thread.sleep(400)
        cancel.cancel()
        val results = ArrayList<FileQueueDownloader.Completed<Int, Long>>()
        val deadline = System.currentTimeMillis() + 5_000
        while (results.size < 4 && System.currentTimeMillis() < deadline) {
            queue.results.tryReceive().getOrNull()?.let { results += it } ?: Thread.sleep(20)
        }
        queue.close()
        session.close()
        assertEquals(4, results.size)
        // Old code: "Socket closed" IOExceptions, counted as failed files and as network errors by the consumer
        assertTrue("results: ${results.map { it.result.exceptionOrNull()?.toString() ?: "ok" }}", results.all { it.result.exceptionOrNull() is CancellationException })
    }

    // ---- M5: restriction drops the extra streams, not only at the end of a segment ----

    @Test
    fun m5_aRestrictionTakesTheExtraStreamsAwayInTheMiddleOfTheirSegments() {
        val size = 24 * mib
        server.data = FakeServer.randomBytes(size)
        // 40 ms per 64 KiB: a 4 MiB segment takes 2.6 s, so only a yield inside the segment gets to one stream in time
        server.chunkSleepMs = 40
        val cfg = config.copy(segmentMinBytes = 4L * mib, segmentMaxBytes = 4L * mib)
        val restricted = AtomicBoolean()
        val signals = SignalSource { TransferSignals(navigationActive = restricted.get()) }
        val cancel = TransferCancel()
        val t = Thread {
            downloader(cfg, signals).download(
                job(size = size, onProgress = { if (it >= mib) restricted.set(true) }), cancel,
            )
        }
        t.start()
        val waitEnd = System.currentTimeMillis() + 10_000
        while (!restricted.get() && System.currentTimeMillis() < waitEnd) Thread.sleep(10)
        assertTrue(restricted.get())
        val inStream = server.concurrent.get()
        Thread.sleep(1_000)
        val atOnce = server.concurrent.get()
        cancel.cancel()
        t.join(10_000)
        assertFalse(t.isAlive)
        assertTrue("several streams ran before the restriction: $inStream", inStream >= 2)
        assertTrue("streams 1 s after the restriction: $atOnce", atOnce <= 1)
    }

    // ---- L1: runTransfer closes the connections when the coroutine is cancelled ----

    @Test
    fun l1_cancellingTheCoroutineCancelsABlockedTransfer() = runBlocking {
        val started = CountDownLatch(1)
        val ended = CountDownLatch(1)
        val scope = CoroutineScope(Dispatchers.Default)
        val job = scope.launch {
            runTransfer { cancel ->
                started.countDown()
                // Blocked like a read, ended only by the transfer's own cancel (the old code never fired it before the end)
                while (!cancel.isCancelled) Thread.sleep(10)
                ended.countDown()
            }
        }
        assertTrue(started.await(2, TimeUnit.SECONDS))
        job.cancel()
        assertTrue("the transfer was cancelled", ended.await(3, TimeUnit.SECONDS))
        job.join()
    }

    @Test
    fun l1_aTransferThatEndsByItselfIsNotCancelled() = runBlocking {
        var seen: TransferCancel? = null
        val value = runTransfer { cancel ->
            seen = cancel
            42
        }
        assertEquals(42, value)
        assertFalse(seen!!.isCancelled)
    }

    // ---- L3: a part as long as the file gets its meta file first ----

    @Test
    fun l3_noPartIsEverAsLongAsTheFileWithoutAMetaFile() {
        server.chunkSleepMs = 1
        val bad = AtomicBoolean()
        val running = AtomicBoolean(true)
        val watcher = Thread {
            while (running.get()) {
                val p = part()
                if (p.length() == data.size.toLong() && !meta().exists()) bad.set(true)
            }
        }
        watcher.start()
        try {
            downloader().download(job(), TransferCancel())
        } finally {
            running.set(false)
            watcher.join()
        }
        assertFalse(bad.get())
    }

    // ---- L4: a 200 after the first answer is a changed file ----

    @Test
    fun l4_aWholeFileAnswerAfterTheFirstReplyOfASingleStreamIsChanged() {
        // Two gaps, one stream: the first gap gets its 206, the second a 200
        val size = 400_000
        server.data = data.copyOf(size)
        server.ignoreRangeFrom = 1
        part().writeBytes(data.copyOf(size))
        val initial = RangeMap().also {
            it.add(100_000, 200_000)
            it.add(300_000, 400_000)
        }
        val result = downloader(config.copy(parallelMinBytes = 32L * mib)).download(job(size = size, initial = initial, ifRange = "\"v1\""), TransferCancel())
        assertEquals(RangeResult.Failed(RangeResult.Kind.CHANGED), result)
    }

    // ---- L5: a short 206 is asked for again ----

    @Test
    fun l5_aServerThatCutsRangesShortStillDeliversTheWholeFile() {
        server.maxRangeBytes = 300_000
        val result = within(60) { downloader().download(job(), TransferCancel()) }
        assertTrue("result $result", result is RangeResult.Ok)
        assertTrue(part().readBytes().contentEquals(data))
        assertEquals(FakeServer.sha(data), (result as RangeResult.Ok).sha256)
    }

    // ---- L7: a failing callback does not leave the readers blocked ----

    @Test
    fun l7_aFailingProgressCallbackEndsTheWriterWithAFailure() {
        val file = File(dir, "w.bin")
        java.io.RandomAccessFile(file, "rw").use { raf ->
            val cancel = TransferCancel()
            val writer = PartWriter(
                raf.channel, RangeMap(), config, cancel, budgetBytes = 2 * config.readBufferBytes,
                onWritten = { throw IllegalStateException("boom") }, persist = {},
            )
            writer.start()
            val pool = BufferPool(config.readBufferBytes)
            val failure = within(15) {
                var offset = 0L
                var caught: Throwable? = null
                // Far more than the budget: with a dead writer thread the submit loop would never return
                try {
                    repeat(40) {
                        val buf = pool.take()
                        writer.submit(Slice(buf, 0, buf.data.size, offset))
                        buf.release()
                        offset += buf.data.size
                    }
                } catch (e: IOException) {
                    caught = e
                }
                assertNotNull(writer.finish())
                caught
            }
            assertTrue(failure is PartWriteException)
        }
    }

    // ---- L8: a late copy is still delivered ----

    @Test
    fun l8_aWorkerThatFinishesAfterCloseBeganStillDeliversItsResult() = runBlocking {
        val cancel = TransferCancel()
        val session = TransferSession("late", config.copy(windowMs = 60_000), tracker = null)
        session.start(1)
        val inside = CountDownLatch(1)
        val queue = FileQueueDownloader<Int, Int>(session, cancel, workers = 1, closeJoinMs = 20_000) { n ->
            inside.countDown()
            // A slow provider call that does not look at the cancel: longer than the old 5 s join
            Thread.sleep(6_000)
            n
        }
        queue.start()
        queue.submit(7)
        assertTrue(inside.await(2, TimeUnit.SECONDS))
        queue.close()
        session.close()
        val late = queue.results.tryReceive().getOrNull()
        assertNotNull("the result was lost", late)
        assertEquals(7, late!!.result.getOrThrow())
    }

    // ---- L11 / L12 ----

    @Test
    fun l11_theConnectionPoolSettingIsAppliedOnceAndNeverOverridden() {
        val saved = System.getProperty("http.maxConnections")
        try {
            System.clearProperty("http.maxConnections")
            assertTrue(TransferHttp.ensureConnectionPool())
            assertEquals("8", System.getProperty("http.maxConnections"))
            System.setProperty("http.maxConnections", "3")
            assertFalse(TransferHttp.ensureConnectionPool())
            assertEquals("3", System.getProperty("http.maxConnections"))
        } finally {
            if (saved == null) System.clearProperty("http.maxConnections") else System.setProperty("http.maxConnections", saved)
        }
    }

    @Test
    fun l12_diskForcesOfSeveralWritersRunOneAtATime() {
        val inside = AtomicInteger()
        val most = AtomicInteger()
        val threads = (1..4).map {
            Thread {
                repeat(5) {
                    ForceGate.serialized {
                        most.accumulateAndGet(inside.incrementAndGet()) { a, b -> maxOf(a, b) }
                        Thread.sleep(5)
                        inside.decrementAndGet()
                    }
                }
            }.also { it.start() }
        }
        threads.forEach { it.join(10_000) }
        assertEquals(1, most.get())
        assertEquals(1, ForceGate.maxConcurrent)
    }

    // ---- M7: the probe ----

    @Test
    fun m7_aProbeStageStopsAtItsByteCapEvenWhenTheTimeIsNotUp() {
        val probe = BandwidthProbe(TransferHttp(), server.base, stageMs = 5_000, stageStreamBytes = mib.toLong())
        val started = System.currentTimeMillis()
        val r = probe.measure(TransferCancel(), kMax = 4)!!
        assertTrue(r.supported)
        // 1 + 2 + 4 streams of about 1 MiB (a read overshoots by a few hundred KiB) and the 1 MiB warm-up: far below 5 s of
        // traffic per stage
        assertTrue("probe bytes ${server.probeBytes.get()}", server.probeBytes.get() < 32 * mib)
        assertTrue("took ${System.currentTimeMillis() - started} ms", System.currentTimeMillis() - started < 12_000)
    }

    @Test
    fun m7_aProbeIsWorthItOnlyForABigRunOnAnUnmeteredNetworkWithoutNavigation() {
        val big = ProbeRules.MIN_RUN_BYTES + 1
        assertTrue(ProbeRules.shouldProbe(big, metered = false, restricted = false))
        // 51 small songs (about 150 MB) no longer trigger it
        assertFalse(ProbeRules.shouldProbe(150L * mib, metered = false, restricted = false))
        assertFalse(ProbeRules.shouldProbe(ProbeRules.MIN_RUN_BYTES, metered = false, restricted = false))
        assertFalse(ProbeRules.shouldProbe(big, metered = true, restricted = false))
        assertFalse(ProbeRules.shouldProbe(big, metered = false, restricted = true))
    }

    @Test
    fun m7_aProbeResultIsReusedForAFewHoursPerServer() {
        ProbeRules.forgetAll()
        val result = ProbeResult(true, 1.0, 2.0, 4.0, 0.0, 4.0, 4, 8)
        assertNull(ProbeRules.cached("http://a:1", 1_000))
        ProbeRules.remember("http://a:1", result, 1_000)
        assertEquals(result, ProbeRules.cached("http://a:1", 1_000 + 60_000))
        assertNull(ProbeRules.cached("http://b:1", 1_000 + 60_000))
        assertNull(ProbeRules.cached("http://a:1", 1_000 + ProbeRules.CACHE_TTL_MS + 1))
        // An unsupported or empty result is never kept
        ProbeRules.remember("http://c:1", ProbeResult(false), 1_000)
        assertNull(ProbeRules.cached("http://c:1", 2_000))
    }

    // ---- M5 (signals) ----

    @Test
    fun m5_onlyNavigationAndDrivingRestrictTheTransfer() {
        assertFalse(TransferSignals().restricted)
        assertTrue(TransferSignals(navigationActive = true).restricted)
        assertTrue(TransferSignals(driving = true).restricted)
    }
}
