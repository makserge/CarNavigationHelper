package com.smsoft.carnavigationhelper.data.maps

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RegionCatalogueInstallFlagsTest {
    private val hash = "b".repeat(64)

    private fun entry(extra: String) =
        "{\"id\":\"xx\",\"name\":\"X\",\"files\":[{\"kind\":\"map\",\"name\":\"xx.pmtiles\",\"url\":\"f/x.pmtiles\"," +
            "\"sizeBytes\":10,\"sha256\":\"$hash\"}]$extra}"

    private fun parse(extra: String) = RegionCatalogue.parseHaPacks("{\"regions\":[" + entry(extra) + "]}").single()

    @Test
    fun flagsDefaultToFalseWhenMissing() {
        val p = parse("")
        assertFalse(p.install)
        assertFalse(p.remove)
    }

    @Test
    fun readsInstallAndRemove() {
        assertTrue(parse(",\"install\":true").install)
        assertTrue(parse(",\"remove\":true").remove)
        val both = parse(",\"install\":true,\"remove\":true")
        assertTrue(both.install && both.remove)
    }

    @Test
    fun toleratesOddValues() {
        assertFalse(parse(",\"install\":null").install)
        assertFalse(parse(",\"install\":\"no\",\"remove\":[1]").install)
        assertTrue(parse(",\"install\":\"true\"").install)
        assertFalse(parse(",\"remove\":false").remove)
    }

    @Test
    fun builtInCatalogueNeverCarriesTheFlags() {
        val text = "{\"regions\":[{\"id\":\"x\",\"name\":\"X\",\"fileName\":\"x.pmtiles\",\"sizeBytes\":1," +
            "\"sha256\":\"$hash\",\"urlPath\":\"x\",\"install\":true,\"remove\":true}]}"
        val p = RegionCatalogue.parsePacks(text).single()
        assertFalse(p.install)
        assertFalse(p.remove)
    }

    @Test
    fun revisionsAreReadTolerantly() {
        assertEquals("", parse("").installRevision)
        assertEquals("2026-11-16T09:00:00Z", parse(",\"installRevision\":\"2026-11-16T09:00:00Z\"").installRevision)
        assertEquals("R2", parse(",\"removeRevision\":\" R2 \"").removeRevision)
        // Numbers and odd values do not break the entry
        assertEquals("17", parse(",\"installRevision\":17").installRevision)
        assertEquals("", parse(",\"installRevision\":null").installRevision)
        assertEquals("", parse(",\"installRevision\":[1]").installRevision)
    }

    @Test
    fun builtInCatalogueNeverCarriesRevisions() {
        val text = "{\"regions\":[{\"id\":\"x\",\"name\":\"X\",\"fileName\":\"x.pmtiles\",\"sizeBytes\":1," +
            "\"sha256\":\"$hash\",\"urlPath\":\"x\",\"installRevision\":\"R\"}]}"
        assertEquals("", RegionCatalogue.parsePacks(text).single().installRevision)
    }

    private fun entryWith(id: String, kind: String, name: String, group: String? = null): String =
        "{\"id\":\"$id\",\"name\":\"N\"" + (group?.let { ",\"routingGroup\":\"$it\"" } ?: "") +
            ",\"files\":[{\"kind\":\"map\",\"name\":\"$id.pmtiles\",\"url\":\"f/m\",\"sizeBytes\":10,\"sha256\":\"$hash\"}," +
            "{\"kind\":\"$kind\",\"name\":\"$name\",\"url\":\"f/r\",\"sizeBytes\":10,\"sha256\":\"$hash\"}]}"

    private fun parseAll(vararg entries: String) = RegionCatalogue.parseHaPacks("{\"regions\":[" + entries.joinToString(",") + "]}")

    @Test
    fun catalogueCanNotNameFilesOfOtherRegions() {
        val packs = parseAll(
            entryWith("good", "routing", "good-tiles.tar"),
            entryWith("steal", "routing", "good-tiles.tar"),
            entryWith("steal2", "places", "good-places.sqlite"),
            entryWith("grouped", "routing", "bayern-nord-51241e64-tiles.tar", group = "bayern-nord"),
            entryWith("nogroup", "routing", "bayern-nord-51241e64-tiles.tar"),
        )
        assertEquals(listOf("good", "grouped"), packs.map { it.id })
    }

    @Test
    fun entryNamingABuiltInMapFileIsRejected() {
        val text = "{\"regions\":[{\"id\":\"x\",\"remove\":true,\"name\":\"X\",\"files\":[{\"kind\":\"map\"," +
            "\"name\":\"germany.pmtiles\",\"url\":\"f\",\"sizeBytes\":10,\"sha256\":\"$hash\"}]}]}"
        assertTrue(RegionCatalogue.parseHaPacks(text).isEmpty())
    }

    @Test
    fun invalidIdIsRejected() {
        assertTrue(parseAll(entryWith("Bad Id", "routing", "Bad Id-tiles.tar")).isEmpty())
    }
}
