package com.smsoft.carnavigationhelper.data.usb

import com.smsoft.carnavigationhelper.data.maps.PartMeta
import com.smsoft.carnavigationhelper.data.maps.RegionStore
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import java.io.File
import java.security.MessageDigest
import java.util.zip.GZIPOutputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

// The import engine on tiny files: copy with the SHA-256 computed on the way, resume, atomic replace, space, cancel
class UsbImporterTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private lateinit var pack: File
    private lateinit var maps: File
    private lateinit var routing: File
    private lateinit var places: File
    private lateinit var chargers: File
    private val changes = AtomicInteger()

    @Before
    fun setUp() {
        pack = tmp.newFolder("carnav-update")
        maps = tmp.newFolder("maps")
        routing = tmp.newFolder("routing")
        places = tmp.newFolder("places")
        chargers = tmp.newFolder("chargers")
    }

    private fun dirs(kind: UsbKind): File = when (kind) {
        UsbKind.MAP -> maps
        UsbKind.ROUTING -> routing
        UsbKind.PLACES -> places
        UsbKind.CHARGERS -> chargers
    }

    private fun sha(data: ByteArray) = MessageDigest.getInstance("SHA-256").digest(data).joinToString("") { "%02x".format(it) }

    private fun data(size: Int, seed: Int) = ByteArray(size) { (it * seed + seed).toByte() }

    // Writes the file on the "stick" and returns the item for it
    private fun stick(kind: UsbKind, id: String, file: String, bytes: ByteArray, version: String = "2026-11-19", hash: String = sha(bytes)): UsbItem {
        val item = UsbItem(kind, id, version, file, bytes.size.toLong(), hash)
        dir(item).also { it.mkdirs() }.resolve(file).writeBytes(bytes)
        return item
    }

    // The folder of the item on the "stick": carnav-update/<regionId> or .resources/chargers
    private fun dir(item: UsbItem): File = File(pack, item.folder)

    private fun importer(
        free: Long = Long.MAX_VALUE,
        buffer: Int = 1024,
        sync: Long = 2048,
    ) = UsbImporter(
        dirs = ::dirs,
        freeSpace = { free },
        onChanged = { changes.incrementAndGet() },
        bufferSize = buffer,
        syncEveryBytes = sync,
        progressIntervalMs = 0,
        reserveBytes = 0,
    )

    private fun run(importer: UsbImporter, items: List<UsbItem>, listener: UsbImporter.Listener = object : UsbImporter.Listener {}): List<UsbItemOutcome> =
        (runBlocking { importer.import(pack, items, listener) } as UsbImporter.Run.Done).outcomes

    private fun leftovers(dir: File) = dir.list().orEmpty().filter { it.contains(".part") }

    @Test
    fun copiesTheFileUnderItsNameAndLeavesNoPartFiles() {
        val bytes = data(10_000, 3)
        val item = stick(UsbKind.MAP, "oberpfalz", "oberpfalz.pmtiles", bytes)
        val events = ArrayList<String>()
        val outcomes = run(importer(), listOf(item), object : UsbImporter.Listener {
            override fun onItemStart(index: Int, item: UsbItem) { events.add("start") }
            override fun onProgress(progress: UsbProgress) { events.add("progress") }
            override fun onItemInstalled(item: UsbItem) { events.add("installed") }
        })
        assertEquals(UsbItemResult.Installed, outcomes.single().result)
        assertEquals(sha(bytes), sha(File(maps, "oberpfalz.pmtiles").readBytes()))
        assertEquals(emptyList<String>(), leftovers(maps))
        assertEquals(1, changes.get())
        assertEquals("start", events.first())
        assertEquals("installed", events.last())
        assertTrue(events.count { it == "progress" } >= 2)
    }

    @Test
    fun everyKindGoesToItsFolderWithTheNormalName() {
        val items = listOf(
            stick(UsbKind.MAP, "oberpfalz", "oberpfalz.pmtiles", data(3000, 3)),
            stick(UsbKind.PLACES, "oberpfalz", "oberpfalz-places.sqlite", data(3000, 5)),
            stick(UsbKind.ROUTING, "germany", "germany-0123456789abcdef-tiles.tar", data(3000, 7)),
            stick(UsbKind.CHARGERS, "chargers-de.sqlite", "chargers-de.sqlite", data(3000, 9), version = ""),
        )
        val outcomes = run(importer(), items)
        assertTrue(outcomes.all { it.result == UsbItemResult.Installed })
        assertTrue(File(maps, "oberpfalz.pmtiles").isFile)
        assertTrue(File(places, "oberpfalz-places.sqlite").isFile)
        assertTrue(File(routing, "germany-0123456789abcdef-tiles.tar").isFile)
        assertTrue(File(chargers, "chargers-de.sqlite").isFile)
    }

    @Test
    fun aHashMismatchKeepsTheOldFileAndDeletesThePart() {
        val old = data(2000, 11)
        File(maps, "oberpfalz.pmtiles").writeBytes(old)
        val bytes = data(10_000, 3)
        val item = stick(UsbKind.MAP, "oberpfalz", "oberpfalz.pmtiles", bytes, hash = sha(data(10_000, 4)))
        val outcomes = run(importer(), listOf(item))
        assertEquals(UsbItemResult.Failed(UsbImportError.HashMismatch), outcomes.single().result)
        assertEquals(sha(old), sha(File(maps, "oberpfalz.pmtiles").readBytes()))
        assertEquals(emptyList<String>(), leftovers(maps))
        assertEquals(0, changes.get())
    }

    @Test
    fun aVerifiedFileReplacesTheOldOneAtomically() {
        File(maps, "oberpfalz.pmtiles").writeBytes(data(2000, 11))
        val bytes = data(7000, 3)
        val item = stick(UsbKind.MAP, "oberpfalz", "oberpfalz.pmtiles", bytes)
        // while copying, the old file is still whole
        var oldSeen = true
        run(importer(), listOf(item), object : UsbImporter.Listener {
            override fun onProgress(progress: UsbProgress) {
                oldSeen = oldSeen && File(maps, "oberpfalz.pmtiles").length() == 2000L
            }
        })
        assertTrue(oldSeen)
        assertEquals(sha(bytes), sha(File(maps, "oberpfalz.pmtiles").readBytes()))
    }

    @Test
    fun aMissingSourceFileOrAWrongSizeFailsTheItemOnly() {
        val ok = stick(UsbKind.MAP, "oberpfalz", "oberpfalz.pmtiles", data(3000, 3))
        val missing = UsbItem(UsbKind.PLACES, "oberpfalz", "1", "oberpfalz-places.sqlite", 100, "a".repeat(64))
        val bytes = data(3000, 5)
        File(pack, "oberbayern").mkdirs()
        File(pack, "oberbayern/oberbayern.pmtiles").writeBytes(bytes)
        val shortFile = UsbItem(UsbKind.MAP, "oberbayern", "1", "oberbayern.pmtiles", 4000, sha(bytes))
        val outcomes = run(importer(), listOf(missing, shortFile, ok)).associate { it.item.id + it.item.kind to it.result }
        assertEquals(UsbItemResult.Failed(UsbImportError.SourceMissing), outcomes["oberpfalz" + UsbKind.PLACES])
        assertEquals(UsbItemResult.Failed(UsbImportError.SourceBadSize), outcomes["oberbayern" + UsbKind.MAP])
        assertEquals(UsbItemResult.Installed, outcomes["oberpfalz" + UsbKind.MAP])
        assertFalse(File(maps, "oberbayern.pmtiles").exists())
    }

    @Test
    fun partialSuccessReportsEveryItemAndRecordsOnlyTheInstalledOnes() {
        val good = stick(UsbKind.MAP, "oberpfalz", "oberpfalz.pmtiles", data(5000, 3))
        val bad = stick(UsbKind.PLACES, "oberpfalz", "oberpfalz-places.sqlite", data(5000, 5), hash = "f".repeat(64))
        val installed = ArrayList<String>()
        val failed = ArrayList<String>()
        val outcomes = run(importer(), listOf(bad, good), object : UsbImporter.Listener {
            override fun onItemInstalled(item: UsbItem) { installed.add(item.key) }
            override fun onItemFailed(item: UsbItem, error: UsbImportError) { failed.add(item.key + ":" + error) }
        })
        assertEquals(2, outcomes.size)
        assertEquals(listOf("map:oberpfalz"), installed)
        assertEquals(listOf("places:oberpfalz:" + UsbImportError.HashMismatch), failed)
        assertTrue(File(maps, "oberpfalz.pmtiles").isFile)
        assertFalse(File(places, "oberpfalz-places.sqlite").exists())
    }

    @Test
    fun anUnsafeNameIsRefusedEvenWhenTheManifestCheckWasSkipped() {
        val evil = UsbItem(UsbKind.MAP, "oberpfalz", "1", "../oberpfalz.pmtiles", 10, "a".repeat(64))
        val outcome = run(importer(), listOf(evil)).single()
        assertEquals(UsbItemResult.Failed(UsbImportError.UnsafeName), outcome.result)
        assertFalse(File(maps, "oberpfalz.pmtiles").exists())
    }

    @Test
    fun notEnoughSpaceFailsBeforeAnythingIsWrittenAndKeepsTheOldFile() {
        val old = data(1000, 11)
        File(maps, "oberpfalz.pmtiles").writeBytes(old)
        val item = stick(UsbKind.MAP, "oberpfalz", "oberpfalz.pmtiles", data(10_000, 3))
        val outcome = run(importer(free = 9_999), listOf(item)).single()
        val failure = (outcome.result as UsbItemResult.Failed).error as UsbImportError.NotEnoughSpace
        assertEquals(10_000L, failure.neededBytes)
        assertEquals(emptyList<String>(), leftovers(maps))
        assertEquals(sha(old), sha(File(maps, "oberpfalz.pmtiles").readBytes()))
        // exactly enough is enough
        assertEquals(UsbItemResult.Installed, run(importer(free = 10_000), listOf(item)).single().result)
    }

    @Test
    fun theReserveIsPartOfTheSpaceCheck() {
        val item = stick(UsbKind.MAP, "oberpfalz", "oberpfalz.pmtiles", data(10_000, 3))
        val withReserve = UsbImporter(::dirs, freeSpace = { 10_000 }, onChanged = {}, reserveBytes = 50L * 1024 * 1024)
        val outcome = runBlocking { withReserve.import(pack, listOf(item)) } as UsbImporter.Run.Done
        assertTrue((outcome.outcomes.single().result as UsbItemResult.Failed).error is UsbImportError.NotEnoughSpace)
    }

    // Cancels the import (as the cancel button does) once this many bytes of the item are copied
    private fun cancelAfter(bytes: Long, job: () -> Job?) = object : UsbImporter.Listener {
        override fun onProgress(progress: UsbProgress) {
            if (progress.itemBytesDone >= bytes) job()?.cancel()
        }
    }

    private fun interrupt(item: UsbItem, after: Long) {
        runBlocking {
            var launched: Job? = null
            launched = launch(Dispatchers.Default) { importer().import(pack, listOf(item), cancelAfter(after) { launched }) }
            launched!!.join()
        }
    }

    @Test
    fun cancelKeepsThePartFileAndTheOldFile() {
        val old = data(1000, 11)
        File(maps, "oberpfalz.pmtiles").writeBytes(old)
        val item = stick(UsbKind.MAP, "oberpfalz", "oberpfalz.pmtiles", data(20_000, 3))
        interrupt(item, after = 5_000)
        val part = RegionStore.partFile(maps, "oberpfalz.pmtiles")
        assertTrue(part.isFile)
        assertTrue(part.length() in 5_000..20_000)
        val meta = PartMeta.decode(RegionStore.metaFile(maps, "oberpfalz.pmtiles").readText())!!
        assertEquals(item.sha256, meta.sha256)
        assertEquals(part.length(), meta.synced!!)
        assertEquals(sha(old), sha(File(maps, "oberpfalz.pmtiles").readBytes()))
        assertEquals(0, changes.get())
    }

    @Test
    fun anInterruptedCopyIsResumedFromThePartFile() {
        // the part file must be longer than the margin ResumeRules uses without a meta file: here the meta file is there
        val bytes = data(30_000, 3)
        val item = stick(UsbKind.MAP, "oberpfalz", "oberpfalz.pmtiles", bytes)
        interrupt(item, after = 12_000)
        val partLength = RegionStore.partFile(maps, "oberpfalz.pmtiles").length()
        assertTrue(partLength in 12_000 until 30_000)
        val firstProgress = ArrayList<Long>()
        val outcome = run(importer(), listOf(item), object : UsbImporter.Listener {
            override fun onProgress(progress: UsbProgress) { firstProgress.add(progress.itemBytesDone) }
        }).single()
        assertEquals(UsbItemResult.Installed, outcome.result)
        assertEquals(sha(bytes), sha(File(maps, "oberpfalz.pmtiles").readBytes()))
        assertEquals(emptyList<String>(), leftovers(maps))
        // the verified prefix is reported as already done: the resume did not start at zero
        assertTrue(firstProgress.any { it >= partLength })
    }

    @Test
    fun aDamagedPartFileIsDetectedAndTheCopyStartsAgain() {
        val bytes = data(30_000, 3)
        val item = stick(UsbKind.MAP, "oberpfalz", "oberpfalz.pmtiles", bytes)
        interrupt(item, after = 12_000)
        val part = RegionStore.partFile(maps, "oberpfalz.pmtiles")
        // garbage inside the part that the meta file claims is on the disk
        val damaged = part.readBytes()
        damaged[500] = (damaged[500] + 1).toByte()
        part.writeBytes(damaged)
        val outcome = run(importer(), listOf(item)).single()
        assertEquals(UsbItemResult.Installed, outcome.result)
        assertEquals(sha(bytes), sha(File(maps, "oberpfalz.pmtiles").readBytes()))
    }

    @Test
    fun aPartFileOfAnotherPackIsNotContinued() {
        val first = data(30_000, 3)
        val item1 = stick(UsbKind.MAP, "oberpfalz", "oberpfalz.pmtiles", first)
        interrupt(item1, after = 12_000)
        // the stick now holds another version of the file (other bytes, other hash)
        val second = data(30_000, 5)
        val item2 = stick(UsbKind.MAP, "oberpfalz", "oberpfalz.pmtiles", second, version = "2026-12-01")
        val outcome = run(importer(), listOf(item2)).single()
        assertEquals(UsbItemResult.Installed, outcome.result)
        assertEquals(sha(second), sha(File(maps, "oberpfalz.pmtiles").readBytes()))
    }

    @Test
    fun aCompletePartFileIsOnlyVerifiedAndInstalled() {
        val bytes = data(9_000, 3)
        val item = stick(UsbKind.MAP, "oberpfalz", "oberpfalz.pmtiles", bytes)
        // an earlier run copied everything but died before the rename
        RegionStore.partFile(maps, "oberpfalz.pmtiles").writeBytes(bytes)
        RegionStore.metaFile(maps, "oberpfalz.pmtiles").writeText(PartMeta(item.sha256, item.bytes, synced = item.bytes).encode())
        assertEquals(UsbItemResult.Installed, run(importer(), listOf(item)).single().result)
        assertEquals(sha(bytes), sha(File(maps, "oberpfalz.pmtiles").readBytes()))
    }

    @Test
    fun aSecondImportWhileOneRunsIsRefused() {
        val item = stick(UsbKind.MAP, "oberpfalz", "oberpfalz.pmtiles", data(10_000, 3))
        val started = CompletableDeferred<Unit>()
        val release = CountDownLatch(1)
        val other = importer()
        val result = runBlocking {
            val first = launch(Dispatchers.Default) {
                importer().import(pack, listOf(item), object : UsbImporter.Listener {
                    override fun onProgress(progress: UsbProgress) {
                        started.complete(Unit)
                        release.await(10, TimeUnit.SECONDS)
                    }
                })
            }
            started.await()
            val second = other.import(pack, listOf(item))
            release.countDown()
            first.join()
            second
        }
        assertEquals(UsbImporter.Run.Busy, result)
        assertTrue(File(maps, "oberpfalz.pmtiles").isFile)
    }

    @Test
    fun theSharedRoutingFileIsInstalledOnceUnderItsFileName() {
        val bytes = data(8_000, 7)
        val item = stick(UsbKind.ROUTING, "germany", "germany-0123456789abcdef-tiles.tar", bytes)
        assertEquals(UsbItemResult.Installed, run(importer(), listOf(item)).single().result)
        // the same item again: replaced in place, still one file
        assertEquals(UsbItemResult.Installed, run(importer(), listOf(item)).single().result)
        assertEquals(listOf("germany-0123456789abcdef-tiles.tar"), routing.list().orEmpty().toList())
    }

    @Test
    fun progressReportsBytesSpeedAndTheWholeImport() {
        val a = stick(UsbKind.MAP, "aa", "aa.pmtiles", data(6_000, 3))
        val b = stick(UsbKind.MAP, "bb", "bb.pmtiles", data(4_000, 5))
        val seen = ArrayList<UsbProgress>()
        run(importer(), listOf(a, b), object : UsbImporter.Listener {
            override fun onProgress(progress: UsbProgress) { seen.add(progress) }
        })
        assertTrue(seen.all { it.totalBytes == 10_000L && it.itemCount == 2 })
        assertEquals(10_000L, seen.maxOf { it.totalBytesDone })
        assertEquals(setOf(0, 1), seen.map { it.itemIndex }.toSet())
        assertTrue(seen.any { it.verifying })
    }

    // Compressed items (format 2): one gzip stream split into tiny numbered parts on the stick

    private fun gzip(bytes: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        GZIPOutputStream(out).use { it.write(bytes) }
        return out.toByteArray()
    }

    // Data that compresses to about half: many parts of partSize bytes
    private fun halfRandom(size: Int, seed: Long): ByteArray {
        val random = java.util.Random(seed)
        return ByteArray(size) { (random.nextInt(16) + 'a'.code).toByte() }
    }

    // Writes the stored object [stored] cut into parts of partSize bytes (one unnumbered file when it fits)
    private fun storeParts(folder: File, stored: String, data: ByteArray, partSize: Int): List<UsbPart> {
        folder.mkdirs()
        val parts = ArrayList<UsbPart>()
        var offset = 0
        val count = (data.size + partSize - 1) / partSize
        while (offset < data.size) {
            val chunk = data.copyOfRange(offset, minOf(data.size, offset + partSize))
            val name = if (count == 1) stored else UsbLimits.partName(stored, parts.size)
            File(folder, name).writeBytes(chunk)
            parts.add(UsbPart(name, chunk.size.toLong(), sha(chunk)))
            offset += chunk.size
        }
        return parts
    }

    // The item with the gzip form of [bytes] on the "stick" (installed size and hash of the plain bytes)
    private fun stickCompressed(
        kind: UsbKind,
        id: String,
        file: String,
        bytes: ByteArray,
        partSize: Int = 1000,
        gz: ByteArray = gzip(bytes),
        installedBytes: Long = bytes.size.toLong(),
        storedSha: String? = null,
    ): UsbItem {
        val stored = UsbLimits.storedName(UsbLimits.plainName(kind) ?: file, UsbLimits.GZIP)
        val parts = storeParts(File(pack, id), stored, gz, partSize)
        val storage = UsbStorage(UsbLimits.GZIP, gz.size.toLong(), storedSha ?: sha(gz), parts)
        return UsbItem(kind, id, "2026-11-24", file, installedBytes, sha(bytes), storage)
    }

    // The item with the plain bytes on the "stick" as identity parts (a split map)
    private fun stickIdentityParts(id: String, bytes: ByteArray, partSize: Int): UsbItem {
        val parts = storeParts(File(pack, id), "map.pmtiles", bytes, partSize)
        val storage = UsbStorage(UsbLimits.IDENTITY, bytes.size.toLong(), sha(bytes), parts)
        return UsbItem(UsbKind.MAP, id, "2026-11-25", "$id.pmtiles", bytes.size.toLong(), sha(bytes), storage)
    }

    private fun parts(item: UsbItem) = item.storage.parts.map { File(dir(item), it.file) }

    @Test
    fun aCompressedItemIsUnpackedFromItsPartsAndInstalledPlain() {
        val bytes = halfRandom(60_000, 1)
        val item = stickCompressed(UsbKind.ROUTING, "germany", "germany-0123456789abcdef-tiles.tar", bytes)
        assertTrue(item.storage.parts.size > 10)
        val seen = ArrayList<UsbProgress>()
        val outcome = run(importer(buffer = 4096), listOf(item), object : UsbImporter.Listener {
            override fun onProgress(progress: UsbProgress) { seen.add(progress) }
        }).single()
        assertEquals(UsbItemResult.Installed, outcome.result)
        assertEquals(sha(bytes), sha(File(routing, "germany-0123456789abcdef-tiles.tar").readBytes()))
        // nothing compressed and no part file is left on the device; the stick is untouched
        assertEquals(listOf("germany-0123456789abcdef-tiles.tar"), routing.list().orEmpty().toList())
        assertEquals(item.storage.parts.size, dir(item).list().orEmpty().count { it.contains(".gz.") })
        // progress is in installed bytes and ends at the installed size
        assertTrue(seen.all { it.itemBytesDone <= item.bytes && it.totalBytes == item.bytes })
        assertEquals(item.bytes, seen.maxOf { it.itemBytesDone })
        assertEquals(1, changes.get())
    }

    @Test
    fun anInterruptedCompressedImportResumesAcrossAPartBoundary() {
        val bytes = halfRandom(60_000, 2)
        val item = stickCompressed(UsbKind.PLACES, "oberpfalz", "oberpfalz-places.sqlite", bytes)
        interrupt(item, after = 25_000)
        val partLength = RegionStore.partFile(places, "oberpfalz-places.sqlite").length()
        assertTrue(partLength in 25_000 until 60_000)
        val seen = ArrayList<Long>()
        val outcome = run(importer(buffer = 4096), listOf(item), object : UsbImporter.Listener {
            override fun onProgress(progress: UsbProgress) { seen.add(progress.itemBytesDone) }
        }).single()
        assertEquals(UsbItemResult.Installed, outcome.result)
        assertEquals(sha(bytes), sha(File(places, "oberpfalz-places.sqlite").readBytes()))
        assertEquals(emptyList<String>(), leftovers(places))
        // the verified prefix (unpacked again from the stick) is reported as done: the resume did not start at zero
        assertTrue(seen.any { it >= partLength })
    }

    @Test
    fun aDamagedPartFailsWithAHashMismatchAndKeepsTheOldFile() {
        val old = data(2000, 11)
        File(places, "oberpfalz-places.sqlite").writeBytes(old)
        val bytes = halfRandom(30_000, 3)
        val item = stickCompressed(UsbKind.PLACES, "oberpfalz", "oberpfalz-places.sqlite", bytes)
        val second = parts(item)[1]
        val damaged = second.readBytes()
        damaged[100] = (damaged[100] + 1).toByte()
        second.writeBytes(damaged)
        val outcome = run(importer(buffer = 4096), listOf(item)).single()
        assertEquals(UsbItemResult.Failed(UsbImportError.HashMismatch), outcome.result)
        assertEquals(sha(old), sha(File(places, "oberpfalz-places.sqlite").readBytes()))
        assertEquals(emptyList<String>(), leftovers(places))
        assertEquals(0, changes.get())
    }

    @Test
    fun aMissingOrShortPartFailsTheItem() {
        val bytes = halfRandom(30_000, 4)
        val item = stickCompressed(UsbKind.PLACES, "oberpfalz", "oberpfalz-places.sqlite", bytes)
        val third = parts(item)[2]
        val content = third.readBytes()
        third.delete()
        assertEquals(UsbItemResult.Failed(UsbImportError.SourceMissing), run(importer(), listOf(item)).single().result)
        third.writeBytes(content.copyOf(content.size - 1))
        assertEquals(UsbItemResult.Failed(UsbImportError.SourceBadSize), run(importer(), listOf(item)).single().result)
        assertFalse(File(places, "oberpfalz-places.sqlite").exists())
    }

    @Test
    fun aGzipBombStopsAtTheInstalledSize() {
        val zeros = ByteArray(1024 * 1024)
        // the manifest says 1000 bytes installed, the stream unpacks to 1 MiB
        val item = stickCompressed(
            UsbKind.PLACES, "oberpfalz", "oberpfalz-places.sqlite", zeros.copyOf(1000), gz = gzip(zeros), installedBytes = 1000,
        )
        val outcome = run(importer(buffer = 4096), listOf(item)).single()
        assertEquals(UsbItemResult.Failed(UsbImportError.SourceBadSize), outcome.result)
        assertFalse(File(places, "oberpfalz-places.sqlite").exists())
        assertTrue(RegionStore.partFile(places, "oberpfalz-places.sqlite").length() <= 1000L)
    }

    @Test
    fun theSpaceCheckOfACompressedItemCountsTheInstalledSize() {
        val gib = 1L shl 30
        val reserve = 50L * 1024 * 1024
        val bytes = halfRandom(5_000, 5)
        // tiny real parts, an installed size of 6 GiB: nothing of it is read before the space check
        val item = stickCompressed(UsbKind.ROUTING, "germany", "germany-0123456789abcdef-tiles.tar", bytes, installedBytes = 6 * gib)
        val importer = UsbImporter(::dirs, freeSpace = { 5 * gib }, onChanged = {}, reserveBytes = reserve)
        val outcome = runBlocking { importer.import(pack, listOf(item)) } as UsbImporter.Run.Done
        assertEquals(UsbItemResult.Failed(UsbImportError.NotEnoughSpace(6 * gib + com.smsoft.carnavigationhelper.nav.RoutingTileDir.unpackSpace(6 * gib) + reserve)), outcome.outcomes.single().result)
        assertEquals(emptyList<String>(), leftovers(routing))
    }

    @Test
    fun partsAreReadAsOneVerifiedStream() {
        val bytes = halfRandom(10_000, 6)
        val item = stickCompressed(UsbKind.PLACES, "oberpfalz", "oberpfalz-places.sqlite", bytes, partSize = 777)
        val files = parts(item)
        val joined = VerifyingPartsInputStream(files, item.storage.parts).use { it.readBytes() }
        assertTrue(joined.contentEquals(gzip(bytes)))
        // a wrong hash of a part is found at the end of that part
        val wrong = item.storage.parts.mapIndexed { i, p -> if (i == 1) p.copy(sha256 = "0".repeat(64)) else p }
        val error = runCatching { VerifyingPartsInputStream(files, wrong).use { it.readBytes() } }.exceptionOrNull()
        assertEquals(PartCheck.HASH, (error as PartCheckException).check)
        assertEquals(1, error.index)
    }

    @Test
    fun aSplitIdentityMapIsJoinedFromItsParts() {
        val bytes = data(9_000, 3)
        val item = stickIdentityParts("oberpfalz", bytes, 4_000)
        assertEquals(3, item.storage.parts.size)
        assertEquals("map.pmtiles.001", item.storage.parts[0].file)
        assertEquals(UsbItemResult.Installed, run(importer(buffer = 2048), listOf(item)).single().result)
        assertEquals(sha(bytes), sha(File(maps, "oberpfalz.pmtiles").readBytes()))
        assertEquals(listOf("oberpfalz.pmtiles"), maps.list().orEmpty().toList())
    }

    @Test
    fun aSplitIdentityPartWithAWrongHashIsRefused() {
        val item = stickIdentityParts("oberpfalz", data(9_000, 3), 4_000)
        val wrong = item.storage.parts.mapIndexed { i, p -> if (i == 1) p.copy(sha256 = "0".repeat(64)) else p }
        val bad = item.copy(storage = item.storage.copy(parts = wrong))
        assertEquals(UsbItemResult.Failed(UsbImportError.HashMismatch), run(importer(), listOf(bad)).single().result)
        assertFalse(File(maps, "oberpfalz.pmtiles").exists())
    }

    @Test
    fun theWholeStoredStreamHashIsChecked() {
        val item = stickCompressed(UsbKind.PLACES, "oberpfalz", "oberpfalz-places.sqlite", halfRandom(30_000, 8), storedSha = "1".repeat(64))
        assertTrue(item.storage.parts.size > 3)
        assertEquals(UsbItemResult.Failed(UsbImportError.HashMismatch), run(importer(buffer = 4096), listOf(item)).single().result)
        assertFalse(File(places, "oberpfalz-places.sqlite").exists())
        assertEquals(emptyList<String>(), leftovers(places))
    }

    @Test
    fun aSingleGzipFileIsOneUnnumberedStoredObject() {
        val bytes = halfRandom(20_000, 9)
        val item = stickCompressed(UsbKind.ROUTING, "oberpfalz", "oberpfalz-tiles.tar", bytes, partSize = 1_000_000)
        assertEquals(listOf("routing.tar.gz"), item.storage.parts.map { it.file })
        assertEquals(UsbItemResult.Installed, run(importer(buffer = 4096), listOf(item)).single().result)
        assertEquals(sha(bytes), sha(File(routing, "oberpfalz-tiles.tar").readBytes()))
    }

    @Test
    fun aChargerFileComesFromTheResourcesFolder() {
        val bytes = data(3_000, 9)
        val item = stick(UsbKind.CHARGERS, "chargers-de.sqlite", "chargers-de.sqlite", bytes, version = "")
        assertEquals(".resources/chargers", item.folder)
        assertTrue(File(pack, ".resources/chargers/chargers-de.sqlite").isFile)
        assertEquals(UsbItemResult.Installed, run(importer(), listOf(item)).single().result)
        assertEquals(sha(bytes), sha(File(chargers, "chargers-de.sqlite").readBytes()))
    }
}
