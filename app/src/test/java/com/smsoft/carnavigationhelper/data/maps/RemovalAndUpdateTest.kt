package com.smsoft.carnavigationhelper.data.maps

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class RemovalAndUpdateTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private val newSha = "ab12cd34" + "0".repeat(56)
    private val oldSha = "99999999" + "0".repeat(56)
    private val mapSha = "a".repeat(64)
    private val now = 1_000_000_000L

    private val newTar = "bayern-ab12cd34-tiles.tar"
    private val oldTar = "bayern-99999999-tiles.tar"

    private val dirs: KindDirs = { File(tmp.root, it.dirName).also { d -> d.mkdirs() } }

    private fun routingDir() = dirs(RegionFileKind.ROUTING)

    private fun touch(kind: RegionFileKind, name: String) = File(dirs(kind), name).apply { writeText("x") }

    private fun pack(
        id: String = "oberpfalz",
        group: String? = "bayern",
        version: String = "v2",
        install: Boolean = false,
        remove: Boolean = false,
        tar: String = newTar,
    ) = RegionPack(
        id, "Name $id",
        listOf(
            RegionFile(RegionFileKind.MAP, "$id.pmtiles", "u", 100, mapSha),
            RegionFile(RegionFileKind.ROUTING, tar, "u", 50, newSha),
        ),
        version = version, routingGroup = group, source = RegionSource.HOME_ASSISTANT,
        install = install, remove = remove,
    )

    private val all = setOf(RegionFileKind.MAP, RegionFileKind.ROUTING)
    private val mapOnly = setOf(RegionFileKind.MAP)

    private fun info(version: String = "v2", routing: String = newSha, map: String = mapSha) =
        InstalledInfo(version, mapOf(RegionFileKind.MAP to map, RegionFileKind.ROUTING to routing))

    private fun facts(pack: RegionPack, kinds: Set<RegionFileKind> = emptySet(), info: InstalledInfo? = null) =
        RegionFacts(pack, null, kinds, info, false, null, false)

    private fun decide(f: RegionFacts) = HaAutoInstallPolicy.decide(f, now)

    private fun report(
        pack: RegionPack,
        kinds: Set<RegionFileKind>,
        info: InstalledInfo?,
        routing: RoutingDisk = RoutingDisk.NONE,
        removalPending: Boolean = false,
        autoDownload: Boolean = false,
    ) = ReportState.of(
        pack.id, pack, kinds, info, RegionDlState.Idle, null,
        routing = routing, removalPending = removalPending, autoDownload = autoDownload,
    )

    // ---- removal with leftovers ----

    @Test
    fun aRemovalWithFilesLeftIsNeverReportedGone() {
        val p = pack(remove = true)
        assertEquals("installed", report(p, mapOnly, null, removalPending = true).state)
        assertEquals("installed", report(p, emptySet(), null, removalPending = true).state)
        assertEquals("absent", report(p, mapOnly, null).state)
        assertEquals("removed", report(p, emptySet(), null).state)
    }

    @Test
    fun everyUnfinishedFileCountsAsLeftOver() {
        val p = pack()
        assertTrue(RegionRemoval.leftovers(dirs, p.id, listOf(p), emptyList()).isEmpty())
        for (name in listOf("oberpfalz.pmtiles.part", "oberpfalz.pmtiles.gz.part", "oberpfalz.pmtiles.unpack")) {
            val f = touch(RegionFileKind.MAP, name)
            assertEquals(listOf(f), RegionRemoval.leftovers(dirs, p.id, listOf(p), emptyList()))
            f.delete()
        }
        val old = touch(RegionFileKind.ROUTING, oldTar)
        assertEquals(listOf(old), RegionRemoval.leftovers(dirs, p.id, listOf(p), emptyList()))
    }

    @Test
    fun filesKeptForAnotherRegionAreNotLeftOver() {
        val p = pack()
        val sibling = FileReferences.Holder(pack("niederbayern"), mapOnly, true)
        touch(RegionFileKind.ROUTING, newTar)
        touch(RegionFileKind.ROUTING, "$newTar.part")
        touch(RegionFileKind.ROUTING, oldTar)
        assertTrue(RegionRemoval.leftovers(dirs, p.id, listOf(p), listOf(sibling)).isEmpty())
        assertTrue(RegionRemoval.finished(dirs, p.id, listOf(p), listOf(sibling)).isEmpty())
    }

    @Test
    fun removeAlsoRunsForPartialOrFailedInstalls() {
        val p = pack(remove = true)
        assertEquals(AutoAction.Nothing, decide(facts(p)))
        assertEquals(AutoAction.Remove, decide(facts(p).copy(hasPartial = true)))
        assertEquals(AutoAction.Remove, decide(facts(p).copy(failed = true)))
        assertEquals(AutoAction.DeferRemove, decide(facts(p).copy(hasPartial = true, inUse = true)))
    }

    // ---- old routing files of a group ----

    private fun groupFiles(): List<File> {
        val names = listOf(
            oldTar, "$oldTar.part", "$oldTar.part.meta", "$oldTar.part.meta.tmp", "$oldTar.gz.part",
            "$oldTar.gz.part.meta", "$oldTar.unpack", newTar, "bayern-" + "c".repeat(64) + "-tiles.tar",
        )
        val files = names.map { touch(RegionFileKind.ROUTING, it) }
        val folders = listOf("$oldTar.d", "$oldTar.d.tmp").map { File(routingDir(), it).apply { mkdirs(); File(this, ".complete").writeText("x") } }
        return files + folders
    }

    private fun others() = listOf("bayern-nord-99999999-tiles.tar", "austria-99999999-tiles.tar", "oberpfalz-tiles.tar", "bayern-tiles.tar")
        .map { touch(RegionFileKind.ROUTING, it) }

    private fun removeGroups(p: RegionPack, holders: List<FileReferences.Holder>, unknown: Boolean = false) =
        RegionRemoval.deleteGroupEntries(RegionRemoval.groupEntries(dirs, p.id, listOf(p), holders, unknown))

    @Test
    fun allRoutingFilesOfAnUnusedGroupGo() {
        val p = pack()
        val mine = groupFiles()
        val foreign = others()
        // The own record, and a sibling that only "has" the shared file, do not count
        removeGroups(p, listOf(FileReferences.Holder(p, all, true), FileReferences.Holder(pack("niederbayern"), setOf(RegionFileKind.ROUTING))))
        assertEquals(emptyList<File>(), mine.filter { it.exists() })
        assertEquals(foreign, foreign.filter { it.exists() })
    }

    @Test
    fun aSiblingThatStillNeedsTheGroupKeepsEveryFile() {
        val sibling = pack("niederbayern")
        val cases = listOf(
            "record" to FileReferences.Holder(sibling, emptySet(), hasRecord = true),
            "wanted" to FileReferences.Holder(sibling.copy(install = true), emptySet()),
            "installed" to FileReferences.Holder(sibling, mapOnly),
            "downloading" to FileReferences.Holder(sibling, emptySet(), busy = true),
            "record, names an older file" to FileReferences.Holder(pack("niederbayern", tar = oldTar), emptySet(), true),
        )
        val mine = groupFiles()
        for ((label, holder) in cases) {
            removeGroups(pack(), listOf(holder))
            assertEquals(label, mine, mine.filter { it.exists() })
        }
        removeGroups(pack(), emptyList(), unknown = true)
        assertEquals(mine, mine.filter { it.exists() })
    }

    @Test
    fun theCentralEuropeFileStaysWhileAnyOtherRegionIsInstalled() {
        val tar = "centraleurope-99999999-tiles.tar"
        val f = touch(RegionFileKind.ROUTING, tar)
        val p = pack(group = "centraleurope", tar = "centraleurope-ab12cd34-tiles.tar")
        removeGroups(p, listOf(FileReferences.Holder(pack("austria", group = null, tar = "austria-tiles.tar"), mapOnly)))
        assertTrue(f.exists())
        removeGroups(p, emptyList())
        assertFalse(f.exists())
    }

    // ---- renamed shared routing file ----

    @Test
    fun aRenamedRoutingFileWithAnOlderOneOnTheDiskIsAnUpdate() {
        val p = pack()
        assertEquals(RoutingDisk.NONE, RegionStore.routingDisk(dirs, p))
        touch(RegionFileKind.ROUTING, oldTar)
        assertEquals(RoutingDisk.OLDER, RegionStore.routingDisk(dirs, p))
        val record = info("v1", routing = oldSha)
        assertEquals(setOf(RegionFileKind.ROUTING), RegionMerge.staleKinds(p, mapOnly, record, null, RoutingDisk.OLDER))
        assertTrue(RegionMerge.updateAvailable(p, mapOnly, record, null, RoutingDisk.OLDER))
        assertFalse(RegionMerge.updateAvailable(p, mapOnly, record, null, RoutingDisk.NONE))
        val r = report(p, mapOnly, record, RoutingDisk.OLDER)
        assertEquals("installed", r.state)
        assertEquals("v1", r.version)
    }

    @Test
    fun aSharedFileASiblingFetchedIsCurrent() {
        val p = pack()
        touch(RegionFileKind.ROUTING, newTar)
        val record = info("v1", routing = oldSha)
        assertEquals(RoutingDisk.EXACT, RegionStore.routingDisk(dirs, p))
        assertTrue(RegionMerge.staleKinds(p, all, record, null, RoutingDisk.EXACT).isEmpty())
        assertTrue(HaAutoInstallPolicy.recordOutdated(p, all, record))
        assertFalse(HaAutoInstallPolicy.recordOutdated(p, all, info()))
        assertFalse(HaAutoInstallPolicy.recordOutdated(p, all, info("v1", map = oldSha)))
        assertFalse(HaAutoInstallPolicy.recordOutdated(p, mapOnly, record))
    }

    // ---- updates wait for the button ----

    @Test
    fun anOutdatedRegionIsOnlyAnnounced() {
        val stale = info("v1", map = oldSha)
        for (install in listOf(true, false)) {
            val f = facts(pack(install = install), all, stale)
            assertEquals(if (install) AutoAction.UpdateAvailable else AutoAction.Nothing, decide(f))
            assertEquals("installed", report(f.pack, all, stale).state)
        }
        // The renamed shared file, too
        assertEquals(
            AutoAction.UpdateAvailable,
            decide(facts(pack(install = true), mapOnly, info("v1", routing = oldSha)).copy(routing = RoutingDisk.OLDER)),
        )
    }

    @Test
    fun firstInstallsStayAutomatic() {
        assertEquals(AutoAction.Install, decide(facts(pack(install = true))))
        // Another region's routing file (the wide one, or the shared one) does not make it installed
        assertEquals(AutoAction.Install, decide(facts(pack(install = true), setOf(RegionFileKind.ROUTING))))
        // Interrupted, same version
        assertEquals(AutoAction.Install, decide(facts(pack(install = true), mapOnly, info())))
        // Interrupted and the catalogue moved on
        val f = facts(pack(install = true), mapOnly, info("v1", map = oldSha))
        assertEquals(AutoAction.UpdateAvailable, decide(f))
        assertEquals(AutoAction.Install, decide(f.copy(firstInstall = true)))
    }

    @Test
    fun anApprovedUpdateIsResumedAndRetried() {
        val stale = info("v1", map = oldSha)
        for (install in listOf(true, false)) {
            val f = facts(pack(install = install), all, stale).copy(approved = true)
            assertEquals(AutoAction.Install, decide(f))
            val failed = RetryState(RequestRevision.retryKey(f.pack), 1, now)
            assertTrue(decide(f.copy(retry = failed)) is AutoAction.WaitRetry)
        }
        // Its own work is not mistaken for a withdrawn request of the owner
        assertEquals(
            AutoAction.Nothing,
            decide(facts(pack(), all, stale).copy(approved = true, workActive = true, ownerWork = true)),
        )
        // Complete and current: nothing left to do
        assertEquals(AutoAction.Nothing, decide(facts(pack(), all, info()).copy(approved = true)))
    }

    @Test
    fun theApprovalIsForOneVersionAndItsFiles() {
        assertEquals(RequestRevision.updateKey(pack()), RequestRevision.updateKey(pack(install = true)))
        assertFalse(RequestRevision.updateKey(pack()) == RequestRevision.updateKey(pack(version = "v3")))
    }

    // ---- hashes in the report ----

    @Test
    fun theReportCarriesTheHashesOfInstalledKinds() {
        val r = report(pack(), mapOnly, info())
        assertEquals(mapOf(RegionFileKind.MAP to mapSha), r.files)
        val text = DeviceReportBuilder.build("abcd1234", "n", "1", listOf(r))!!
        assertTrue(text.contains("\"files\":{\"map\":\"" + "a".repeat(16) + "\"}"))
        val none = DeviceReportBuilder.build("abcd1234", "n", "1", listOf(report(pack(), emptySet(), info())))!!
        assertFalse(none.contains("\"files\""))
    }

    @Test
    fun hashesAreDroppedFirstWhenTheReportIsTooBig() {
        val files = RegionFileKind.entries.associateWith { mapSha }
        val regions = (1..60).map { RegionReport("region-$it", "installed", "v", 100, "m".repeat(35), 5, 5, files = files) }
        val plain = DeviceReportBuilder.build("abcd1234", "n", "1", regions.map { it.copy(files = emptyMap()) })!!
        assertTrue(plain.length <= DeviceReportBuilder.MAX_BYTES)
        assertEquals(plain, DeviceReportBuilder.build("abcd1234", "n", "1", regions))
    }

    // ---- weekly gate ----

    @Test
    fun forceSkipsOnlyTheAge() {
        assertFalse(WeeklyUpdateCheck.shouldRun(now, now - 1, true))
        assertTrue(WeeklyUpdateCheck.shouldRun(now, now - 1, true, force = true))
        assertFalse(WeeklyUpdateCheck.shouldRun(now, now - 1, false, force = true))
    }

    @Test
    fun pendingChargerFilesAreStoredAsCountAndSize() {
        val files = listOf(RemoteResource("chargers", "a.sqlite", 5, mapSha), RemoteResource("chargers", "b.sqlite", 7, mapSha))
        assertEquals(ResourcePending(2, 12), ResourcePending.decode(ResourcePending.of(files)!!.encode()))
        assertNull(ResourcePending.of(emptyList()))
        assertNull(ResourcePending.decode(""))
    }
}
