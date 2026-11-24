package com.smsoft.carnavigationhelper.ui.map

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MapIconsTest {
    private fun style(dark: Boolean = false, glyphs: String? = MapStyle.ASSET_GLYPHS, icons: Boolean = true): JsonObject =
        Json.parseToJsonElement(MapStyle.json(listOf("/x.pmtiles"), dark, glyphs, true, 1f, icons)).jsonObject

    private fun layers(s: JsonObject) = s["layers"]!!.jsonArray.map { it.jsonObject }

    private fun id(l: JsonObject) = l["id"]!!.jsonPrimitive.content

    private fun walk(e: JsonElement, f: (JsonElement) -> Unit) {
        f(e)
        when (e) {
            is JsonObject -> e.values.forEach { walk(it, f) }
            is JsonArray -> e.forEach { walk(it, f) }
            else -> {}
        }
    }

    /** Every image name inside the icon-image expressions of the style. */
    private fun referencedImages(s: JsonObject): Set<String> {
        val out = mutableSetOf<String>()
        for (l in layers(s)) {
            val img = l["layout"]?.jsonObject?.get("icon-image") ?: continue
            walk(img) { e ->
                if (e is JsonPrimitive && e.isString && (e.content.startsWith("shield-") || e.content.startsWith("poi-"))) {
                    out += e.content
                }
            }
        }
        return out
    }

    @Test
    fun registryHasUniqueNamesAndAllKinds() {
        val names = MapIcons.required()
        assertEquals(names.size, names.toSet().size)
        assertEquals(2 * (MapIcons.Shield.entries.size + MapIcons.POI_ICONS.size), names.size)
        for (dark in listOf(false, true)) {
            val specs = MapIcons.specs(dark)
            assertEquals(MapIcons.Shield.entries.size, specs.count { it.kind == MapIcons.Kind.SHIELD })
            assertEquals(MapIcons.POI_ICONS.size, specs.count { it.kind == MapIcons.Kind.POI })
            assertTrue(specs.filter { it.kind == MapIcons.Kind.SHIELD }.all { it.ninePatch != null })
            assertTrue(specs.all { it.widthPx > 0 && it.heightPx > 0 })
            assertTrue(specs.filter { it.kind == MapIcons.Kind.POI }.all { it.glyph != MapIcons.Glyph.NONE })
        }
        assertTrue(names.all { it.endsWith("-night") == (it in MapIcons.requiredFor(true)) })
    }

    @Test
    fun ninePatchesLieInsideTheImage() {
        for (s in MapIcons.specs(false).filter { it.ninePatch != null }) {
            val n = s.ninePatch!!
            assertTrue(n.stretchX.first in 1 until n.stretchX.second && n.stretchX.second < s.widthPx)
            assertTrue(n.stretchY.first in 1 until n.stretchY.second && n.stretchY.second < s.heightPx)
            assertTrue(n.contentLeft < n.contentRight && n.contentRight <= s.widthPx)
            assertTrue(n.contentTop < n.contentBottom && n.contentBottom <= s.heightPx)
        }
    }

    @Test
    fun poiClassTableMapsToExistingIcons() {
        for (icon in MapIcons.POI_CLASS_TO_ICON.values + MapIcons.POI_SUBCLASS_TO_ICON.values) {
            assertTrue(icon, icon in MapIcons.POI_ICONS)
        }
        assertEquals("fuel", MapIcons.iconForPoi("fuel"))
        assertEquals("restaurant", MapIcons.iconForPoi("fast_food"))
        assertEquals("supermarket", MapIcons.iconForPoi("grocery"))
        assertEquals("charging", MapIcons.iconForPoi("x", "charging_station"))
        assertEquals("supermarket", MapIcons.iconForPoi("shop", "supermarket"))
        assertNull(MapIcons.iconForPoi("bus"))
        assertNull(MapIcons.iconForPoi(null))
        for (icon in MapIcons.POI_ICONS) {
            assertTrue(icon, MapIcons.POI_CLASS_TO_ICON.containsValue(icon) || MapIcons.POI_SUBCLASS_TO_ICON.containsValue(icon))
        }
        assertTrue(MapIcons.isMajor("fuel") && MapIcons.isMajor("charging") && !MapIcons.isMajor("cafe"))
    }

    @Test
    fun shieldColourByRoadClass() {
        assertEquals(MapIcons.Shield.BLUE, MapIcons.shieldFor("motorway"))
        assertEquals(MapIcons.Shield.YELLOW, MapIcons.shieldFor("trunk"))
        assertEquals(MapIcons.Shield.YELLOW, MapIcons.shieldFor("primary"))
        assertEquals(MapIcons.Shield.WHITE, MapIcons.shieldFor("tertiary"))
        assertEquals("#ffffff", MapIcons.Shield.BLUE.text(false))
        assertEquals("#111111", MapIcons.Shield.YELLOW.text(false))
    }

    @Test
    fun everyIconImageReferencedByTheStyleIsRegistered() {
        for (dark in listOf(false, true)) for (glyphs in listOf(MapStyle.ASSET_GLYPHS, null)) {
            val refs = referencedImages(style(dark, glyphs))
            assertTrue("poi icons referenced", refs.any { it.startsWith("poi-") })
            assertTrue(refs.toString(), refs.all { it in MapIcons.requiredFor(dark) })
            assertTrue(refs.none { it in MapIcons.requiredFor(!dark) })
        }
        assertTrue(referencedImages(style(glyphs = MapStyle.ASSET_GLYPHS)).any { it.startsWith("shield-") })
        assertTrue(referencedImages(style(glyphs = null)).none { it.startsWith("shield-") })
        assertEquals(4, referencedImages(style()).count { it.startsWith("shield-") })
    }

    @Test
    fun iconsOffMeansNoIconKeysAndNoSprite() {
        for (dark in listOf(false, true)) {
            val s = style(dark, icons = false)
            assertFalse(s.containsKey("sprite"))
            walk(s) { e -> if (e is JsonObject) assertTrue(e.keys.none { it.startsWith("icon-") }) }
        }
        assertFalse(style().containsKey("sprite"))
    }

    @Test
    fun shieldLayerFitsTheIconAroundTheRefAndMatchesOnClass() {
        val shield = layers(style()).single { id(it).startsWith("road-shield") }
        assertEquals("transportation_name", shield["source-layer"]!!.jsonPrimitive.content)
        val lay = shield["layout"]!!.jsonObject
        assertEquals("both", lay["icon-text-fit"]!!.jsonPrimitive.content)
        assertTrue(lay.containsKey("icon-text-fit-padding"))
        assertEquals("get", lay["text-field"]!!.jsonArray[0].jsonPrimitive.content)
        val img = lay["icon-image"].toString()
        assertTrue(img, img.contains("\"match\"") && img.contains("\"class\"") && img.contains("shield-blue"))
        assertTrue(shield["paint"]!!.jsonObject["text-color"].toString().contains("match"))
    }

    @Test
    fun poiLayersHaveZoomLimitsAndNoOverlap() {
        val poi = layers(style()).filter { it["source-layer"]?.jsonPrimitive?.content == "poi" }
        assertEquals(2, poi.size)
        val major = poi.single { id(it).startsWith("poi-icon-major") }
        val minor = poi.single { id(it).startsWith("poi-icon-minor") }
        assertEquals(13, major["minzoom"]!!.jsonPrimitive.content.toInt())
        assertEquals(15, minor["minzoom"]!!.jsonPrimitive.content.toInt())
        for (l in poi) assertEquals("false", l["layout"]!!.jsonObject["icon-allow-overlap"]!!.jsonPrimitive.content)
        assertTrue(major["layout"].toString().contains("poi-fuel") && major["layout"].toString().contains("poi-charging"))
        assertFalse(minor["layout"].toString().contains("poi-fuel"))
        assertTrue(minor["layout"]!!.jsonObject["text-size"].toString().contains("step"))
    }

    @Test
    fun glyphLessStyleHasNoTextAtAll() {
        for (icons in listOf(true, false)) for (dark in listOf(false, true)) {
            val s = style(dark, glyphs = null, icons = icons)
            assertFalse(s.containsKey("glyphs"))
            walk(s) { e -> if (e is JsonObject) assertTrue(e.keys.none { it.startsWith("text-") }) }
            if (icons) assertTrue(layers(s).any { id(it).startsWith("poi-icon") })
        }
    }
}
