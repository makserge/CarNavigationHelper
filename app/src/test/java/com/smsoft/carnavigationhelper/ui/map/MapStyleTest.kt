package com.smsoft.carnavigationhelper.ui.map

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class MapStyleTest {
    private fun parse(json: String): JsonObject = Json.parseToJsonElement(json).jsonObject
    private fun styleOf(path: String, dark: Boolean = false, glyphs: String? = null) =
        parse(MapStyle.json(path, dark, glyphs))

    private fun source(style: JsonObject, i: Int = 0) =
        style["sources"]!!.jsonObject["${MapStyle.SOURCE_PREFIX}$i"]!!.jsonObject

    private fun layers(style: JsonObject) = style["layers"]!!.jsonArray.map { it.jsonObject }
    private fun type(layer: JsonObject) = layer["type"]!!.jsonPrimitive.content
    private fun id(layer: JsonObject) = layer["id"]!!.jsonPrimitive.content

    @Test
    fun styleIsValidJsonVersion8() {
        val style = styleOf("/storage/emulated/0/Android/data/app/files/maps/oberpfalz.pmtiles")
        assertEquals("8", style["version"]!!.jsonPrimitive.content)
        assertTrue(style["layers"] is JsonArray)
    }

    @Test
    fun tileFileIsReferencedAsPmtilesFileUrl() {
        val path = "/data/maps/oberpfalz.pmtiles"
        assertEquals("pmtiles://file://$path", source(styleOf(path))["url"]!!.jsonPrimitive.content)
    }

    @Test
    fun pathWithQuoteOrBackslashCannotBreakTheStyle() {
        val path = "/odd \"folder\"/back\\slash/oberpfalz.pmtiles"
        assertEquals("pmtiles://file://$path", source(styleOf(path))["url"]!!.jsonPrimitive.content)
    }

    @Test
    fun withoutGlyphsUrlThereAreNoLabels() {
        val style = styleOf("/x.pmtiles")
        assertTrue(!style.containsKey("glyphs"))
        assertTrue("text-field" !in style.toString()) // icon-only POI symbols may stay
    }

    @Test
    fun withGlyphsUrlThereAreLabelsInTheBundledFont() {
        val style = styleOf("/x.pmtiles", glyphs = MapStyle.ASSET_GLYPHS)
        assertEquals(MapStyle.ASSET_GLYPHS, style["glyphs"]!!.jsonPrimitive.content)
        val symbols = layers(style).filter { type(it) == "symbol" }
        assertTrue(symbols.size >= 4)
        for (s in symbols) {
            val font = s["layout"]!!.jsonObject["text-font"]!!.jsonArray.single().jsonPrimitive.content
            assertEquals(MapStyle.FONT, font)
        }
    }

    @Test
    fun everyRegionLayerUsesItsOwnSourceAndTheBackgroundIsShared() {
        val style = parse(MapStyle.json(listOf("/a.pmtiles", "/b.pmtiles"), glyphsUrl = MapStyle.ASSET_GLYPHS))
        assertEquals(2, style["sources"]!!.jsonObject.size)
        val all = layers(style)
        assertEquals(1, all.count { type(it) == "background" })
        for (layer in all.filter { type(it) != "background" }) {
            val i = id(layer).substringAfterLast("-")
            assertEquals("${MapStyle.SOURCE_PREFIX}$i", layer["source"]!!.jsonPrimitive.content)
            assertTrue(layer.containsKey("source-layer"))
        }
        assertEquals(all.map(::id).size, all.map(::id).toSet().size)
    }

    @Test
    fun twoRegionsGiveTwiceTheLayersOfOne() {
        val one = layers(parse(MapStyle.json(listOf("/a.pmtiles")))).size - 1
        val two = layers(parse(MapStyle.json(listOf("/a.pmtiles", "/b.pmtiles")))).size - 1
        assertEquals(one * 2, two)
    }

    @Test
    fun noRegionGivesOnlyTheBackground() {
        val all = layers(parse(MapStyle.json(emptyList())))
        assertEquals(listOf("background"), all.map(::id))
    }

    @Test
    fun nightStyleUsesDarkColours() {
        val day = layers(styleOf("/x.pmtiles", dark = false)).first()["paint"]!!.jsonObject["background-color"]!!.jsonPrimitive.content
        val night = layers(styleOf("/x.pmtiles", dark = true)).first()["paint"]!!.jsonObject["background-color"]!!.jsonPrimitive.content
        assertEquals(MapStyle.DAY.background, day)
        assertEquals(MapStyle.NIGHT.background, night)
        assertNotEquals(day, night)
    }

    @Test
    fun attributionIsOnTheFirstSourceOnly() {
        val style = parse(MapStyle.json(listOf("/a.pmtiles", "/b.pmtiles")))
        assertTrue(MapStyle.ATTRIBUTION.contains("OpenStreetMap contributors"))
        assertEquals(MapStyle.ATTRIBUTION, source(style, 0)["attribution"]!!.jsonPrimitive.content)
        assertTrue(!source(style, 1).containsKey("attribution"))
    }
}
