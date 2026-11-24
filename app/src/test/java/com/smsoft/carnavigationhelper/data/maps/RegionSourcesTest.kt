package com.smsoft.carnavigationhelper.data.maps

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RegionSourcesTest {
    private fun sha(c: Char) = c.toString().repeat(64)

    private fun file(kind: RegionFileKind, name: String, sha: Char) =
        RegionFile(kind, name, "/api/regions/files/x/$name", 100, sha(sha))

    private fun pack(
        id: String,
        mapSha: Char = 'a',
        version: String = "",
        source: RegionSource = RegionSource.BUILT_IN,
        withRouting: Boolean = false,
        routingSha: Char = 'r',
    ) = RegionPack(
        id, "Name $id",
        listOfNotNull(
            file(RegionFileKind.MAP, "$id.pmtiles", mapSha),
            if (withRouting) file(RegionFileKind.ROUTING, "$id-tiles.tar", routingSha) else null,
        ),
        version = version, source = source,
    )

    private fun fixture() = javaClass.getResource("/regions/ha_catalogue.json")!!.readText()

    // Parser

    @Test
    fun haCatalogueFixtureIsParsed() {
        val packs = RegionCatalogue.parseHaPacks(fixture())
        // The region that is still hashing comes with state "hashing" and files: [] and is not listed
        assertEquals(listOf("oberpfalz", "niederbayern", "oberbayern"), packs.map { it.id })
        val op = packs[0]
        assertEquals(RegionSource.HOME_ASSISTANT, op.source)
        assertEquals("2026-11-10", op.version)
        assertEquals("2026-11-10T04:00:00Z", op.updatedAt)
        assertEquals("bayern-nord", op.routingGroup)
        assertNull(packs[2].routingGroup)
        assertEquals(65959026L, op.file(RegionFileKind.MAP)!!.bytes)
        assertEquals("/api/regions/files/oberpfalz/map.pmtiles", op.file(RegionFileKind.MAP)!!.urlPath)
        assertEquals("bayern-nord-51241e64-tiles.tar", op.file(RegionFileKind.ROUTING)!!.name)
        assertNotNull(op.file(RegionFileKind.PLACES))
        assertTrue(op.install)
        assertEquals("2026-11-16T09:00:00Z", op.installRevision)
        assertEquals("", packs[2].installRevision)
    }

    @Test
    fun groupedRegionsNameTheSameRoutingFileAndUrl() {
        val packs = RegionCatalogue.parseHaPacks(fixture())
        val a = packs.first { it.id == "oberpfalz" }.file(RegionFileKind.ROUTING)!!
        val b = packs.first { it.id == "niederbayern" }.file(RegionFileKind.ROUTING)!!
        assertEquals(a.name, b.name)
        assertEquals(a.urlPath, b.urlPath)
        assertEquals(a.sha256, b.sha256)
    }

    @Test
    fun hashingRegionIsDroppedByBothParsers() {
        assertTrue(RegionCatalogue.parseHaPacks(fixture()).none { it.id == "hashing-only" })
        assertTrue(RegionCatalogue.parsePacks(fixture()).none { it.id == "hashing-only" })
    }

    @Test
    fun haDownloadUrlIsRelativeToBase() {
        val f = RegionCatalogue.parseHaPacks(fixture())[0].file(RegionFileKind.MAP)!!
        assertEquals(
            "http://192.168.8.233:8099/api/regions/files/oberpfalz/map.pmtiles",
            RegionCatalogue.downloadUrl("http://192.168.8.233:8099/", f.urlPath),
        )
    }

    @Test
    fun haEntryWithoutNameGetsOneFromTheId() {
        val text = """{"regions":[{"id":"aa","name":"A","files":[{"kind":"map","url":"/api/regions/files/aa/map.pmtiles","sizeBytes":5,"sha256":"${sha('b')}"}]}]}"""
        assertEquals("aa.pmtiles", RegionCatalogue.parseHaPacks(text)[0].files[0].name)
    }

    // Merge and precedence

    @Test
    fun haPackWinsWhileReachable() {
        val built = pack("x", 'a')
        val ha = pack("x", 'b', "v2", RegionSource.HOME_ASSISTANT)
        val merged = RegionMerge.merge(listOf(built), listOf(ha), haReachable = true).single()
        assertEquals(RegionSource.HOME_ASSISTANT, merged.downloadSource)
        assertTrue(merged.onHa)
        assertTrue(merged.downloadable)
        assertEquals(sha('b'), merged.pack.file(RegionFileKind.MAP)!!.sha256)
    }

    @Test
    fun builtInIsUsedWhenHaIsNotReachable() {
        val built = pack("x", 'a')
        val ha = pack("x", 'b', "v2", RegionSource.HOME_ASSISTANT)
        val merged = RegionMerge.merge(listOf(built), listOf(ha), haReachable = false).single()
        assertEquals(RegionSource.BUILT_IN, merged.downloadSource)
        assertTrue(merged.onHa)
        assertTrue(merged.downloadable)
    }

    @Test
    fun haOnlyRegionIsListedButNotDownloadableWhenUnreachable() {
        val ha = pack("only", source = RegionSource.HOME_ASSISTANT)
        val reachable = RegionMerge.merge(emptyList(), listOf(ha), true).single()
        assertTrue(reachable.downloadable)
        val gone = RegionMerge.merge(emptyList(), listOf(ha), false).single()
        assertFalse(gone.downloadable)
        assertEquals(RegionSource.HOME_ASSISTANT, gone.downloadSource)
    }

    @Test
    fun mergeOrdersBuiltInFirstThenHaOnlyByName() {
        val built = listOf(pack("b1"), pack("a1"))
        val ha = listOf(pack("z", source = RegionSource.HOME_ASSISTANT), pack("m", source = RegionSource.HOME_ASSISTANT), pack("a1", 'c', source = RegionSource.HOME_ASSISTANT))
        assertEquals(listOf("b1", "a1", "m", "z"), RegionMerge.merge(built, ha, true).map { it.id })
    }

    @Test
    fun withoutHaNothingIsOnHa() {
        assertFalse(RegionMerge.merge(listOf(pack("x")), emptyList(), false).single().onHa)
    }

    // Update detection

    private val mapOnly = setOf(RegionFileKind.MAP)

    @Test
    fun updateWhenInstallRecordShaDiffers() {
        val ha = pack("x", 'b', "v2", RegionSource.HOME_ASSISTANT)
        val info = InstalledInfo("v1", mapOf(RegionFileKind.MAP to sha('a')))
        assertTrue(RegionMerge.updateAvailable(ha, mapOnly, info, null))
        assertEquals(mapOnly, RegionMerge.staleKinds(ha, mapOnly, info, null))
    }

    @Test
    fun noUpdateWhenShaMatches() {
        val ha = pack("x", 'b', "v2", RegionSource.HOME_ASSISTANT)
        val info = InstalledInfo("v2", mapOf(RegionFileKind.MAP to sha('B')))
        assertFalse(RegionMerge.updateAvailable(ha, mapOnly, info, null))
    }

    @Test
    fun builtInShaIsTheInstalledOneWhenThereIsNoRecord() {
        val built = pack("x", 'a')
        val same = pack("x", 'a', "v1", RegionSource.HOME_ASSISTANT)
        val newer = pack("x", 'b', "v2", RegionSource.HOME_ASSISTANT)
        assertFalse(RegionMerge.updateAvailable(same, mapOnly, null, built))
        assertTrue(RegionMerge.updateAvailable(newer, mapOnly, null, built))
    }

    @Test
    fun noUpdateWhenNothingIsInstalledOrNothingKnown() {
        val ha = pack("x", 'b', "v2", RegionSource.HOME_ASSISTANT)
        assertFalse(RegionMerge.updateAvailable(ha, emptySet(), InstalledInfo("v1", mapOf(RegionFileKind.MAP to sha('a'))), null))
        // Installed, but no record and no built-in file: nothing to compare
        assertFalse(RegionMerge.updateAvailable(ha, mapOnly, null, null))
    }

    @Test
    fun versionIsUsedOnlyWithoutAnyHash() {
        val ha = pack("x", 'b', "v2", RegionSource.HOME_ASSISTANT)
        assertTrue(RegionMerge.updateAvailable(ha, mapOnly, InstalledInfo("v1", emptyMap()), null))
        assertFalse(RegionMerge.updateAvailable(ha, mapOnly, InstalledInfo("v2", emptyMap()), null))
        // The hash is the truth: same hash, other version label, no update
        val info = InstalledInfo("v1", mapOf(RegionFileKind.MAP to sha('b')))
        assertFalse(RegionMerge.updateAvailable(ha, mapOnly, info, null))
    }

    @Test
    fun onlyChangedKindsAreStale() {
        val ha = pack("x", 'a', "v2", RegionSource.HOME_ASSISTANT, withRouting = true, routingSha = 'z')
        val info = InstalledInfo("v1", mapOf(RegionFileKind.MAP to sha('a'), RegionFileKind.ROUTING to sha('r')))
        val installed = setOf(RegionFileKind.MAP, RegionFileKind.ROUTING)
        assertEquals(setOf(RegionFileKind.ROUTING), RegionMerge.staleKinds(ha, installed, info, null))
        // A kind that is not installed is missing, not stale
        assertEquals(emptySet<RegionFileKind>(), RegionMerge.staleKinds(ha, mapOnly, info, null))
    }

    // Target choice (source precedence at download time)

    private fun choose(builtIn: RegionPack?, ha: RegionPack?, reachable: Boolean, configured: Boolean = true) =
        RegionTargetRules.choose(builtIn, ha, reachable, configured, "http://ha:8099", " tok ", "http://maps")

    @Test
    fun targetIsHaWithBearerWhenReachable() {
        val choice = choose(pack("x"), pack("x", 'b', source = RegionSource.HOME_ASSISTANT), true) as TargetChoice.Use
        assertEquals("http://ha:8099", choice.target.baseUrl)
        assertEquals(mapOf("Authorization" to "Bearer tok"), choice.target.headers)
    }

    @Test
    fun targetFallsBackToBuiltInWithoutHeaders() {
        val choice = choose(pack("x"), pack("x", 'b', source = RegionSource.HOME_ASSISTANT), false) as TargetChoice.Use
        assertEquals("http://maps", choice.target.baseUrl)
        assertTrue(choice.target.headers.isEmpty())
    }

    @Test
    fun haOnlyRegionWaitsForHaOrIsUnknown() {
        val ha = pack("x", source = RegionSource.HOME_ASSISTANT)
        assertEquals(TargetChoice.WaitForHomeAssistant, choose(null, ha, false))
        assertEquals(TargetChoice.Unknown, choose(null, null, false, configured = false))
    }

    // Resume decisions and headers

    private val sha = "a".repeat(64)
    private fun meta(etag: String? = "\"e\"", lastModified: String? = null, size: Long = 100, sha256: String = sha) =
        PartMeta(sha256, size, etag, lastModified)

    @Test
    fun resumeDecisions() {
        assertEquals(ResumeDecision.Fresh, ResumeRules.decide(0, 100, meta(), sha))
        assertEquals(ResumeDecision.Fresh, ResumeRules.decide(101, 100, meta(), sha))
        assertEquals(ResumeDecision.Complete, ResumeRules.decide(100, 100, meta(), sha))
        assertEquals(ResumeDecision.Resume(40, "\"e\""), ResumeRules.decide(40, 100, meta(), sha))
        // The built-in server sends no validator: the part is still tied to the entry by its meta file
        assertEquals(ResumeDecision.Resume(40, null), ResumeRules.decide(40, 100, meta(etag = null), sha))
        assertEquals(
            ResumeDecision.Resume(40, "Mon, 16 Nov 2026 08:00:00 GMT"),
            ResumeRules.decide(40, 100, meta(etag = null, lastModified = "Mon, 16 Nov 2026 08:00:00 GMT"), sha),
        )
        // A weak validator cannot guard a range
        assertEquals(ResumeDecision.Fresh, ResumeRules.decide(40, 100, meta(etag = "W/\"e\""), sha))
    }

    @Test
    fun partWithoutMatchingMetaIsNeverContinuedNorTrusted() {
        // No meta (an older build, or the built-in server started it): start again, even when complete
        assertEquals(ResumeDecision.Fresh, ResumeRules.decide(40, 100, null, sha))
        assertEquals(ResumeDecision.Fresh, ResumeRules.decide(100, 100, null, sha))
        // The catalogue SHA-256 or the size changed since the part was started
        assertEquals(ResumeDecision.Fresh, ResumeRules.decide(40, 100, meta(sha256 = "b".repeat(64)), sha))
        assertEquals(ResumeDecision.Fresh, ResumeRules.decide(100, 100, meta(sha256 = "b".repeat(64)), sha))
        assertEquals(ResumeDecision.Fresh, ResumeRules.decide(40, 120, meta(size = 100), sha))
        // Upper / lower case of the hash does not matter
        assertEquals(ResumeDecision.Complete, ResumeRules.decide(100, 100, meta(sha256 = sha.uppercase()), sha))
    }

    @Test
    fun partMetaRoundTripsAndRejectsGarbage() {
        val m = PartMeta(sha, 123, "\"abc\"", "Mon, 16 Nov 2026 08:00:00 GMT")
        assertEquals(m, PartMeta.decode(m.encode()))
        assertEquals(PartMeta(sha, 5, null, null), PartMeta.decode(PartMeta(sha, 5).encode()))
        assertNull(PartMeta.decode(null))
        assertNull(PartMeta.decode(""))
        assertNull(PartMeta.decode("size=5\n"))
        assertNull(PartMeta.decode("sha256=$sha\nsize=x\n"))
        // An ETag with a line break can not forge a second field
        assertEquals("\"a b\"", PartMeta.decode(PartMeta(sha, 5, "\"a\nsize=9 b\"").encode())!!.etag?.replace("size=9 ", ""))
    }

    @Test
    fun rangeHeaders() {
        assertTrue(ResumeRules.headers(0, "\"e\"").isEmpty())
        assertEquals(mapOf("Range" to "bytes=40-"), ResumeRules.headers(40, null))
        assertEquals(mapOf("Range" to "bytes=40-", "If-Range" to "\"e\""), ResumeRules.headers(40, "\"e\""))
        assertEquals(mapOf("Range" to "bytes=40-"), ResumeRules.headers(40, "W/\"e\""))
    }

    // Network constraints

    @Test
    fun networkRuleDefaultsToUnmeteredWifi() {
        assertEquals(NetworkRequirement.UNMETERED, RegionDlRules.requirement(false))
        assertEquals(NetworkRequirement.ANY, RegionDlRules.requirement(true))
    }

    // Connection state

    @Test
    fun connectionStates() {
        assertEquals(HaConnection.REACHABLE, HaConfig.connectionFor(200))
        assertEquals(HaConnection.UNAUTHORIZED, HaConfig.connectionFor(401))
        assertEquals(HaConnection.UNAUTHORIZED, HaConfig.connectionFor(403))
        assertEquals(HaConnection.UNREACHABLE, HaConfig.connectionFor(502))
        assertEquals(HaConnection.UNREACHABLE, HaConfig.connectionFor(404))
    }

    @Test
    fun configuredNeedsHttpAddressAndToken() {
        assertTrue(HaConfig.isConfigured("http://192.168.8.233:8099/", "t"))
        assertFalse(HaConfig.isConfigured("", "t"))
        assertFalse(HaConfig.isConfigured("http://x", " "))
        assertFalse(HaConfig.isConfigured("ftp://x", "t"))
        assertEquals("http://h:1", HaConfig.base("http://h:1//"))
    }

    // Probe throttle

    @Test
    fun probeThrottle() {
        assertTrue(ProbeThrottle.allow(1_000, null, false))
        assertFalse(ProbeThrottle.allow(10_000, 1_000, false))
        assertTrue(ProbeThrottle.allow(16_001, 1_000, false))
        assertTrue(ProbeThrottle.allow(2_000, 1_000, true))
        // The clock went back
        assertTrue(ProbeThrottle.allow(500, 1_000, false))
    }

    // ETA

    @Test
    fun etaFromSteadySpeed() {
        val eta = EtaEstimator()
        assertNull(eta.update(0, 0, 10_000))
        assertNull(eta.update(1_000, 1_000, 10_000))
        // 1000 B/s, 8000 left after 2 s
        val seconds = eta.update(2_000, 2_000, 10_000)!!
        assertTrue("eta $seconds", seconds in 8..9)
    }

    @Test
    fun etaIsNullWithoutProgress() {
        val eta = EtaEstimator()
        eta.update(0, 0, 100)
        assertNull(eta.update(5_000, 0, 100))
    }

    // Install record text

    @Test
    fun installedCodecRoundTrip() {
        val info = InstalledInfo("2026-11-10", mapOf(RegionFileKind.MAP to sha('a'), RegionFileKind.PLACES to sha('c')))
        assertEquals(info, InstalledCodec.decode(InstalledCodec.encode(info)))
        assertNull(InstalledCodec.decode(null))
        assertNull(InstalledCodec.decode("garbage"))
        assertEquals(InstalledInfo("", emptyMap()), InstalledCodec.decode("|"))
    }
}
