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
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class MapStyleLayersTest {
    private val schemaLayers = setOf(
        "water", "waterway", "landcover", "landuse", "park", "boundary", "aeroway", "transportation",
        "transportation_name", "building", "place", "poi", "housenumber", "mountain_peak", "water_name",
    )
    private val allowedOps = setOf(
        "interpolate", "step", "match", "case", "coalesce", "get", "has", "to-number", "literal", "zoom",
        "linear", "exponential", "==", "!=", ">", "<", "<=", ">=", "in", "!in", "all", "any", "!",
    )

    private fun style(
        dark: Boolean = false, glyphs: String? = MapStyle.ASSET_GLYPHS, b3d: Boolean = true, scale: Float = 1f,
        paths: List<String> = listOf("/x.pmtiles"), icons: Boolean = false,
    ): JsonObject = Json.parseToJsonElement(MapStyle.json(paths, dark, glyphs, b3d, scale, icons)).jsonObject

    private fun layers(s: JsonObject) = s["layers"]!!.jsonArray.map { it.jsonObject }
    private fun JsonObject.str(k: String) = this[k]?.jsonPrimitive?.content

    private fun walk(e: JsonElement, f: (JsonElement) -> Unit) {
        f(e)
        when (e) {
            is JsonObject -> e.values.forEach { walk(it, f) }
            is JsonArray -> e.forEach { walk(it, f) }
            else -> {}
        }
    }

    @Test
    fun sourcesAndLayerReferencesResolve() {
        val s = style(paths = listOf("/a.pmtiles", "/b.pmtiles"))
        val sources = s["sources"]!!.jsonObject.keys
        for (l in layers(s).filter { it.str("type") != "background" }) {
            assertTrue(l.str("id"), l.str("source") in sources)
        }
    }

    @Test
    fun layerIdsAreUnique() {
        for (dark in listOf(false, true)) for (b in listOf(false, true)) {
            val ids = layers(style(dark = dark, b3d = b, paths = listOf("/a", "/b"))).map { it.str("id") }
            assertEquals(ids.size, ids.toSet().size)
        }
    }

    @Test
    fun everySourceLayerExistsInTheSchema() {
        val used = layers(style()).mapNotNull { it.str("source-layer") }.toSet()
        assertTrue(schemaLayers.containsAll(used))
        assertTrue(used.containsAll(setOf("transportation", "transportation_name", "building", "place", "water")))
    }

    @Test
    fun dayAndNightDiffer() {
        assertNotEquals(MapStyle.json("/x", dark = false), MapStyle.json("/x", dark = true))
        assertNotEquals(MapStyle.DAY.water, MapStyle.NIGHT.water)
    }

    @Test
    fun buildings3dToggleAddsAndRemovesTheExtrusion() {
        val on = layers(style(b3d = true))
        val off = layers(style(b3d = false))
        val ext = on.filter { it.str("type") == "fill-extrusion" }
        assertEquals(1, ext.size)
        assertEquals("building", ext[0].str("source-layer"))
        assertEquals(15.5, ext[0]["minzoom"]!!.jsonPrimitive.content.toDouble(), 0.0)
        assertTrue(off.none { it.str("type") == "fill-extrusion" })
        assertEquals(on.size - 1, off.size)
        // default is on
        val def = Json.parseToJsonElement(MapStyle.json("/x")).jsonObject
        assertTrue(layers(def).any { it.str("type") == "fill-extrusion" })
        val h = ext[0]["paint"]!!.jsonObject.toString()
        assertTrue(h.contains("render_height") && h.contains("render_min_height"))
    }

    @Test
    fun glyphlessStyleHasNoTextLayers() {
        val s = style(glyphs = null)
        assertTrue(!s.containsKey("glyphs"))
        for (l in layers(s)) {
            assertNotEquals("symbol", l.str("type"))
            assertTrue(l["layout"]?.jsonObject?.keys?.none { it.startsWith("text-") } ?: true)
        }
    }

    @Test
    fun labelScaleScalesTextSizesOnly() {
        fun firstSize(scale: Float) = layers(style(scale = scale)).first { it.str("id") == "label-city-0" }["layout"]!!
            .jsonObject["text-size"]!!.jsonArray.last().jsonPrimitive.content.toDouble()
        assertEquals(firstSize(1f) * 1.5, firstSize(1.5f), 0.01)
    }

    @Test
    fun zoomStopsAreAscending() {
        for (dark in listOf(false, true)) walk(style(dark = dark)) { e ->
            if (e is JsonArray && e.size >= 5 && e[0] is JsonPrimitive && e[0].jsonPrimitive.content == "interpolate") {
                val zooms = e.drop(3).filterIndexed { i, _ -> i % 2 == 0 }.map { it.jsonPrimitive.content.toDouble() }
                assertEquals(zooms.sorted(), zooms)
                assertEquals(zooms.size, zooms.toSet().size)
            }
        }
    }

    @Test
    fun coloursAreValidHex() {
        val hex = Regex("^#[0-9a-fA-F]{6}$")
        for (dark in listOf(false, true)) {
            var seen = 0
            for (l in layers(style(dark = dark))) {
                l["paint"]?.jsonObject?.forEach { (k, v) ->
                    if (k.endsWith("-color")) {
                        seen++
                        assertTrue("$k=$v", hex.matches(v.jsonPrimitive.content))
                    }
                }
            }
            assertTrue(seen > 50)
        }
    }

    @Test
    fun noSpriteAndNoIconsAnywhere() {
        for (b in listOf(false, true)) {
            val s = style(b3d = b)
            assertTrue(!s.containsKey("sprite"))
            walk(s) { e ->
                if (e is JsonObject) assertTrue(e.keys.none { it.startsWith("icon-") })
            }
        }
    }

    @Test
    fun onlySupportedExpressionOperatorsAreUsed() {
        walk(style()) { e ->
            if (e is JsonObject) {
                for (k in listOf("paint", "layout")) e[k]?.jsonObject?.values?.forEach { v ->
                    walk(v) { x ->
                        if (x is JsonArray && x.isNotEmpty() && x[0] is JsonPrimitive && x[0].jsonPrimitive.isString) {
                            // an operator position: either a known operator or a plain string list (dash/font)
                            val op = x[0].jsonPrimitive.content
                            val isExpr = op in allowedOps
                            val isPlainList = x.all { it is JsonPrimitive }
                            assertTrue(op, isExpr || isPlainList)
                        }
                    }
                }
            }
        }
    }

    @Test
    fun labelTextFieldsUseTheNameFallback() {
        val names = layers(style()).filter {
            it.str("type") == "symbol" && it["layout"]!!.jsonObject["text-field"] is JsonArray &&
                it.str("source-layer") != "housenumber" &&
                !(it.str("id")!!.startsWith("label-road-ref"))
        }
        assertTrue(names.size >= 8)
        for (l in names) {
            val tf = l["layout"]!!.jsonObject["text-field"]!!.toString()
            assertTrue(l.str("id") + tf, tf.contains("coalesce") && tf.contains("name:latin") && tf.contains("\"name\""))
            assertTrue(l["layout"]!!.jsonObject.containsKey("text-max-width"))
            assertTrue(l["layout"]!!.jsonObject.containsKey("text-padding"))
        }
    }

    @Test
    fun housenumbersOnlyFromZoom17AndPoiWithoutIcons() {
        val ls = layers(style())
        val hn = ls.first { it.str("source-layer") == "housenumber" }
        assertTrue(hn["minzoom"]!!.jsonPrimitive.content.toInt() >= 18)
        val poi = ls.first { it.str("source-layer") == "poi" }
        assertTrue(poi["minzoom"]!!.jsonPrimitive.content.toInt() >= 16)
    }

    @Test
    fun roadHierarchyHasCasingsBridgesTunnelsAndRamps() {
        val ids = layers(style()).map { it.str("id")!! }
        for (c in listOf("motorway", "trunk", "primary", "secondary", "tertiary", "minor")) {
            for (lvl in listOf("tunnel", "ground", "bridge")) {
                assertTrue("$c $lvl", ids.contains("road-$c-casing-$lvl-0") && ids.contains("road-$c-fill-$lvl-0"))
            }
        }
        assertTrue(ids.contains("road-motorway-ramp-fill-ground-0"))
        assertTrue(ids.contains("road-path-ground-0"))
        // bridges above ground above tunnels, labels above all roads
        assertTrue(ids.indexOf("road-minor-fill-tunnel-0") < ids.indexOf("road-minor-fill-ground-0"))
        assertTrue(ids.indexOf("road-motorway-fill-ground-0") < ids.indexOf("road-minor-casing-bridge-0"))
        assertTrue(ids.indexOf("road-motorway-fill-bridge-0") < ids.indexOf("label-road-major-0"))
        val path = layers(style()).first { it.str("id") == "road-path-ground-0" }
        assertTrue(path["paint"]!!.jsonObject.containsKey("line-dasharray"))
        val tunnel = layers(style()).first { it.str("id") == "road-motorway-casing-tunnel-0" }
        assertTrue(tunnel["paint"]!!.jsonObject.containsKey("line-dasharray"))
        val roadWidth = layers(style()).first { it.str("id") == "road-motorway-fill-ground-0" }["paint"]!!
            .jsonObject["line-width"]!!.toString()
        assertTrue(roadWidth.contains("exponential"))
    }

    @Test
    fun onewayArrowsUseATextGlyphAlongTheLine() {
        val a = layers(style()).first { it.str("id") == "road-oneway-0" }
        val lay = a["layout"]!!.jsonObject
        assertEquals("line", lay.str("symbol-placement"))
        assertEquals(MapStyle.ONEWAY_GLYPH, lay.str("text-field"))
        assertTrue(a["minzoom"]!!.jsonPrimitive.content.toInt() >= 16)
        // the glyph lies in a bundled range (8192-8447)
        assertTrue(MapStyle.ONEWAY_GLYPH[0].code in 8192..8447)
        // 21a: the arrows never take part in the label collision (they made street names and house numbers flash)
        assertEquals("true", lay["text-allow-overlap"]!!.jsonPrimitive.content)
        assertEquals("true", lay["text-ignore-placement"]!!.jsonPrimitive.content)
    }

    @Test
    fun streetNamesHaveSmallPaddingAndMajorRoadsArePlacedFirst() {
        val ls = layers(style())
        val ids = ls.map { it.str("id")!! }
        for (id in listOf("label-road-major-0", "label-road-secondary-0", "label-road-minor-0")) {
            val l = ls.first { it.str("id") == id }
            assertEquals(id, MapStyle.ROAD_NAME_PADDING.toString(), l["layout"]!!.jsonObject["text-padding"]!!.jsonPrimitive.content)
        }
        // the layer higher in the stack is placed first: major names above secondary above minor
        assertTrue(ids.indexOf("label-road-minor-0") < ids.indexOf("label-road-secondary-0"))
        assertTrue(ids.indexOf("label-road-secondary-0") < ids.indexOf("label-road-major-0"))
        // street names above the house numbers: they win a collision
        assertTrue(ids.indexOf("label-housenumber-0") < ids.indexOf("label-road-minor-0"))
    }

    @Test
    fun roadsStayCalmAtLowZoom() {
        val ls = layers(style())
        val small = ls.filter { (it.str("id") ?: "").let { id -> id.startsWith("road-minor") || id.startsWith("road-service") } }
        assertTrue(small.all { it["minzoom"]!!.jsonPrimitive.content.toInt() >= 13 })
        val mw = ls.first { it.str("id") == "road-motorway-fill-ground-0" }
        assertTrue(mw["minzoom"]!!.jsonPrimitive.content.toInt() >= 5)
    }
}
