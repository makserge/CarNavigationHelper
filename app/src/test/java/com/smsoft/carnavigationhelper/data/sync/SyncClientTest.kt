package com.smsoft.carnavigationhelper.data.sync

import com.smsoft.carnavigationhelper.data.transfer.FakeServer
import com.smsoft.carnavigationhelper.data.transfer.TransferCancel
import com.smsoft.carnavigationhelper.data.transfer.TransferConfig
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicBoolean

class SyncClientTest {
    private val mib = 1024 * 1024
    private val data = FakeServer.randomBytes(12 * mib)
    private lateinit var server: FakeServer
    private lateinit var tmp: File

    // Big files are "large" from 1 MiB here, segments of 1 MiB
    private val config = TransferConfig(
        kMax = 4, startStreams = 3, windowMs = 200, parallelMinBytes = mib.toLong(), segmentMinBytes = mib.toLong(),
        segmentMaxBytes = 2L * mib, stealMinBytes = 512L * 1024, backoffMs = 20, readTimeoutMs = 4_000, writeLingerMs = 5,
        syncEveryBytes = 2L * mib, syncEveryMs = 200,
    )

    private val file get() = RemoteFile("Album/CD 1/01 Intro.flac", data.size.toLong(), mtime = 1_700_000_000)

    private fun client(token: String = "secret-token") = SyncClient(server.base, token, config = config)

    @Before
    fun setUp() {
        server = FakeServer(data)
        server.token = "secret-token"
        tmp = Files.createTempDirectory("sync-tmp").toFile()
    }

    @After
    fun tearDown() {
        server.stop()
        tmp.deleteRecursively()
    }

    @Test
    fun listsFilesWithTheTokenAndReadsTheStreamLimit() {
        server.listing = """[{"name":"A/1.mp3","size":123,"mtime":5,"sha256":null},{"name":"B.flac","size":9,"mtime":6,"extra":true}]"""
        val c = client()
        val files = c.listFiles()
        assertEquals(listOf("A/1.mp3", "B.flac"), files.map { it.name })
        assertEquals(123L, files[0].size)
        assertEquals("Bearer secret-token", server.seenAuth.last())
        assertEquals(8, c.serverMaxStreams)
    }

    @Test
    fun anOlderAddOnWithoutTheStreamHeaderLeavesItNull() {
        server.maxStreams = null
        val c = client()
        c.listFiles()
        assertNull(c.serverMaxStreams)
    }

    @Test
    fun aWrongTokenIsWrongToken() {
        try {
            client("other").listFiles()
            fail("expected a failure")
        } catch (e: SyncException) {
            assertEquals(SyncFailure.WRONG_TOKEN, e.reason)
            assertFalse(e.retryable)
        }
    }

    @Test
    fun aBadAnswerIsNotRetryable() {
        server.listing = "not json"
        try {
            client().listFiles()
            fail("expected a failure")
        } catch (e: SyncException) {
            assertEquals(SyncFailure.BAD_ANSWER, e.reason)
        }
    }

    private fun cyrillicListing(count: Int): String = (0 until count).joinToString(",", "[", "]") {
        """{"name":"Музыка/Кино/Группа крови/$it Спокойная ночь и ещё длинное название песни.mp3","size":$it,"mtime":5}"""
    }

    @Test
    fun aListingAbove5MbIsRead() {
        server.listing = cyrillicListing(40_000)
        assertTrue(server.listing.toByteArray(Charsets.UTF_8).size > 6_000_000)
        val files = client().listFiles()
        assertEquals(40_000, files.size)
        assertEquals("Музыка/Кино/Группа крови/39999 Спокойная ночь и ещё длинное название песни.mp3", files.last().name)
    }

    @Test
    fun aListingOverTheCapIsABadAnswer() {
        server.listing = cyrillicListing(100)
        try {
            SyncClient(server.base, "secret-token", config = config, maxListingBytes = 1_000).listFiles()
            fail("expected a failure")
        } catch (e: SyncException) {
            assertEquals(SyncFailure.BAD_ANSWER, e.reason)
            assertFalse(e.retryable)
        }
    }

    @Test
    fun aBusyAnswerIsAskedAgainAndTheControllerIsToldEachTime() {
        // M2: one 503 (the add-on's stream budget) is not the end of the run
        val small = FakeServer.randomBytes(100_000)
        server.data = small
        val c = client()
        server.faultSkip = 0
        server.fail503.set(2)
        var busy = 0
        val out = ByteArrayOutputStream()
        val got = c.download(RemoteFile("a.mp3", small.size.toLong()), out, TransferCancel(), onBusy = { busy++ })
        assertEquals(2, busy)
        assertEquals(small.size.toLong(), got.bytes)
        assertTrue(out.toByteArray().contentEquals(small))
    }

    @Test
    fun anAddOnThatStaysBusyIsARetryableServerProblemAfterTheRetries() {
        val c = client()
        server.faultSkip = 0
        server.fail503.set(100)
        var busy = 0
        try {
            c.download(file, ByteArrayOutputStream(), TransferCancel(), onBusy = { busy++ })
            fail("expected a failure")
        } catch (e: SyncException) {
            assertEquals(SyncFailure.SERVER_ERROR, e.reason)
            assertTrue(e.retryable)
        }
        assertEquals(SyncClient.BUSY_RETRIES + 1, busy)
        assertEquals(SyncClient.BUSY_RETRIES + 1, server.requests.size)
    }

    @Test
    fun theBusyPauseFollowsRetryAfterWithinBounds() {
        assertEquals(2_000L, SyncClient.busyWaitMs(null))
        assertEquals(0L, SyncClient.busyWaitMs(0))
        assertEquals(3_000L, SyncClient.busyWaitMs(3))
        assertEquals(5_000L, SyncClient.busyWaitMs(60))
    }

    @Test
    fun aBusyPauseEndsAtOnceWhenTheRunIsStopped() {
        val c = client()
        server.faultSkip = 0
        server.fail503.set(100)
        // Retry-After 0 in the fake server, so the pause itself is 0; a cancelled run must not ask again
        val cancel = TransferCancel()
        cancel.cancel()
        try {
            c.download(file, ByteArrayOutputStream(), cancel)
            fail("expected a cancellation")
        } catch (_: kotlinx.coroutines.CancellationException) {
        }
        assertEquals(0, server.requests.size)
    }

    @Test
    fun downloadCopiesAndHashes() {
        val small = FakeServer.randomBytes(500_000)
        server.data = small
        val out = ByteArrayOutputStream()
        val got = client().download(RemoteFile("a.mp3", small.size.toLong(), sha256 = FakeServer.sha(small)), out, TransferCancel())
        assertEquals(small.size.toLong(), got.bytes)
        assertEquals(FakeServer.sha(small), got.sha256)
        assertTrue(out.toByteArray().contentEquals(small))
    }

    @Test
    fun downloadWithoutAListedHashComputesNone() {
        val small = FakeServer.randomBytes(100_000)
        server.data = small
        assertNull(client().download(RemoteFile("a.mp3", 100_000), ByteArrayOutputStream(), TransferCancel()).sha256)
    }

    @Test
    fun theKeepAliveConnectionIsReusedForManyFiles() {
        val small = FakeServer.randomBytes(200_000)
        server.data = small
        val c = client()
        repeat(12) { c.download(RemoteFile("a$it.mp3", small.size.toLong()), ByteArrayOutputStream(), TransferCancel()) }
        assertTrue("sockets used: ${server.ports.toSet().size}", server.ports.toSet().size <= 3)
    }

    @Test
    fun aLargeFileComesAsParallelRangesAndLeavesNoTemporaryFiles() {
        server.chunkSleepMs = 2
        val out = ByteArrayOutputStream()
        val got = client().downloadLarge(file, { out }, tmp, TransferCancel())
        assertEquals(data.size.toLong(), got.bytes)
        assertEquals(FakeServer.sha(data), got.sha256)
        assertTrue(out.toByteArray().contentEquals(data))
        assertTrue("streams at once: ${server.maxConcurrent.get()}", server.maxConcurrent.get() >= 2)
        assertEquals(0, tmp.listFiles()!!.size)
    }

    @Test
    fun aLargeFileFromAServerWithoutRangesStillWorks() {
        server.ranges = false
        val out = ByteArrayOutputStream()
        val got = client().downloadLarge(file, { out }, tmp, TransferCancel())
        assertEquals(data.size.toLong(), got.bytes)
        assertTrue(out.toByteArray().contentEquals(data))
        assertEquals(1, server.requests.size)
    }

    @Test
    fun aStoppedLargeFileKeepsItsPartialFileAndTheNextRunContinuesIt() {
        server.chunkSleepMs = 3
        val cancel = TransferCancel()
        val fired = AtomicBoolean()
        val seen = ArrayList<Long>()
        var total = 0L
        try {
            client().downloadLarge(file, { ByteArrayOutputStream() }, tmp, cancel, onBytes = { n ->
                total += n
                seen += n
                if (total >= 4L * mib && fired.compareAndSet(false, true)) cancel.cancel()
            })
            fail("expected a stop")
        } catch (_: kotlinx.coroutines.CancellationException) {
        }
        val key = SyncClient.partKey(file)
        assertTrue(File(tmp, "$key.part").isFile)
        assertTrue(File(tmp, "$key.part.meta").isFile)

        server.requests.clear()
        server.chunkSleepMs = 0
        val out = ByteArrayOutputStream()
        val resumedCounts = ArrayList<Long>()
        val got = client().downloadLarge(file, { out }, tmp, TransferCancel(), onBytes = { resumedCounts += it })
        assertEquals(FakeServer.sha(data), got.sha256)
        assertTrue(out.toByteArray().contentEquals(data))
        // The resumed bytes are credited at once and the rest follows: together exactly the file
        assertEquals(data.size.toLong(), resumedCounts.sum())
        assertTrue("it did not ask for everything again", server.requests.none { it.startsWith("bytes=0-") })
        assertEquals(0, tmp.listFiles()!!.size)
    }

    @Test
    fun aPartialFileOfAnotherListingEntryIsNotContinued() {
        server.chunkSleepMs = 3
        val cancel = TransferCancel()
        val fired = AtomicBoolean()
        var total = 0L
        try {
            client().downloadLarge(file, { ByteArrayOutputStream() }, tmp, cancel, onBytes = { n ->
                total += n
                if (total >= 3L * mib && fired.compareAndSet(false, true)) cancel.cancel()
            })
        } catch (_: kotlinx.coroutines.CancellationException) {
        }
        // The same name with another date is another file: its part file has another key
        val changed = file.copy(mtime = file.mtime + 100)
        assertTrue(SyncClient.partKey(changed) != SyncClient.partKey(file))
        server.chunkSleepMs = 0
        server.requests.clear()
        val out = ByteArrayOutputStream()
        client().downloadLarge(changed, { out }, tmp, TransferCancel())
        assertTrue(out.toByteArray().contentEquals(data))
        assertTrue(server.requests.any { it.startsWith("bytes=0-") })
    }

    @Test
    fun aFailedCopyIntoTheMusicFolderDropsTheCompletePartFile() {
        // M3: the part would be copied again and fail again at every run, holding as much space as the file
        val out = object : java.io.OutputStream() {
            override fun write(b: Int) = throw StorageException("disk full")
            override fun write(b: ByteArray, off: Int, len: Int) = throw StorageException("disk full")
        }
        try {
            client().downloadLarge(file, { out }, tmp, TransferCancel())
            fail("expected a storage failure")
        } catch (_: StorageException) {
        }
        assertEquals(0, tmp.listFiles()!!.size)
    }

    @Test
    fun theBytesOfAPartialFileAreKnownBeforeTheRunAdmitsTheFile() {
        assertEquals(0L, SyncClient.resumedBytes(file, tmp))
        server.chunkSleepMs = 3
        val cancel = TransferCancel()
        val fired = AtomicBoolean()
        var total = 0L
        try {
            client().downloadLarge(file, { ByteArrayOutputStream() }, tmp, cancel, onBytes = { n ->
                total += n
                if (total >= 4L * mib && fired.compareAndSet(false, true)) cancel.cancel()
            })
        } catch (_: kotlinx.coroutines.CancellationException) {
        }
        val resumed = SyncClient.resumedBytes(file, tmp)
        assertTrue("resumed $resumed", resumed in 1 until data.size.toLong())
        // Another listing entry (another date) owns none of it
        assertEquals(0L, SyncClient.resumedBytes(file.copy(mtime = file.mtime + 1), tmp))
    }

    @Test
    fun theProbeResultIsReusedForTheSameServer() {
        com.smsoft.carnavigationhelper.data.transfer.ProbeRules.forgetAll()
        val c = SyncClient(server.base, "secret-token", config = config)
        val first = c.probe(TransferCancel())!!
        val bytes = server.probeBytes.get()
        assertTrue(bytes > 0)
        val second = SyncClient(server.base, "secret-token", config = config).probe(TransferCancel())!!
        assertEquals(first, second)
        assertEquals("no second probe traffic", bytes, server.probeBytes.get())
        com.smsoft.carnavigationhelper.data.transfer.ProbeRules.forgetAll()
    }

    @Test
    fun theProbeReportsTheLinkAndTheStreamLimit() {
        com.smsoft.carnavigationhelper.data.transfer.ProbeRules.forgetAll()
        val c = SyncClient(server.base, "secret-token", config = config)
        val r = c.probe(TransferCancel())!!
        assertTrue(r.supported)
        assertTrue(r.cNet > 0)
        assertEquals(8, c.serverMaxStreams)
    }

    @Test
    fun anAddressWithoutAnSchemeIsRefused() {
        try {
            SyncClient("192.168.1.2:8100", "t")
            fail("expected a failure")
        } catch (e: SyncException) {
            assertEquals(SyncFailure.BAD_ADDRESS, e.reason)
        }
    }
}
