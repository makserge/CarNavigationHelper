package com.smsoft.carnavigationhelper.data.transfer

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.io.RandomAccessFile
import java.nio.file.Files
import java.util.Random

class TransferModelsTest {
    private lateinit var dir: File

    @Before
    fun setUp() {
        dir = Files.createTempDirectory("models").toFile()
    }

    @After
    fun tearDown() {
        TransferLog.reset()
        dir.deleteRecursively()
    }

    // ---- RangeMap ----

    @Test
    fun rangeMapMergesTouchingAndOverlappingRanges() {
        val m = RangeMap()
        assertEquals(10L, m.add(0, 10))
        assertEquals(10L, m.add(20, 30))
        assertEquals(10L, m.add(10, 20))
        assertEquals("0-30", m.encode())
        assertEquals(0L, m.add(5, 25))
        assertEquals(30L, m.total())
        assertEquals(30L, m.prefix())
        assertTrue(m.isComplete(30))
    }

    @Test
    fun rangeMapCountsOnlyNewBytesOfAnOverlap() {
        val m = RangeMap()
        m.add(10, 20)
        assertEquals(5L, m.add(15, 25))
        assertEquals("10-25", m.encode())
        assertEquals(10L, m.add(0, 15))
        assertEquals(25L, m.total())
    }

    @Test
    fun rangeMapMissingAndPrefix() {
        val m = RangeMap()
        m.add(0, 100)
        m.add(300, 400)
        assertEquals(100L, m.prefix())
        assertEquals(listOf(100L until 300L, 400L until 1000L), m.missing(1000))
        assertEquals(listOf(100L until 300L), m.missing(300))
        m.clip(350)
        assertEquals("0-100,300-350", m.encode())
        m.clear()
        assertEquals(0L, m.prefix())
        assertEquals(listOf(0L until 10L), m.missing(10))
    }

    @Test
    fun rangeMapTextRoundTrip() {
        val m = RangeMap()
        m.add(0, 1_048_576)
        m.add(3_000_000, 4_000_000)
        val back = RangeMap.decode(m.encode())!!
        assertEquals(m.encode(), back.encode())
        assertNull(RangeMap.decode("0-x"))
        assertNull(RangeMap.decode("5-3"))
        assertTrue(RangeMap.decode("")!!.isEmpty)
    }

    @Test
    fun rangeMapSurvivesConcurrentWriters() {
        val m = RangeMap()
        val threads = (0 until 8).map { t ->
            Thread { for (i in 0 until 500) { val at = (i * 8 + t) * 100L; m.add(at, at + 100) } }
        }
        threads.forEach { it.start() }
        threads.forEach { it.join() }
        assertEquals(8 * 500 * 100L, m.total())
        assertEquals("0-400000", m.encode())
    }

    // ---- RangeMeta and the older PartMeta format ----

    @Test
    fun metaRoundTripKeepsRangesAndTheContiguousPrefixAsSynced() {
        val ranges = RangeMap().also { it.add(0, 500); it.add(900, 1000) }
        val text = RangeMeta("ABCD", 2000, "\"e1\"", "Mon", ranges).encode()
        assertTrue("synced=500" in text)
        val back = RangeMeta.decode(text)!!
        assertEquals("abcd", back.identity)
        assertEquals(2000L, back.size)
        assertEquals("\"e1\"", back.etag)
        assertEquals("0-500,900-1000", back.ranges!!.encode())
        assertEquals(500L, back.synced)
    }

    @Test
    fun anOldMetaFileWithOnlySyncedBecomesOneRange() {
        val back = RangeMeta.decode("sha256=ab\nsize=100\nsynced=40\n")!!
        assertNull(back.ranges)
        assertEquals("0-40", back.doneRanges().encode())
    }

    @Test
    fun theOldReaderStillUnderstandsANewMetaFile() {
        val text = RangeMeta("abc", 100, "\"e\"", null, RangeMap().also { it.add(0, 30) }).encode()
        val old = com.smsoft.carnavigationhelper.data.maps.PartMeta.decode(text)!!
        assertEquals("abc", old.sha256)
        assertEquals(100L, old.size)
        assertEquals(30L, old.synced)
        assertEquals("\"e\"", old.etag)
    }

    // ---- FrontierHasher ----

    @Test
    fun segmentsFinishedOutOfOrderGiveTheSameDigestAsAStraightRead() {
        val size = 5 * 1024 * 1024 + 123
        val data = ByteArray(size).also { Random(5).nextBytes(it) }
        val file = File(dir, "x.part")
        val map = RangeMap()
        val hasher = FrontierHasher(file, map, size.toLong())
        RandomAccessFile(file, "rw").use { raf ->
            raf.setLength(size.toLong())
            hasher.start()
            val block = 256 * 1024
            val order = (0 until (size + block - 1) / block).shuffled(Random(9))
            for (i in order) {
                val from = i * block
                val to = minOf(size, from + block)
                raf.seek(from.toLong())
                raf.write(data, from, to - from)
                map.add(from.toLong(), to.toLong())
                hasher.signal()
            }
        }
        assertEquals(FakeServer.sha(data), hasher.await(10_000))
    }

    @Test
    fun theHasherReadsAResumedPrefixFromTheDisk() {
        val data = ByteArray(2_000_000).also { Random(6).nextBytes(it) }
        val file = File(dir, "y.part")
        file.writeBytes(data)
        val map = RangeMap().also { it.add(0, data.size.toLong()) }
        val hasher = FrontierHasher(file, map, data.size.toLong())
        hasher.start()
        assertEquals(FakeServer.sha(data), hasher.await(10_000))
    }

    @Test
    fun aHasherThatNeverStartedAnswersNull() {
        assertNull(FrontierHasher(File(dir, "z"), RangeMap(), 10).await(100))
    }

    // ---- SpeedWindow and the progress model ----

    @Test
    fun speedIsBytesOverTheWindowAndNullForTheFirstFewHundredMs() {
        val w = SpeedWindow()
        w.add(0, 0)
        assertNull(w.bytesPerSecond())
        w.add(1000, 1_000_000)
        assertNull(w.bytesPerSecond())
        w.add(2000, 3_000_000)
        assertEquals(1_500_000.0, w.bytesPerSecond()!!, 1.0)
    }

    @Test
    fun theWindowForgetsSamplesOlderThanFifteenSeconds() {
        val w = SpeedWindow()
        w.add(0, 0)
        w.add(5_000, 50_000_000)
        // then it crawls: 1 MB per second for 30 s
        for (s in 1..30) w.add(5_000L + s * 1000, 50_000_000L + s * 1_000_000L)
        assertEquals(1_000_000.0, w.bytesPerSecond()!!, 1.0)
    }

    @Test
    fun etaIsBytesLeftOverSpeedAndNullWithoutSpeed() {
        assertEquals(11L, SpeedWindow.etaSeconds(1_000_000, 100_000.0))
        assertNull(SpeedWindow.etaSeconds(1_000_000, null))
        assertNull(SpeedWindow.etaSeconds(1_000_000, 0.5))
        assertEquals(0L, SpeedWindow.etaSeconds(0, 100.0))
    }

    @Test
    fun trackerReportsBytesAcrossAllFilesAndSpeedAndEta() {
        var now = 0L
        val t = TransferTracker(clock = { now }, autoTick = false)
        t.begin(TransferPhase.COPYING, filesTotal = 3, bytesTotal = 30_000_000, known = true, baseBytes = 1_000_000)
        t.setStreams(2)
        t.setCurrentFiles(listOf("A/1.mp3", "A/2.mp3"))
        t.setCeiling(5_000_000.0)
        now = 2_000
        t.addBytes(4_000_000)
        t.tick()
        val p = t.progress.value!!
        assertEquals(TransferPhase.COPYING, p.phase)
        assertEquals(3, p.filesTotal)
        assertEquals(30_000_000L, p.bytesTotal)
        assertTrue(p.bytesDone in 4_900_000..5_000_000)
        assertEquals(2_000_000.0, p.bytesPerSecond!!, 100_000.0)
        assertNotNull(p.etaSeconds)
        assertEquals(2, p.streams)
        assertEquals(listOf("A/1.mp3", "A/2.mp3"), p.currentFiles)
        assertEquals(5_000_000.0, p.ceilingBytesPerSecond!!, 1.0)
        assertTrue(p.fraction!! > 0.15f)
        t.fileFinished()
        t.end(TransferPhase.DONE)
        val end = t.progress.value!!
        assertEquals(TransferPhase.DONE, end.phase)
        assertEquals(1, end.filesDone)
        assertEquals(0, end.streams)
        assertNull(end.bytesPerSecond)
    }

    @Test
    fun unknownTotalsGiveNoFractionAndNoEta() {
        var now = 0L
        val t = TransferTracker(clock = { now }, autoTick = false)
        t.begin(TransferPhase.COPYING, 2, 0, known = false)
        now = 3_000
        t.addBytes(3_000_000)
        t.tick()
        val p = t.progress.value!!
        assertNull(p.fraction)
        assertNull(p.etaSeconds)
        assertFalse(p.bytesTotalKnown)
    }

    @Test
    fun trackerEmitsNothingForTinyChanges() {
        var now = 0L
        val t = TransferTracker(clock = { now }, autoTick = false)
        t.begin(TransferPhase.COPYING, 1, 1_000_000, true)
        val first = t.progress.value
        t.addBytes(100)
        t.tick()
        assertEquals(first?.bytesDone, t.progress.value?.bytesDone)
    }

    @Test
    fun allBytesCopiedAreReportedExactlyWhileTheRunStillChecksTheFiles() {
        val total = 3_672_178_123L // not a multiple of 16 KiB
        val t = TransferTracker(clock = { 0L }, autoTick = false)
        t.begin(TransferPhase.COPYING, 300, total, true, baseBytes = total - 20_000)
        // Still copying: rounded down
        assertTrue(t.progress.value!!.bytesDone <= total - 20_000)
        t.addBytes(20_000)
        t.setPhase(TransferPhase.VERIFYING)
        val p = t.progress.value!!
        assertEquals(total, p.bytesDone)
        assertEquals(1f, p.fraction!!, 0f)
        t.setPhase(TransferPhase.FINISHING)
        assertEquals(total, t.progress.value!!.bytesDone)
    }

    @Test
    fun theHubHasOneFlowPerKindOfTransfer() {
        assertNotNull(TransferHub.musicProgress)
        assertNotNull(TransferHub.regionProgress)
    }

    // ---- the ring log ----

    @Test
    fun theRingLogWritesLinesAndRotates() {
        var lines = 0
        TransferLog.logcat = { _, _ -> lines++ }
        TransferLog.install(dir)
        TransferLog.log("t", "hello")
        assertEquals(1, lines)
        assertTrue(TransferLog.tail().single().endsWith("[t] hello"))
        val big = "x".repeat(1000)
        repeat(400) { TransferLog.log("t", big) }
        assertTrue(File(dir, TransferLog.FILE_NAME + ".1").isFile)
        assertTrue(File(dir, TransferLog.FILE_NAME).length() <= TransferLog.MAX_FILE_BYTES + 2000)
        assertTrue(TransferLog.tail(10).size == 10)
    }

    @Test
    fun theLogNeverThrows() {
        TransferLog.logcat = { _, _ -> error("boom") }
        TransferLog.log("t", "x")
    }
}
