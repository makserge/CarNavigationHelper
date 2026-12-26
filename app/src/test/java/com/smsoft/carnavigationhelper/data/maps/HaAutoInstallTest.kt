package com.smsoft.carnavigationhelper.data.maps

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class HaAutoInstallTest {
    private val sha = "a".repeat(64)
    private val now = 1_000_000_000L
    private val min = 60_000L
    private val hour = 60 * min

    private fun pack(
        id: String = "bayern",
        version: String = "v2",
        install: Boolean = false,
        remove: Boolean = false,
    ): RegionPack {
        val files = listOf(
            RegionFile(RegionFileKind.MAP, "$id.pmtiles", "$id.pmtiles", 100, sha),
            RegionFile(RegionFileKind.ROUTING, "$id-routing.tar", "$id.tar", 50, sha),
        )
        return RegionPack(id, "Name $id", files, version = version, source = RegionSource.HOME_ASSISTANT, install = install, remove = remove)
    }

    private fun facts(
        pack: RegionPack,
        kinds: Set<RegionFileKind> = emptySet(),
        info: InstalledInfo? = null,
        work: Boolean = false,
        retry: RetryState? = null,
        inUse: Boolean = false,
        builtIn: RegionPack? = null,
    ) = RegionFacts(pack, builtIn, kinds, info, work, retry, inUse)

    private val all = setOf(RegionFileKind.MAP, RegionFileKind.ROUTING)
    private fun info(version: String) = InstalledInfo(version, mapOf(RegionFileKind.MAP to sha, RegionFileKind.ROUTING to sha))

    private fun decide(f: RegionFacts) = HaAutoInstallPolicy.decide(f, now)

    // ---- install ----

    @Test
    fun installRequestedAndMissingInstalls() {
        assertEquals(AutoAction.Install, decide(facts(pack(install = true))))
    }

    @Test
    fun installRequestedAndPartialInstalls() {
        assertEquals(AutoAction.Install, decide(facts(pack(install = true), kinds = setOf(RegionFileKind.MAP))))
    }

    @Test
    fun installRequestedAndCurrentDoesNothing() {
        assertEquals(AutoAction.Nothing, decide(facts(pack(install = true), kinds = all, info = info("v2"))))
    }

    @Test
    fun installRequestedAndOlderVersionInstalledIsOnlyAnnounced() {
        assertEquals(AutoAction.UpdateAvailable, decide(facts(pack(install = true, version = "v3"), kinds = all, info = info("v2"))))
    }

    @Test
    fun installedByHandWithoutRecordCountsAsCurrent() {
        assertEquals(AutoAction.Nothing, decide(facts(pack(install = true), kinds = all, info = null)))
    }

    @Test
    fun runningDownloadIsNotStartedAgain() {
        assertEquals(AutoAction.Nothing, decide(facts(pack(install = true), work = true)))
    }

    @Test
    fun noFlagNothingHappensEvenIfInstalledOrMissing() {
        assertEquals(AutoAction.Nothing, decide(facts(pack())))
        assertEquals(AutoAction.Nothing, decide(facts(pack(), kinds = all, info = info("v1"))))
    }

    // ---- remove ----

    @Test
    fun removeRequestedAndInstalledRemoves() {
        assertEquals(AutoAction.Remove, decide(facts(pack(remove = true), kinds = all, info = info("v2"))))
    }

    @Test
    fun removeRequestedAndNotInstalledDoesNothing() {
        assertEquals(AutoAction.Nothing, decide(facts(pack(remove = true))))
    }

    @Test
    fun removeWinsOverInstall() {
        assertEquals(AutoAction.Remove, decide(facts(pack(install = true, remove = true), kinds = all)))
    }

    @Test
    fun removeCancelsAQueuedDownload() {
        assertEquals(AutoAction.Remove, decide(facts(pack(remove = true), work = true)))
    }

    @Test
    fun removeOfRegionInUseIsDeferred() {
        assertEquals(AutoAction.DeferRemove, decide(facts(pack(remove = true), kinds = all, inUse = true)))
    }

    @Test
    fun removeOfBuiltInInstalledRegionByIdIsAllowed() {
        val builtIn = RegionPack("bayern", "Bayern", pack().files)
        val f = facts(pack(remove = true), kinds = all, info = null, builtIn = builtIn)
        assertEquals(AutoAction.Remove, decide(f))
        assertEquals(2, HaAutoInstallPolicy.removalPacks(f).size)
    }

    @Test
    fun planOnlyNamesCatalogueRegionsAndLeavesUnflaggedOnesAlone() {
        val plan = HaAutoInstallPolicy.plan(
            listOf(
                facts(pack("a", install = true)),
                facts(pack("b", remove = true), kinds = all),
                facts(pack("c"), kinds = all),
            ),
            now,
        )
        assertEquals(setOf("a", "b", "c"), plan.keys)
        assertEquals(AutoAction.Install, plan["a"])
        assertEquals(AutoAction.Remove, plan["b"])
        assertEquals(AutoAction.Nothing, plan["c"])
    }

    // ---- active region protection ----

    @Test
    fun noNavigationNothingInUse() {
        val installed = mapOf("bayern" to listOf(pack()))
        assertTrue(HaAutoInstallPolicy.inUseIds(false, "bayern-routing.tar", installed).isEmpty())
    }

    @Test
    fun navigationProtectsOwnerOfTheRoutingFile() {
        val installed = mapOf("bayern" to listOf(pack("bayern")), "hessen" to listOf(pack("hessen")))
        assertEquals(setOf("bayern"), HaAutoInstallPolicy.inUseIds(true, "bayern-routing.tar", installed))
    }

    @Test
    fun navigationWithUnknownOwnerProtectsEverything() {
        val installed = mapOf("bayern" to listOf(pack("bayern")), "hessen" to listOf(pack("hessen")))
        assertEquals(setOf("bayern", "hessen"), HaAutoInstallPolicy.inUseIds(true, null, installed))
        assertEquals(setOf("bayern", "hessen"), HaAutoInstallPolicy.inUseIds(true, "other.tar", installed))
    }

    // ---- backoff ----

    @Test
    fun backoffStepsAre15MinutesOneHourSixHoursThenBlocked() {
        assertEquals(15 * min, RetryBackoff.waitMs(1))
        assertEquals(hour, RetryBackoff.waitMs(2))
        assertEquals(6 * hour, RetryBackoff.waitMs(3))
        assertNull(RetryBackoff.waitMs(4))
    }

    @Test
    fun failedRegionWaitsForTheBackoff() {
        val retry = RetryState("v2", 1, now - 5 * min, "boom")
        assertEquals(AutoAction.WaitRetry(now + 10 * min), decide(facts(pack(install = true), retry = retry)))
    }

    @Test
    fun failedRegionRetriesAfterTheBackoff() {
        val p = pack(install = true)
        assertEquals(AutoAction.Install, decide(facts(p, retry = RetryState("v2", 1, now - 15 * min))))
        assertTrue(decide(facts(p, retry = RetryState("v2", 2, now - 59 * min))) is AutoAction.WaitRetry)
        assertEquals(AutoAction.Install, decide(facts(p, retry = RetryState("v2", 2, now - 61 * min))))
        assertTrue(decide(facts(p, retry = RetryState("v2", 3, now - 5 * hour))) is AutoAction.WaitRetry)
        assertEquals(AutoAction.Install, decide(facts(p, retry = RetryState("v2", 3, now - 7 * hour))))
    }

    @Test
    fun afterFourFailuresTheRegionIsBlockedForever() {
        val retry = RetryState("v2", 4, now - 30L * 24 * hour)
        assertEquals(AutoAction.Blocked, decide(facts(pack(install = true), retry = retry)))
    }

    @Test
    fun aNewCatalogueVersionEndsTheBlock() {
        val retry = RetryState("v2", 4, now)
        assertEquals(AutoAction.Install, decide(facts(pack(install = true, version = "v3"), retry = retry)))
    }

    @Test
    fun recordFailureCountsPerVersion() {
        val one = RetryBackoff.recordFailure(null, "v2", now, "a")
        assertEquals(1, one.failures)
        val two = RetryBackoff.recordFailure(one, "v2", now + 1, "b")
        assertEquals(2, two.failures)
        assertEquals("b", two.message)
        assertEquals(1, RetryBackoff.recordFailure(two, "v3", now + 2, "c").failures)
    }

    @Test
    fun clockGoingBackDoesNotBlockLongerThanTheStep() {
        val retry = RetryState("v2", 1, now + 10 * hour)
        assertEquals(RetryVerdict.WaitUntil(now + 15 * min), RetryBackoff.verdict(retry, "v2", now))
    }

    // ---- constraints ----

    @Test
    fun ownerRequestedDownloadsNeedWifiUnlessMobileAllowed() {
        assertEquals(NetworkRequirement.UNMETERED, HaAutoInstallPolicy.network(false))
        assertEquals(NetworkRequirement.ANY, HaAutoInstallPolicy.network(true))
    }

    @Test
    fun queuedUntilWifiOnlyOnAMeteredNetworkWithMobileOff() {
        assertTrue(HaAutoInstallPolicy.queuedForWifi(false, onUnmetered = false))
        assertFalse(HaAutoInstallPolicy.queuedForWifi(false, onUnmetered = true))
        assertFalse(HaAutoInstallPolicy.queuedForWifi(true, onUnmetered = false))
    }

    @Test
    fun spaceCheckKeepsTheReserve() {
        val reserve = RegionDownloader.RESERVE_BYTES
        assertTrue(HaAutoInstallPolicy.hasSpace(1000, 1000 + reserve))
        assertFalse(HaAutoInstallPolicy.hasSpace(1000, 999 + reserve))
        assertTrue(HaAutoInstallPolicy.hasSpace(0, 0))
    }

    // ---- report states ----

    private fun report(
        p: RegionPack?,
        kinds: Set<RegionFileKind> = emptySet(),
        info: InstalledInfo? = null,
        dl: RegionDlState = RegionDlState.Idle,
        retry: RetryState? = null,
    ) = ReportState.of("bayern", p, kinds, info, dl, retry, waitingMessage = "wait", failedMessage = { "err" })

    @Test
    fun reportStates() {
        val p = pack(install = true)
        assertEquals("downloading", report(p, dl = RegionDlState.Downloading(50, 150)).state)
        assertEquals(33, report(p, dl = RegionDlState.Downloading(50, 150)).progress)
        val queued = report(p, dl = RegionDlState.Waiting(true))
        assertEquals("queued", queued.state)
        assertEquals("wait", queued.message)
        assertEquals("", report(p, dl = RegionDlState.Waiting(false)).message)
        assertEquals("failed", report(p, dl = RegionDlState.Failed(RegionDownloadError.Network)).state)
        assertEquals("err", report(p, dl = RegionDlState.Failed(RegionDownloadError.Network)).message)
        val stored = report(p, retry = RetryState("v2", 2, now, "disk"))
        assertEquals("failed", stored.state)
        assertEquals("disk", stored.message)
        val installed = report(p, kinds = all, info = info("v2"))
        assertEquals("installed", installed.state)
        assertEquals("v2", installed.version)
        assertEquals(100, installed.progress)
        assertEquals("queued", report(p).state)
        assertEquals("removed", report(pack(remove = true)).state)
        assertEquals("absent", report(pack()).state)
        assertEquals("installed", report(null, kinds = setOf(RegionFileKind.MAP), info = info("v1")).state)
    }

    @Test
    fun oldFailureOfAnotherVersionDoesNotShowAsFailed() {
        val r = report(pack(install = true, version = "v3"), kinds = all, info = info("v3"), retry = RetryState("v2", 4, now))
        assertEquals("installed", r.state)
    }

    // ---- report payload ----

    private fun parse(text: String) = Json.parseToJsonElement(text) as JsonObject
    private fun str(o: JsonObject, key: String) = (o[key] as JsonPrimitive).content
    private fun region(root: JsonObject, i: Int = 0) = (root["regions"] as JsonArray)[i] as JsonObject

    @Test
    fun payloadHasTheContractFields() {
        val text = DeviceReportBuilder.build(
            "abcd1234-ef", "My car", "1.2.3",
            listOf(RegionReport("bayern", "downloading", "v2", 42, "hi", 10, 100)),
        )!!
        val root = parse(text)
        assertEquals("abcd1234-ef", str(root, "deviceId"))
        assertEquals("My car", str(root, "name"))
        assertEquals("1.2.3", str(root, "appVersion"))
        val region = region(root)
        assertEquals(setOf("id", "state", "version", "progress", "message", "bytesDone", "bytesTotal"), region.keys)
        assertEquals("42", str(region, "progress"))
    }

    @Test
    fun invalidDeviceIdsAreRejected() {
        assertNull(DeviceReportBuilder.build("short", "n", "1", emptyList()))
        assertNull(DeviceReportBuilder.build("has space in it", "n", "1", emptyList()))
        assertNull(DeviceReportBuilder.build("a".repeat(65), "n", "1", emptyList()))
        assertNull(DeviceReportBuilder.build("bad/char/id", "n", "1", emptyList()))
        assertNotNull(DeviceReportBuilder.build("a".repeat(64), "n", "1", emptyList()))
        assertNotNull(DeviceReportBuilder.build("12345678", "n", "1", emptyList()))
    }

    @Test
    fun nameAndMessageAreTruncatedAndCleaned() {
        val text = DeviceReportBuilder.build(
            "abcd1234", "x".repeat(100), "1",
            listOf(RegionReport("r1", "failed", message = "line1\nline2" + "y".repeat(300))),
        )!!
        val root = parse(text)
        assertEquals(60, str(root, "name").length)
        val msg = str(region(root), "message")
        assertEquals(200, msg.length)
        assertFalse(msg.contains('\n'))
    }

    @Test
    fun blankNameFallsBackToTheModel() {
        val text = DeviceReportBuilder.build("abcd1234", "  ", "1", emptyList(), fallbackName = "Pixel 9")!!
        assertEquals("Pixel 9", str(parse(text), "name"))
        assertEquals("Android", DeviceReportBuilder.deviceName("", ""))
    }

    @Test
    fun truncationNeverSplitsASurrogatePair() {
        val emoji = "😀"
        assertEquals("a".repeat(59), DeviceReportBuilder.clean("a".repeat(59) + emoji, 60))
    }

    @Test
    fun progressStateAndBytesAreClamped() {
        val text = DeviceReportBuilder.build(
            "abcd1234", "n", "1",
            listOf(RegionReport("r1", "weird", progress = 250, bytesDone = -5, bytesTotal = -1)),
        )!!
        val r = region(parse(text))
        assertEquals("absent", str(r, "state"))
        assertEquals("100", str(r, "progress"))
        assertEquals("0", str(r, "bytesDone"))
        assertEquals("0", str(r, "bytesTotal"))
    }

    @Test
    fun bigPayloadStaysUnder8KB() {
        val regions = (1..150).map { RegionReport("region-$it", "failed", "v$it", 5, "m".repeat(200), 1, 2) }
        val text = DeviceReportBuilder.build("abcd1234", "n", "1", regions)!!
        assertTrue(text.toByteArray(Charsets.UTF_8).size <= DeviceReportBuilder.MAX_BYTES)
        assertTrue((parse(text)["regions"] as JsonArray).size in 1..150)
    }

    @Test
    fun repeatedAndBlankIdsAreDropped() {
        val text = DeviceReportBuilder.build(
            "abcd1234", "n", "1",
            listOf(RegionReport("aa", "absent"), RegionReport("aa", "installed"), RegionReport("", "absent"), RegionReport("A B", "absent")),
        )!!
        assertEquals(1, (parse(text)["regions"] as JsonArray).size)
    }

    // ---- report throttle ----

    @Test
    fun reportThrottleAllowsOneEveryTenSeconds() {
        assertEquals(0L, ReportThrottle.delayMs(now, null))
        assertEquals(7_000L, ReportThrottle.delayMs(now + 3_000, now))
        assertEquals(0L, ReportThrottle.delayMs(now + 10_000, now))
        assertEquals(0L, ReportThrottle.delayMs(now - 5, now))
    }

    @Test
    fun onlyRealChangesAreSignificant() {
        val a = RegionDlState.Downloading(10, 1000)
        assertFalse(ReportThrottle.significant(a, a))
        assertFalse(ReportThrottle.significant(a, RegionDlState.Downloading(11, 1000)))
        assertTrue(ReportThrottle.significant(a, RegionDlState.Downloading(20, 1000)))
        assertTrue(ReportThrottle.significant(null, RegionDlState.Waiting(true)))
        assertTrue(ReportThrottle.significant(a, RegionDlState.Complete))
    }

    // ---- user deletion wins until the request changes (M3), revisions ----

    private fun revPack(rev: String = "", install: Boolean = true, version: String = "v2") =
        pack(install = install, version = version).copy(installRevision = rev)

    @Test
    fun requestKeyUsesTheRevisionWhenThereIsOne() {
        assertEquals("rev:2026-11-16T09:00:00Z", RequestRevision.key(revPack("2026-11-16T09:00:00Z")))
        assertEquals("flag:true:v2", RequestRevision.key(revPack("")))
        assertEquals("flag:true:v2", RequestRevision.key(revPack("  ")))
    }

    @Test
    fun deletedRegionIsNotInstalledAgainWhileTheRevisionIsTheSame() {
        val p = revPack("R1")
        assertEquals(AutoAction.Declined, decide(facts(p).copy(declinedKey = RequestRevision.key(p))))
        // A new request (new revision) installs it again
        val again = revPack("R2")
        assertEquals(AutoAction.Install, decide(facts(again).copy(declinedKey = RequestRevision.key(p))))
    }

    @Test
    fun withoutRevisionTheFlagAndVersionPairIsRemembered() {
        val p = revPack("")
        val key = RequestRevision.key(p)
        // A plain re-check does not reinstall
        assertEquals(AutoAction.Declined, decide(facts(p).copy(declinedKey = key)))
        // A new catalogue version is a new request for an old add-on
        assertEquals(AutoAction.Install, decide(facts(revPack("", version = "v3")).copy(declinedKey = key)))
    }

    @Test
    fun declinedNeverBlocksRemovalOrCurrentRegions() {
        val p = revPack("R1")
        val key = RequestRevision.key(p)
        assertEquals(AutoAction.Nothing, decide(facts(p, kinds = all, info = info("v2")).copy(declinedKey = key)))
        assertEquals(AutoAction.Remove, decide(facts(pack(remove = true), kinds = all).copy(declinedKey = key)))
        assertFalse(RequestRevision.declined(pack(install = false), "flag:false:v2"))
    }

    @Test
    fun fullyInstalledPackIsNeverShownAsDeclined() {
        val p = revPack("R1")
        val key = RequestRevision.key(p)
        // Declined and nothing / only the map on the device: still declined
        assertTrue(RequestRevision.declined(p, key, emptySet()))
        assertTrue(RequestRevision.declined(p, key, setOf(RegionFileKind.MAP)))
        // All kinds (map and the shared routing file) present, e.g. copied in by hand: not declined
        assertFalse(RequestRevision.declined(p, key, all))
        // A new request stays a new request either way
        assertFalse(RequestRevision.declined(revPack("R2"), key, emptySet()))
        // The user's own later delete (files gone, key set again) declines it again
        assertTrue(RequestRevision.declined(p, key, emptySet()))
    }

    @Test
    fun completePackIsReportedInstalledWhateverTheFlags() {
        val cancelled = pack().copy(cancel = true)
        // Not complete: the cancel is reported
        assertEquals("cancelled", ReportState.of("bayern", cancelled, setOf(RegionFileKind.MAP), null, RegionDlState.Idle, null).state)
        // All files there (copied by hand), an old cancel, declined, install flag: installed with full bytes and the catalogue version
        for (p in listOf(cancelled, pack(install = true), revPack("R1"))) {
            val r = ReportState.of("bayern", p, all, null, RegionDlState.Idle, null, declined = true)
            assertEquals("installed", r.state)
            assertEquals(150L, r.bytesTotal)
            assertEquals(150L, r.bytesDone)
            assertEquals("v2", r.version)
        }
    }

    @Test
    fun installedPackWithAnUnknownRecordUsesTheCatalogueVersion() {
        val r = ReportState.of("bayern", pack(version = "v7"), all, null, RegionDlState.Idle, null)
        assertEquals("installed", r.state)
        assertEquals("v7", r.version)
        // The record of an earlier install wins
        assertEquals("v5", ReportState.of("bayern", pack(version = "v7"), all, info("v5"), RegionDlState.Idle, null).version)
    }

    @Test
    fun blockedInstallIsUnblockedByANewRequestRevision() {
        val old = revPack("R1")
        val blocked = RetryState(RequestRevision.retryKey(old), 4, now - hour)
        assertEquals(AutoAction.Blocked, decide(facts(old).copy(retry = blocked)))
        // The owner cancels and installs again in HA: new revision, clean slate
        assertEquals(AutoAction.Install, decide(facts(revPack("R2")).copy(retry = blocked)))
        // Without revisions the key is the version alone (as before)
        assertEquals("v2", RequestRevision.retryKey(revPack("")))
        assertEquals("v2#R1", RequestRevision.retryKey(old))
    }

    @Test
    fun declinedRegionIsReportedAsRemovedOnTheDevice() {
        val p = revPack("R1")
        val r = ReportState.of("bayern", p, emptySet(), null, RegionDlState.Idle, null, declined = true)
        assertEquals("removed", r.state)
        assertEquals("Deleted on the device", r.message)
        // Not declined: queued as before
        assertEquals("queued", ReportState.of("bayern", p, emptySet(), null, RegionDlState.Idle, null).state)
    }

    // ---- shared files (H1) ----

    private fun groupPack(id: String, install: Boolean = false, group: String = "bayern-nord", name: String = "$group-ab12cd34-tiles.tar") =
        RegionPack(
            id, "Name $id",
            listOf(
                RegionFile(RegionFileKind.MAP, "$id.pmtiles", "$id.pmtiles", 100, sha),
                RegionFile(RegionFileKind.ROUTING, name, "routing.tar", 50, sha),
            ),
            source = RegionSource.HOME_ASSISTANT, routingGroup = group, install = install,
        )

    private fun holder(p: RegionPack, kinds: Set<RegionFileKind> = emptySet(), record: Boolean = false) =
        FileReferences.Holder(p, kinds, record)

    @Test
    fun sharedRoutingFileStaysWhileAnotherRegionOfTheGroupIsInstalled() {
        val a = groupPack("oberpfalz")
        val b = groupPack("niederbayern")
        val holders = listOf(holder(a, all, true), holder(b, setOf(RegionFileKind.MAP, RegionFileKind.ROUTING), true))
        val routing = a.file(RegionFileKind.ROUTING)!!
        assertTrue(FileReferences.isReferenced(routing, "oberpfalz", holders))
        assertEquals(listOf(RegionFileKind.MAP), FileReferences.deletable(a, holders).map { it.kind })
        val keep = HaAutoInstallPolicy.keepFile("oberpfalz", holders)
        assertTrue(keep(routing))
        assertFalse(keep(a.file(RegionFileKind.MAP)!!))
        assertEquals(listOf("Name niederbayern"), FileReferences.sharedWith(a, holders))
    }

    @Test
    fun sharedFileGoesWhenNobodyElseNeedsIt() {
        val a = groupPack("oberpfalz")
        // The neighbour has only the shared file on disk (which says nothing): not a reason to keep it
        val b = groupPack("niederbayern")
        val holders = listOf(holder(a, all, true), holder(b, setOf(RegionFileKind.ROUTING)))
        assertEquals(2, FileReferences.deletable(a, holders).size)
        assertTrue(FileReferences.sharedWith(a, holders).isEmpty())
        assertFalse(FileReferences.isReferenced(a.file(RegionFileKind.ROUTING)!!, "oberpfalz", holders))
    }

    @Test
    fun aNeighbourThatTheOwnerWantsKeepsTheSharedFile() {
        val a = groupPack("oberpfalz")
        val b = groupPack("niederbayern", install = true)
        val holders = listOf(holder(a, all, true), holder(b))
        assertTrue(FileReferences.isReferenced(a.file(RegionFileKind.ROUTING)!!, "oberpfalz", holders))
    }

    @Test
    fun aNeighbourWithAnInstallRecordKeepsTheSharedFile() {
        val a = groupPack("oberpfalz")
        val b = groupPack("niederbayern")
        assertTrue(FileReferences.isReferenced(a.file(RegionFileKind.ROUTING)!!, "oberpfalz", listOf(holder(b, record = true))))
    }

    @Test
    fun differentRoutingNamesAreNotShared() {
        val a = groupPack("oberpfalz", name = "bayern-nord-11111111-tiles.tar")
        val b = groupPack("niederbayern", name = "bayern-nord-22222222-tiles.tar")
        val holders = listOf(holder(b, all, true))
        assertFalse(FileReferences.isReferenced(a.file(RegionFileKind.ROUTING)!!, "oberpfalz", holders))
    }

    @Test
    fun removalSkipsSharedFilesAndKeepsTheirPartialDownloads() {
        val root = java.nio.file.Files.createTempDirectory("shared").toFile()
        try {
            val dirs: KindDirs = { java.io.File(root, it.dirName).also { d -> d.mkdirs() } }
            val a = groupPack("oberpfalz")
            val b = groupPack("niederbayern")
            java.io.File(dirs(RegionFileKind.MAP), "oberpfalz.pmtiles").writeText("m")
            val shared = java.io.File(dirs(RegionFileKind.ROUTING), a.file(RegionFileKind.ROUTING)!!.name)
            shared.writeText("r")
            java.io.File(dirs(RegionFileKind.ROUTING), shared.name + ".part").writeText("p")
            val keep = HaAutoInstallPolicy.keepFile("oberpfalz", listOf(holder(b, setOf(RegionFileKind.MAP), true)))
            RegionStore.deletePack(dirs, a, keep)
            assertFalse(java.io.File(dirs(RegionFileKind.MAP), "oberpfalz.pmtiles").exists())
            assertTrue(shared.exists())
            assertTrue(java.io.File(dirs(RegionFileKind.ROUTING), shared.name + ".part").exists())
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun removeDecisionUsesTheFactsOthers() {
        val a = groupPack("oberpfalz").copy(remove = true)
        val b = groupPack("niederbayern")
        val f = facts(a, kinds = all).copy(others = listOf(holder(b, setOf(RegionFileKind.MAP), true)))
        assertEquals(AutoAction.Remove, decide(f))
        assertTrue(HaAutoInstallPolicy.keepFile(f)(a.file(RegionFileKind.ROUTING)!!))
        assertFalse(HaAutoInstallPolicy.keepFile(f)(a.file(RegionFileKind.MAP)!!))
    }

    // ---- network rules (M4) ----

    @Test
    fun ownerNetworkIsUnmeteredOrNonRoamingWithTheMobileSetting() {
        assertEquals(NetworkRequirement.UNMETERED, HaAutoInstallPolicy.ownerNetwork(false))
        assertEquals(NetworkRequirement.NOT_ROAMING, HaAutoInstallPolicy.ownerNetwork(true))
    }

    @Test
    fun networkEligibility() {
        // Default: unmetered only
        assertTrue(NetworkEligibility.eligible(false, notMetered = true, validated = false, notRoaming = false))
        assertFalse(NetworkEligibility.eligible(false, notMetered = false, validated = true, notRoaming = true))
        // Mobile data allowed (hotspot): validated and not roaming
        assertTrue(NetworkEligibility.eligible(true, notMetered = false, validated = true, notRoaming = true))
        assertFalse(NetworkEligibility.eligible(true, notMetered = false, validated = false, notRoaming = true))
        assertFalse(NetworkEligibility.eligible(true, notMetered = true, validated = true, notRoaming = false))
    }

    // ---- report truncation (L2) ----

    @Test
    fun overlongReportDropsTheLeastImportantFirstAndSaysSo() {
        val absent = (1..100).map { RegionReport("absent-$it", "absent") }
        val installed = (1..60).map { RegionReport("inst-$it", "installed", "v", 100, "m".repeat(150), 5, 5) }
        val text = DeviceReportBuilder.build("abcd1234", "n", "1", absent + installed)!!
        assertTrue(text.toByteArray(Charsets.UTF_8).size <= DeviceReportBuilder.MAX_BYTES)
        val root = parse(text)
        assertEquals("true", str(root, "truncated"))
        val ids = (root["regions"] as JsonArray).map { str(it as JsonObject, "id") }
        // Every installed region is still there, the ones with nothing to say went first (oldest first)
        assertTrue(ids.count { it.startsWith("inst-") } >= 50)
        val droppedAbsent = absent.map { it.id }.filter { it !in ids }
        assertTrue(droppedAbsent.isNotEmpty())
        assertEquals(absent.map { it.id }.take(droppedAbsent.size), droppedAbsent)
    }

    @Test
    fun smallReportIsNotMarkedTruncated() {
        val text = DeviceReportBuilder.build("abcd1234", "n", "1", listOf(RegionReport("aa", "absent")))!!
        assertFalse(parse(text).containsKey("truncated"))
    }

    @Test
    fun dropOrderIsAbsentRemovedQueuedFailedDownloadingInstalled() {
        val list = listOf("installed", "downloading", "failed", "queued", "removed", "absent").map { RegionReport("id-$it", it) }
        var rest = list
        val order = mutableListOf<String>()
        repeat(list.size) {
            val dropped = rest.first { r -> DeviceReportBuilder.dropOne(rest).none { it.id == r.id } }
            order.add(dropped.state)
            rest = DeviceReportBuilder.dropOne(rest)
        }
        assertEquals(listOf("absent", "removed", "queued", "failed", "downloading", "installed"), order)
    }

    @Test
    fun reportOnlyContainsIdsTheAddOnAccepts() {
        val text = DeviceReportBuilder.build(
            "abcd1234", "n", "1",
            listOf(RegionReport("Upper", "absent"), RegionReport("a", "absent"), RegionReport("ok-1", "absent"), RegionReport("x".repeat(60), "absent")),
        )!!
        assertEquals(listOf("ok-1"), (parse(text)["regions"] as JsonArray).map { str(it as JsonObject, "id") })
    }

    @Test
    fun runningDownloadReportsItsSmoothedRateAndOthersReportZero() {
        val p = pack(install = true)
        assertEquals(1234.5, report(p, dl = RegionDlState.Downloading(50, 150, bytesPerSecond = 1234.5)).bytesPerSecond, 0.0)
        assertEquals(0.0, report(p, dl = RegionDlState.Waiting(true, queuePosition = 2)).bytesPerSecond, 0.0)
        val text = DeviceReportBuilder.build(
            "abcd1234-ef", "car", "1",
            listOf(
                RegionReport("bayern", "downloading", bytesPerSecond = 2048.0),
                RegionReport("hessen", "downloading", bytesPerSecond = Double.NaN),
                RegionReport("sachsen", "queued", bytesPerSecond = -5.0),
            ),
        )!!
        val regions = (parse(text)["regions"] as JsonArray).map { it as JsonObject }
        assertEquals("2048.0", str(regions[0], "bytesPerSecond"))
        // Unknown, not a number or negative: the field is left out
        assertFalse(regions[1].containsKey("bytesPerSecond"))
        assertFalse(regions[2].containsKey("bytesPerSecond"))
    }

    @Test
    fun etaEstimatorExposesTheSmoothedRate() {
        val eta = EtaEstimator()
        assertEquals(0.0, eta.bytesPerSecond, 0.0)
        eta.update(0, 0, 10_000)
        eta.update(1_000, 1_000, 10_000)
        assertEquals(1000.0, eta.bytesPerSecond, 1.0)
    }
}
