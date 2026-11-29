package com.smsoft.carnavigationhelper.data.usb

import com.smsoft.carnavigationhelper.data.maps.QueueEntry
import com.smsoft.carnavigationhelper.data.maps.RegionFile
import com.smsoft.carnavigationhelper.data.maps.RegionFileKind
import com.smsoft.carnavigationhelper.data.maps.RegionPack
import com.smsoft.carnavigationhelper.data.maps.RegionQueue
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

// What the pack offers against what is installed, the records written after an install, and the install slot
class UsbPlannerTest {
    private val shaA = "a".repeat(64)
    private val shaB = "b".repeat(64)

    private fun map(id: String = "oberpfalz", version: String = "2026-11-19", sha: String = shaA, bytes: Long = 100) =
        UsbItem(UsbKind.MAP, id, version, "$id.pmtiles", bytes, sha)

    private fun plan(item: UsbItem, source: Long? = item.bytes, installed: InstalledFile? = null) =
        UsbPlanner.plan(listOf(item), { source }, { installed }).single()

    @Test
    fun notInstalledIsNew() {
        val offer = plan(map())
        assertEquals(OfferStatus.NEW, offer.status)
        assertTrue(offer.selectable && offer.selectedByDefault)
    }

    @Test
    fun sameHashIsSkipped() {
        val offer = plan(map(), installed = InstalledFile(100, "2026-11-19", shaA.uppercase()))
        assertEquals(OfferStatus.SAME, offer.status)
        assertFalse(offer.selectable)
        assertFalse(offer.selectedByDefault)
    }

    @Test
    fun anotherHashWithANewerVersionIsNewer() {
        val offer = plan(map(version = "2026-11-19"), installed = InstalledFile(100, "2026-10-01", shaB))
        assertEquals(OfferStatus.NEWER, offer.status)
        assertEquals("2026-10-01", offer.installedVersion)
        assertTrue(offer.selectedByDefault)
    }

    @Test
    fun anotherHashWithTheSameVersionIsDifferent() {
        assertEquals(OfferStatus.DIFFERENT, plan(map(), installed = InstalledFile(100, "2026-11-19", shaB)).status)
        // no recorded version, or a hash that is not known: different
        assertEquals(OfferStatus.DIFFERENT, plan(map(), installed = InstalledFile(100, null, shaB)).status)
        assertEquals(OfferStatus.DIFFERENT, plan(map(), installed = InstalledFile(55, "2026-11-19", null)).status)
    }

    @Test
    fun anOlderPackIsOfferedButNotPreselected() {
        val offer = plan(map(version = "2026-01-01"), installed = InstalledFile(100, "2026-10-01", shaB))
        assertEquals(OfferStatus.OLDER, offer.status)
        assertTrue(offer.selectable)
        assertFalse(offer.selectedByDefault)
    }

    @Test
    fun aMissingOrWrongSizedSourceFileIsNotSelectable() {
        val missing = plan(map(), source = null)
        assertEquals(OfferStatus.SOURCE_MISSING, missing.status)
        assertFalse(missing.selectable)
        val short = plan(map(), source = 99)
        assertEquals(OfferStatus.SOURCE_BAD_SIZE, short.status)
        assertFalse(short.selectable)
    }

    @Test
    fun selectionHelpersFollowTheOffers() {
        val items = listOf(
            map("aa", sha = shaA),
            map("bb", sha = shaB),
            map("cc", version = "2026-01-01"),
            map("dd"),
        )
        val installed = mapOf(
            "bb" to InstalledFile(100, "2026-11-19", shaB),
            "cc" to InstalledFile(100, "2026-10-01", shaB),
        )
        val offers = UsbPlanner.plan(items, { it.bytes }, { installed[it.id] })
        assertEquals(setOf("map:aa", "map:dd"), UsbPlanner.defaultSelection(offers))
        assertTrue(UsbPlanner.hasUpdates(offers))
        // a key that is not selectable (up to date) is dropped, the order is the import order
        assertEquals(listOf("aa", "cc"), UsbPlanner.selected(offers, setOf("map:cc", "map:bb", "map:aa")).map { it.id })
        assertFalse(UsbPlanner.hasUpdates(UsbPlanner.plan(listOf(map("bb", sha = shaB)), { it.bytes }, { installed[it.id] })))
    }

    @Test
    fun theOrderIsChargersPlacesMapRouting() {
        val sha = shaA
        val items = listOf(
            UsbItem(UsbKind.ROUTING, "oberpfalz", "1", "oberpfalz-tiles.tar", 1, sha),
            UsbItem(UsbKind.MAP, "oberpfalz", "1", "oberpfalz.pmtiles", 1, sha),
            UsbItem(UsbKind.CHARGERS, "c.sqlite", "", "c.sqlite", 1, sha),
            UsbItem(UsbKind.PLACES, "oberpfalz", "1", "oberpfalz-places.sqlite", 1, sha),
        )
        val kinds = UsbPlanner.plan(items, { 1 }, { null }).map { it.item.kind }
        assertEquals(listOf(UsbKind.CHARGERS, UsbKind.PLACES, UsbKind.MAP, UsbKind.ROUTING), kinds)
    }

    // ---- records -------------------------------------------------------------------------------------------------

    private fun pack(id: String, routing: String, group: String? = null) = RegionPack(
        id, id, listOf(RegionFile(RegionFileKind.MAP, "$id.pmtiles", "", 1, shaA), RegionFile(RegionFileKind.ROUTING, routing, "", 1, shaA)),
        routingGroup = group,
    )

    @Test
    fun mapAndPlacesAreRecordedUnderTheirRegion() {
        val item = map()
        val actions = UsbRecords.actions(item, emptyList(), { false }, { false }, { null })
        assertEquals(listOf(RecordAction("oberpfalz", "2026-11-19", RegionFileKind.MAP, shaA)), actions)
        val places = UsbRecords.actions(item.copy(kind = UsbKind.PLACES, file = "oberpfalz-places.sqlite"), emptyList(), { false }, { false }, { null })
        assertEquals(RegionFileKind.PLACES, places.single().kind)
        assertTrue(UsbRecords.actions(UsbItem(UsbKind.CHARGERS, "c.sqlite", "", "c.sqlite", 1, shaA), emptyList(), { false }, { false }, { null }).isEmpty())
    }

    @Test
    fun aSharedRoutingFileIsRecordedForTheInstalledRegionsOfTheGroupOnly() {
        val file = "germany-0123456789abcdef-tiles.tar"
        val packs = listOf(pack("bayern", file, "germany"), pack("hessen", file, "germany"), pack("saar", file, "germany"), pack("other", "other-tiles.tar"))
        val item = UsbItem(UsbKind.ROUTING, "germany", "2026-11-19", file, 10, shaB)
        val actions = UsbRecords.actions(
            item, packs,
            hasRecord = { it == "bayern" },
            hasOtherFiles = { it.id == "hessen" },
            oldVersion = { if (it == "bayern") "2026-05-01" else null },
        )
        // bayern (has a record) keeps its version, hessen (has its map) gets the version of the item, saar has nothing
        // installed (the shared file alone does not make it installed), the group id itself is no region
        assertEquals(
            listOf(
                RecordAction("bayern", "2026-05-01", RegionFileKind.ROUTING, shaB),
                RecordAction("hessen", "2026-11-19", RegionFileKind.ROUTING, shaB),
            ),
            actions,
        )
    }

    @Test
    fun aRoutingItemNamedForARegionIsRecordedForIt() {
        val packs = listOf(pack("oberpfalz", "oberpfalz-tiles.tar"))
        val item = UsbItem(UsbKind.ROUTING, "oberpfalz", "3", "oberpfalz-tiles.tar", 10, shaB)
        val actions = UsbRecords.actions(item, packs, { false }, { false }, { null })
        assertEquals(listOf(RecordAction("oberpfalz", "3", RegionFileKind.ROUTING, shaB)), actions)
    }

    // ---- the single install slot ---------------------------------------------------------------------------------

    private fun region(id: String) = QueueEntry(id, mobile = false, owner = true)

    @Test
    fun theImportIsAnEntryOfTheInstallQueueAndFitsItsFormat() {
        val queue = RegionQueue.decode(RegionQueue.encode(listOf(UsbImport.entry(), region("oberpfalz"))))
        assertEquals(listOf(UsbImport.QUEUE_ID, "oberpfalz"), queue.map { it.id })
    }

    @Test
    fun aRunningImportHoldsTheSlotAndARegionWaits() {
        val queue = RegionQueue.request(RegionQueue.request(emptyList(), UsbImport.entry()), region("oberpfalz"))
        assertNull(RegionQueue.plan(queue, active = setOf(UsbImport.QUEUE_ID), backoff = emptySet()).start)
        // when the import ends the region starts
        assertEquals("oberpfalz", RegionQueue.plan(RegionQueue.remove(queue, UsbImport.QUEUE_ID), emptySet(), emptySet()).start?.id)
    }

    @Test
    fun anImportRequestedDuringARegionDownloadWaitsForIt() {
        val queue = RegionQueue.request(RegionQueue.request(emptyList(), region("oberpfalz")), UsbImport.entry())
        assertNull(RegionQueue.plan(queue, setOf("oberpfalz"), emptySet()).start)
        assertEquals(1, UsbImport.queuePosition(queue, running = setOf("oberpfalz")))
        assertTrue(UsbImport.inQueue(queue))
        // the region finished: the import starts
        assertEquals(UsbImport.QUEUE_ID, RegionQueue.plan(RegionQueue.remove(queue, "oberpfalz"), emptySet(), emptySet()).start?.id)
    }

    @Test
    fun cancelRemovesTheImportFromTheQueue() {
        val queue = RegionQueue.request(RegionQueue.request(emptyList(), region("oberpfalz")), UsbImport.entry())
        val after = RegionQueue.remove(queue, UsbImport.QUEUE_ID)
        assertFalse(UsbImport.inQueue(after))
        assertEquals(0, UsbImport.queuePosition(after, setOf("oberpfalz")))
    }

    @Test
    fun theScreenStateIsCheckedAgainstTheWork() {
        val running = UsbImportUi(UsbPhase.RUNNING)
        assertEquals(UsbPhase.RUNNING, UsbImportRules.merge(running, true, false, true, 0).phase)
        // after a restart the holder is empty but the work runs
        assertEquals(UsbPhase.RUNNING, UsbImportRules.merge(UsbImportUi(), true, false, true, 0).phase)
        val queued = UsbImportRules.merge(UsbImportUi(), false, true, true, 2)
        assertEquals(UsbPhase.QUEUED, queued.phase)
        assertEquals(2, queued.queuePosition)
        // a state of a job that is gone does not stay, a finished result does
        assertEquals(UsbPhase.IDLE, UsbImportRules.merge(running, false, false, false, 0).phase)
        val done = UsbImportUi(UsbPhase.FINISHED, results = mapOf("map:a" to UsbItemResult.Installed, "map:b" to UsbItemResult.Failed(UsbImportError.HashMismatch)))
        assertEquals(done, UsbImportRules.merge(done, false, false, false, 0))
        assertEquals(1, UsbImportRules.installedCount(done.results))
        assertEquals(1, UsbImportRules.failedCount(done.results))
    }

    // A compressed item: the stick holds its parts, so the size on the stick is compared with transfer.bytes
    private fun compressedRouting(): UsbItem {
        val file = "germany-0123456789abcdef-tiles.tar"
        val parts = listOf(UsbPart("routing.tar.gz.001", 2000, shaA), UsbPart("routing.tar.gz.002", 1000, shaA))
        return UsbItem(UsbKind.ROUTING, "germany", "2026-11-24", file, 5L shl 30, shaB, UsbStorage(UsbLimits.GZIP, 3000, shaA, parts))
    }

    @Test
    fun aCompressedItemComparesTheStickSizeWithTheTransferSize() {
        val item = compressedRouting()
        assertEquals(3000L, item.sourceBytes)
        assertEquals(OfferStatus.NEW, plan(item, source = 3000).status)
        // the installed size would be wrong here
        assertEquals(OfferStatus.SOURCE_BAD_SIZE, plan(item, source = item.bytes).status)
        assertEquals(OfferStatus.SAME, plan(item, source = 3000, installed = InstalledFile(item.bytes, "2026-11-24", shaB)).status)
    }

    @Test
    fun aMissingOrWrongPartIsReportedFromThePackFolder() {
        val dir = java.nio.file.Files.createTempDirectory("usbparts").toFile()
        try {
            val item = compressedRouting()
            val size = { it: UsbItem -> UsbPackFiles.sourceSize(dir, it) }
            java.io.File(dir, "germany").mkdirs()
            java.io.File(dir, "germany/routing.tar.gz.001").writeBytes(ByteArray(2000))
            // part 2 is missing
            assertEquals(OfferStatus.SOURCE_MISSING, UsbPlanner.plan(listOf(item), size, { null }).single().status)
            // part 2 has another size
            java.io.File(dir, "germany/routing.tar.gz.002").writeBytes(ByteArray(1001))
            assertEquals(OfferStatus.SOURCE_BAD_SIZE, UsbPlanner.plan(listOf(item), size, { null }).single().status)
            java.io.File(dir, "germany/routing.tar.gz.002").writeBytes(ByteArray(1000))
            assertEquals(OfferStatus.NEW, UsbPlanner.plan(listOf(item), size, { null }).single().status)
        } finally {
            dir.deleteRecursively()
        }
    }
}
