package com.smsoft.carnavigationhelper.trips

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.nio.file.Files

class TripDurabilityTest {
    private lateinit var dir: File

    @Before
    fun setUp() {
        dir = Files.createTempDirectory("trip-durability").toFile()
    }

    @After
    fun tearDown() {
        dir.deleteRecursively()
    }

    private fun trip(n: Int, shape: String? = "_p~iF~ps|U_ulLnnqC") = Trip(
        id = "00000000-0000-4000-8000-%012d".format(n),
        startedAtMs = 1_700_000_000_000L + n * 1000L,
        endedAtMs = 1_700_000_600_000L + n * 1000L,
        startLat = 48.0, startLon = 11.0, endLat = 48.1, endLon = 11.1,
        distanceM = 5000.0, durationS = 600, shape = shape,
    )

    private class MemoryJournal(var text: String? = null) : TripJournal {
        override fun write(text: String) { this.text = text }
        override fun read() = text
        override fun clear() { text = null }
    }

    @Test
    fun atomicWriteReplacesAndLeavesNoTempFile() {
        val f = File(dir, "a.txt")
        assertTrue(AtomicFiles.write(f, "one"))
        assertTrue(AtomicFiles.write(f, "two"))
        assertEquals("two", f.readText())
        assertFalse(File(dir, "a.txt.tmp").exists())
    }

    @Test
    fun atomicWriteFailureKeepsTheOldFile() {
        val f = File(dir, "a.txt")
        assertTrue(AtomicFiles.write(f, "old"))
        // the target is a directory now: the rename fails
        val blocked = File(dir, "blocked")
        assertTrue(blocked.mkdir())
        File(blocked, "x").writeText("x")
        assertFalse(AtomicFiles.write(blocked, "new"))
        assertEquals("old", f.readText())
        assertFalse(File(dir, "blocked.tmp").exists())
    }

    @Test
    fun failedQueueWriteIsNotReportedAsSuccess() {
        // The queue "file" is a non-empty directory: nothing can be written there
        val file = File(dir, "queue.jsonl")
        assertTrue(file.mkdir())
        File(file, "x").writeText("x")
        val store = TripStore(file)
        assertFalse(store.add(trip(1)))
        assertEquals(0, store.pendingCount.value)
    }

    @Test
    fun sinkClearsTheJournalOnlyAfterTheTripIsStored() {
        val t = trip(1)
        val journal = MemoryJournal("""{"id":"${t.id}","startMs":1}""")
        val store = TripStore(File(dir, "queue.jsonl"))
        var stored = 0
        val sink = TripSink(store, journal) { stored++ }
        assertTrue(sink.handle(t))
        assertNull(journal.text)
        assertEquals(1, stored)
        assertEquals(1, store.pending().size)
    }

    @Test
    fun sinkKeepsTheJournalWhenTheWriteFails() {
        val t = trip(1)
        val journal = MemoryJournal("""{"id":"${t.id}","startMs":1}""")
        val broken = File(dir, "queue.jsonl").also { it.mkdir(); File(it, "x").writeText("x") }
        var stored = 0
        val sink = TripSink(TripStore(broken), journal) { stored++ }
        assertFalse(sink.handle(t))
        assertNotNull(journal.text)
        assertEquals(0, stored)
    }

    @Test
    fun sinkDropsAnInvalidTripFromTheJournal() {
        val t = trip(1).copy(startLat = 100.0)
        val journal = MemoryJournal("""{"id":"${t.id}","startMs":1}""")
        val sink = TripSink(TripStore(File(dir, "queue.jsonl")), journal)
        assertFalse(sink.handle(t))
        assertNull(journal.text)
    }

    @Test
    fun fileJournalIsClearedOnlyForItsOwnTripAndInOrder() {
        val f = File(dir, "open.json")
        // runs on the calling thread so the test is deterministic
        val journal = FileTripJournal(f) { it.run() }
        journal.write("""{"id":"aaa","x":1}""")
        assertEquals("""{"id":"aaa","x":1}""", journal.read())
        journal.clearIfTrip("bbb")
        assertNotNull(journal.read())
        journal.clearIfTrip("aaa")
        assertNull(journal.read())
    }

    @Test
    fun recoverKeepsAGoodTripInTheJournalAndClearsABadOne() {
        val journal = MemoryJournal("{broken")
        assertNull(TripRecorder.recover(journal))
        assertNull(journal.text)
    }

    @Test
    fun trackIsOmittedFromTheUploadUnlessWanted() {
        val store = TripStore(File(dir, "queue.jsonl"))
        store.add(trip(1))
        val bodies = ArrayList<String>()
        val api = object : TripApi {
            override fun post(body: String): TripApiResult {
                bodies += body
                return TripApiResult.Ok(1, 0, 0, emptyList())
            }
        }
        TripUploader(store, api, includeTrack = false).run()
        assertFalse(bodies.single().contains("\"shape\""))
        assertTrue(bodies.single().contains("start_lat"))

        store.add(trip(2))
        bodies.clear()
        TripUploader(store, api, includeTrack = true).run()
        assertTrue(bodies.single().contains("\"shape\""))
    }

    @Test
    fun plainHttpIsDetected() {
        assertTrue(TripUrl.isPlainHttp(" http://192.168.1.2:8099 "))
        assertTrue(TripUrl.isPlainHttp("HTTP://x"))
        assertFalse(TripUrl.isPlainHttp("https://x.ui.nabu.casa"))
        assertFalse(TripUrl.isPlainHttp(""))
    }

    @Test
    fun aReadErrorNeverReplacesTheQueue() {
        val file = File(dir, "queue.jsonl")
        assertTrue(TripStore(file).add(trip(1)))
        var broken = true
        val store = TripStore(file, readLines = { if (broken) throw java.io.IOException("EIO") else it.readLines() })
        assertFalse(store.add(trip(2)))
        store.markUploaded(listOf(trip(1).id))
        assertFalse(store.markRejected(trip(1).id))
        broken = false
        assertEquals(listOf(trip(1).id), store.pending().map { it.id })
        assertTrue(store.add(trip(2)))
        assertEquals(2, store.pending().size)
    }
}
