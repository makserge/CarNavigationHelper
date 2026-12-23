package com.smsoft.carnavigationhelper.ui.map

import kotlinx.serialization.json.JsonPrimitive

/**
 * Waze-like map style for offline vector tile files in the OpenMapTiles schema (PMTiles, built from OpenStreetMap).
 *
 * One source per region file, all with the same layers. The tile file paths are put in the style as
 * pmtiles://file:// URLs, so nothing is loaded from the internet. Labels use glyph files bundled in the app
 * assets; without a glyphs URL the style has no labels.
 *
 * Road colour scheme (class table; widths are exponential-in-zoom, casing = fill * 1.25 + 0.4 px):
 *
 * | class                 | fill DAY / NIGHT        | casing           | from zoom (casing/fill) | notes                |
 * |-----------------------|-------------------------|------------------|-------------------------|----------------------|
 * | motorway              | orange / amber          | dark orange/brown| 7 / 5                   | boldest              |
 * | trunk                 | light orange / tan      | dark tan         | 8 / 6                   | slightly thinner     |
 * | primary, secondary    | white / light slate     | grey / near black| 11, 12 / 8, 9           |                      |
 * | tertiary              | white / slate           | grey / near black| 13 / 11                 |                      |
 * | minor                 | white / dark slate      | grey / near black| 14 / 13                 |                      |
 * | service, track        | off-white / darker      | light grey       | 15 / 14                 | thin                 |
 * | path                  | grey dotted line        | none             | - / 15                  | dasharray [1, 2]     |
 *
 * Ramps are 25% thinner. Bridges get a darker casing and are drawn above ground roads, tunnels are paler
 * with a dashed casing and are drawn below. One-way arrows are the text glyph U+203A (glyph range 8192-8447
 * is bundled; U+2192 is not), laid along the line from zoom 16. No sprite file: shield and POI images are generated at runtime (see [MapIcons]) when icons are on.
 *
 * Buildings: flat fill from zoom 14, faint outline from 16, and (buildings3d) fill-extrusion from 15.5.
 */
object MapStyle {
    /** The "© OpenStreetMap contributors" credit (ODbL) and the tile schema credit, shown on the map. */
    const val ATTRIBUTION = "© OpenMapTiles © OpenStreetMap contributors"

    /** Glyphs bundled in the app assets, see assets/glyphs. */
    const val ASSET_GLYPHS = "asset://glyphs/{fontstack}/{range}.pbf"

    /** The font stack name of the bundled glyphs (a folder name without spaces, see assets/glyphs). */
    const val FONT = "NotoSans-Regular"

    const val SOURCE_PREFIX = "openmaptiles-"

    /** Glyph used for one-way arrows (U+203A, inside the bundled glyph range 8192-8447). */
    const val ONEWAY_GLYPH = "›"

    /** House numbers show only from this zoom (the closest follow zoom at a junction), see the label layers. */
    const val HOUSENUMBER_MINZOOM = 18

    /** Room kept free around a street name (px); small so neighbouring names do not push each other out while the map turns. */
    const val ROAD_NAME_PADDING = 2

    class Palette(
        val background: String,
        val wood: String,
        val grass: String,
        val park: String,
        val residential: String,
        val commercial: String,
        val industrial: String,
        val hospital: String,
        val school: String,
        val water: String,
        val building: String,
        val buildingOutline: String,
        val building3d: String,
        val roadMinor: String,
        val roadTertiary: String,
        val roadPrimary: String,
        val roadTrunk: String,
        val roadMotorway: String,
        val roadService: String,
        val roadPath: String,
        val casing: String,
        val casingService: String,
        val casingTrunk: String,
        val casingMotorway: String,
        val casingBridge: String,
        val tunnelFill: String,
        val tunnelCasing: String,
        val oneway: String,
        val rail: String,
        val boundary: String,
        val text: String,
        val textHalo: String,
        val textWater: String,
        val textRoad: String,
    )

    val DAY = Palette(
        background = "#efece6", wood = "#d6e5c8", grass = "#e4ecd6", park = "#dcebcf",
        residential = "#ebe7df", commercial = "#efe3d8", industrial = "#e7e3e6", hospital = "#f1dede",
        school = "#ece6d6", water = "#b5d6ee", building = "#ddd5cb", buildingOutline = "#cbc1b5",
        building3d = "#d2c9bf",
        roadMinor = "#ffffff", roadTertiary = "#ffffff", roadPrimary = "#ffffff", roadTrunk = "#fbc474",
        roadMotorway = "#f6a23c", roadService = "#fbfaf7", roadPath = "#9a948a",
        casing = "#b4b0a7", casingService = "#d3cfc8", casingTrunk = "#c58a3c", casingMotorway = "#b86c1c",
        casingBridge = "#8f8a82", tunnelFill = "#f4f1ec", tunnelCasing = "#b9b5ad", oneway = "#8b8f99",
        rail = "#9a9a9a", boundary = "#b0a5c8",
        text = "#3a3a3a", textHalo = "#ffffff", textWater = "#4a7fa8", textRoad = "#444444",
    )

    val NIGHT = Palette(
        background = "#1b1f2a", wood = "#1f2e27", grass = "#222d28", park = "#1f3128",
        residential = "#202531", commercial = "#242836", industrial = "#22252f", hospital = "#2d2328",
        school = "#25262d", water = "#1d3550", building = "#2b3040", buildingOutline = "#3a4156",
        building3d = "#343a4d",
        roadMinor = "#4e566a", roadTertiary = "#5d667b", roadPrimary = "#6e778d", roadTrunk = "#b88445",
        roadMotorway = "#d9953f", roadService = "#414858", roadPath = "#6a7385",
        casing = "#12151c", casingService = "#14171e", casingTrunk = "#34261a", casingMotorway = "#3b2810",
        casingBridge = "#0c0e13", tunnelFill = "#2c3240", tunnelCasing = "#12151c", oneway = "#aab1c2",
        rail = "#555a63", boundary = "#5a5470",
        text = "#d6dae3", textHalo = "#12151c", textWater = "#7aa4c8", textRoad = "#d6dae3",
    )

    /**
     * Builds the style JSON. [buildings3d] adds the fill-extrusion layer (zoom >= 15.5), turn it off on weak
     * devices. [labelScale] multiplies every label size (road and place names, house numbers, road signs, which
     * grow with their text) and the POI icons; it is above 1 on the car screen (NavLayout.mapLabelScale). Labels need
     * [glyphsUrl], else there are none.
     */
    fun json(
        pmtilesPaths: List<String>,
        dark: Boolean = false,
        glyphsUrl: String? = null,
        buildings3d: Boolean = true,
        labelScale: Float = 1f,
        icons: Boolean = true,
    ): String {
        val p = if (dark) NIGHT else DAY
        val sources = pmtilesPaths.mapIndexed { i, path ->
            // A JSON string literal of the URL, so a path with quotes or backslashes cannot break the style
            val url = JsonPrimitive("pmtiles://file://$path")
            val attribution = if (i == 0) ""","attribution": ${JsonPrimitive(ATTRIBUTION)}""" else ""
            """"$SOURCE_PREFIX$i": {"type": "vector", "url": $url$attribution}"""
        }.joinToString(",\n")

        val layers = buildList {
            add("""{"id": "background", "type": "background", "paint": {"background-color": "${p.background}"}}""")
            for (i in pmtilesPaths.indices) {
                addAll(regionLayers(i, p, withLabels = glyphsUrl != null, buildings3d = buildings3d, scale = labelScale,
                    icons = icons, dark = dark))
            }
        }.joinToString(",\n")

        val glyphs = glyphsUrl?.let { """"glyphs": ${JsonPrimitive(it)},""" } ?: ""
        return """
        {
          "version": 8,
          "name": "carnav-offline",
          $glyphs
          "sources": {
            $sources
          },
          "layers": [
            $layers
          ]
        }
        """.trimIndent()
    }

    fun json(
        pmtilesPath: String,
        dark: Boolean = false,
        glyphsUrl: String? = null,
        buildings3d: Boolean = true,
        labelScale: Float = 1f,
        icons: Boolean = true,
    ): String = json(listOf(pmtilesPath), dark, glyphsUrl, buildings3d, labelScale, icons)

    private fun num(v: Double): String =
        String.format(java.util.Locale.ROOT, "%.2f", v).trimEnd('0').trimEnd('.')

    /** An exponential interpolation over zoom; [stops] are (zoom, value) with ascending zoom. */
    private fun interp(stops: List<Pair<Double, Double>>, scale: Double = 1.0, base: Double = 1.4): String =
        """["interpolate", ["exponential", $base], ["zoom"], ${
            stops.joinToString(", ") { "${num(it.first)}, ${num(it.second * scale)}" }
        }]"""

    private fun z(vararg pairs: Pair<Number, Number>) = pairs.map { it.first.toDouble() to it.second.toDouble() }

    private class RoadClass(
        val key: String,
        val classes: List<String>,
        val fillMinZoom: Int,
        val casingMinZoom: Int?,
        val widths: List<Pair<Double, Double>>,
        val hasLevels: Boolean,
        val hasRamps: Boolean,
    )

    // Widths in px at the given zoom, from low to high class so higher classes are drawn on top.
    private val ROAD_CLASSES = listOf(
        RoadClass("path", listOf("path"), 15, null, z(15 to 0.6, 18 to 2.5, 22 to 5), false, false),
        RoadClass("service", listOf("service", "track"), 14, 15, z(14 to 0.5, 16 to 2.5, 18 to 8, 22 to 30), false, false),
        RoadClass("minor", listOf("minor"), 13, 14, z(13 to 0.6, 14 to 2, 16 to 6, 18 to 15, 22 to 55), true, false),
        RoadClass("tertiary", listOf("tertiary"), 11, 13, z(11 to 0.5, 13 to 1.4, 14 to 3.2, 16 to 8, 18 to 18, 22 to 62), true, true),
        RoadClass("secondary", listOf("secondary"), 9, 12, z(9 to 0.5, 12 to 1.5, 14 to 4, 16 to 9, 18 to 20, 22 to 68), true, true),
        RoadClass("primary", listOf("primary"), 8, 11, z(8 to 0.5, 11 to 1.4, 13 to 3, 14 to 5, 16 to 10, 18 to 22, 22 to 75), true, true),
        RoadClass("trunk", listOf("trunk"), 6, 8, z(6 to 0.5, 9 to 1.4, 12 to 3.5, 14 to 6, 16 to 11, 18 to 24, 22 to 80), true, true),
        RoadClass("motorway", listOf("motorway"), 5, 7, z(5 to 0.6, 9 to 1.6, 12 to 4, 14 to 7, 16 to 12, 18 to 26, 22 to 85), true, true),
    )

    private fun roadFill(rc: RoadClass, p: Palette) = when (rc.key) {
        "motorway" -> p.roadMotorway
        "trunk" -> p.roadTrunk
        "primary", "secondary" -> p.roadPrimary
        "tertiary" -> p.roadTertiary
        "minor" -> p.roadMinor
        "service" -> p.roadService
        else -> p.roadPath
    }

    private fun roadCasing(rc: RoadClass, p: Palette) = when (rc.key) {
        "motorway" -> p.casingMotorway
        "trunk" -> p.casingTrunk
        "service" -> p.casingService
        else -> p.casing
    }

    private fun classFilter(rc: RoadClass): String =
        if (rc.classes.size == 1) """["==", "class", "${rc.classes[0]}"]"""
        else """["in", "class", ${rc.classes.joinToString(", ") { "\"$it\"" }}]"""

    private fun strList(l: Collection<String>) = l.joinToString(", ") { "\"$it\"" }

    /** A `match` on [input] mapping the groups of keys with the same icon to the icon image name. */
    private fun iconMatch(input: String, table: Map<String, String>, dark: Boolean, fallback: String): String {
        val groups = table.entries.groupBy({ it.value }, { it.key })
        return """["match", ["get", "$input"], ${
            groups.entries.joinToString(", ") { (icon, keys) ->
                "[${strList(keys)}], \"${MapIcons.poiName(icon, dark)}\""
            }
        }, $fallback]"""
    }

    /**
     * POI icon layers: fuel and chargers from zoom 13, the rest from 15, names below the icon from zoom 16. The icons
     * grow with the label scale [sc] like the names.
     */
    private fun poiIconLayers(i: Int, p: Palette, withLabels: Boolean, sc: Double, dark: Boolean): List<String> {
        val classes = MapIcons.POI_CLASS_TO_ICON
        val subs = MapIcons.POI_SUBCLASS_TO_ICON
        fun layer(id: String, icons: Set<String>, minzoom: Int): String {
            val cls = classes.filterValues { it in icons }
            val sub = subs.filterValues { it in icons }
            val filter = """["any", ["in", "class", ${strList(cls.keys)}], ["in", "subclass", ${strList(sub.keys)}]]"""
            val sizeStops = z(13 to 0.7, 15 to 0.85, 18 to 1.1)
            val image = iconMatch("class", cls, dark,
                iconMatch("subclass", sub, dark, "\"${MapIcons.poiName(icons.first(), dark)}\""))
            val text = if (withLabels) {
                val name = """["coalesce", ["get", "name:latin"], ["get", "name"]]"""
                """, "text-field": $name, "text-font": ["$FONT"], "text-size": ["step", ["zoom"], 0, 16, ${num(10 * sc)}],
                   "text-anchor": "top", "text-offset": [0, 1.1], "text-max-width": 7, "text-optional": true"""
            } else ""
            val paint = if (withLabels) {
                """, "paint": {"text-color": "${p.text}", "text-halo-color": "${p.textHalo}", "text-halo-width": 1.2}"""
            } else ""
            return """{"id": "$id-$i", "type": "symbol", "source": "$SOURCE_PREFIX$i", "source-layer": "poi", "minzoom": $minzoom,
                 "filter": $filter,
                 "layout": {"icon-image": $image, "icon-size": ${interp(sizeStops, sc, 1.0)},
                   "icon-allow-overlap": false, "icon-padding": 4$text}$paint}"""
        }
        val major = MapIcons.MAJOR_POI_ICONS.toSet()
        val minor = MapIcons.POI_ICONS.toSet() - major
        return listOf(
            layer("poi-icon-major", major, MapIcons.MAJOR_POI_MINZOOM),
            layer("poi-icon-minor", minor, MapIcons.MINOR_POI_MINZOOM),
        )
    }

    /**
     * Road shields: the ref text on a stretchable rounded rectangle (icon-text-fit both). The image is picked by
     * road class with a `match` (motorway blue, trunk/primary yellow, others white); non-motorway refs that contain
     * "E " (European roads) get the green shield.
     */
    private fun shieldLayer(i: Int, p: Palette, sc: Double, dark: Boolean): String {
        val euro = """["all", ["!=", ["get", "class"], "motorway"], ["in", "E ", ["get", "ref"]]]"""
        fun byClass(f: (MapIcons.Shield) -> String) = """["case", $euro, "${f(MapIcons.Shield.GREEN)}",
              ["match", ["get", "class"], "motorway", "${f(MapIcons.Shield.BLUE)}",
               ["trunk", "primary"], "${f(MapIcons.Shield.YELLOW)}", "${f(MapIcons.Shield.WHITE)}"]]"""
        val image = byClass { MapIcons.shieldName(it, dark) }
        val textColor = byClass { it.text(dark) }
        return """{"id": "road-shield-$i", "type": "symbol", "source": "$SOURCE_PREFIX$i", "source-layer": "transportation_name",
             "minzoom": 9,
             "filter": ["all", ["has", "ref"], ["!=", "ref", ""], ["in", "class", ${strList(MapIcons.SHIELD_CLASSES)}]],
             "layout": {"symbol-placement": "line", "symbol-spacing": 400,
               "icon-image": $image, "icon-text-fit": "both", "icon-text-fit-padding": [1, 4, 1, 4],
               "icon-rotation-alignment": "viewport", "text-rotation-alignment": "viewport",
               "icon-pitch-alignment": "viewport", "text-pitch-alignment": "viewport",
               "icon-padding": 6, "text-padding": 6,
               "text-field": ["get", "ref"], "text-font": ["$FONT"],
               "text-size": ${interp(z(9 to 9, 16 to 12), sc, 1.0)}, "text-max-width": 10},
             "paint": {"text-color": $textColor}}"""
    }

    private fun regionLayers(
        i: Int, p: Palette, withLabels: Boolean, buildings3d: Boolean, scale: Float,
        icons: Boolean = false, dark: Boolean = false,
    ): List<String> {
        val s = "$SOURCE_PREFIX$i"
        fun fill(id: String, layer: String, filter: String?, color: String, minzoom: Int? = null): String {
            val mz = minzoom?.let { ""","minzoom": $it""" } ?: ""
            val f = filter?.let { ""","filter": $it""" } ?: ""
            return """{"id": "$id-$i", "type": "fill", "source": "$s", "source-layer": "$layer"$mz$f,
                 "paint": {"fill-color": "$color"}}"""
        }
        fun line(
            id: String, layer: String, filter: String, color: String, widths: String,
            minzoom: Int? = null, dash: String? = null, round: Boolean = true,
        ): String {
            val mz = minzoom?.let { ""","minzoom": $it""" } ?: ""
            val d = dash?.let { ""","line-dasharray": $it""" } ?: ""
            val layout = if (round) ""","layout": {"line-cap": "round", "line-join": "round"}""" else ""
            return """{"id": "$id-$i", "type": "line", "source": "$s", "source-layer": "$layer"$mz,
                 "filter": $filter$layout, "paint": {"line-color": "$color", "line-width": $widths$d}}"""
        }

        val out = mutableListOf<String>()
        // Land cover and land use, all very subtle
        out += fill("landcover-wood", "landcover", """["==", "class", "wood"]""", p.wood)
        out += fill("landcover-grass", "landcover", """["in", "class", "grass", "farmland"]""", p.grass)
        out += fill("park", "park", null, p.park)
        out += fill("landuse-residential", "landuse", """["==", "class", "residential"]""", p.residential, 10)
        out += fill("landuse-commercial", "landuse", """["in", "class", "commercial", "retail"]""", p.commercial, 11)
        out += fill("landuse-industrial", "landuse", """["==", "class", "industrial"]""", p.industrial, 11)
        out += fill("landuse-hospital", "landuse", """["==", "class", "hospital"]""", p.hospital, 12)
        out += fill("landuse-school", "landuse", """["in", "class", "school", "university", "college"]""", p.school, 12)
        out += fill("water", "water", null, p.water)
        out += """{"id": "waterway-$i", "type": "line", "source": "$s", "source-layer": "waterway",
             "paint": {"line-color": "${p.water}", "line-width": ${interp(z(8 to 0.5, 14 to 2, 18 to 6))}}}"""
        // Buildings, flat
        out += fill("building", "building", null, p.building, 14)
        out += """{"id": "building-outline-$i", "type": "line", "source": "$s", "source-layer": "building", "minzoom": 16,
             "paint": {"line-color": "${p.buildingOutline}", "line-width": 0.6,
               "line-opacity": ${interp(z(16 to 0, 17 to 0.8), base = 1.0)}}}"""
        out += line("rail", "transportation", """["all", ["==", "class", "rail"], ["!in", "brunnel", "bridge", "tunnel"]]""",
            p.rail, "1", minzoom = 10, dash = "[3, 3]", round = false)

        // Roads: tunnels below, then ground roads, then bridges on top. Each class: casing then fill.
        val notRamp = """["!=", "ramp", 1]"""
        val ramp = """["==", "ramp", 1]"""
        val lineOnly = """["==", "${'$'}type", "LineString"]"""
        fun roadLayers(level: String, levelFilter: String) {
            for (rc in ROAD_CLASSES) {
                if (level != "ground" && !rc.hasLevels) continue
                val fillColor = if (level == "tunnel") p.tunnelFill else roadFill(rc, p)
                val casingColor = when (level) {
                    "tunnel" -> p.tunnelCasing
                    "bridge" -> p.casingBridge
                    else -> roadCasing(rc, p)
                }
                // ramps are only split off on the ground level
                val variants = if (level == "ground" && rc.hasRamps) {
                    listOf(Triple("", notRamp, 1.0), Triple("-ramp", ramp, 0.75))
                } else listOf(Triple("", null, 1.0))
                for ((suffix, extra, factor) in variants) {
                    val filter = buildString {
                        append("""["all", $lineOnly, ${classFilter(rc)}, $levelFilter""")
                        if (extra != null) append(", $extra")
                        append("]")
                    }
                    val casingWidths = interp(rc.widths.map { it.first to it.second * 1.25 + 0.4 }, factor)
                    val fillWidths = interp(rc.widths, factor)
                    val dash = if (level == "tunnel") "[3, 2]" else null
                    if (rc.casingMinZoom != null) {
                        out += line("road-${rc.key}$suffix-casing-$level", "transportation", filter, casingColor,
                            casingWidths, rc.casingMinZoom, dash, round = level != "tunnel")
                    }
                    if (rc.key == "path") {
                        out += line("road-path-$level", "transportation", filter, fillColor, fillWidths,
                            rc.fillMinZoom, "[1, 2]", round = false)
                    } else {
                        out += line("road-${rc.key}$suffix-fill-$level", "transportation", filter, fillColor,
                            fillWidths, rc.fillMinZoom)
                    }
                }
            }
        }
        roadLayers("tunnel", """["==", "brunnel", "tunnel"]""")
        roadLayers("ground", """["!in", "brunnel", "bridge", "tunnel"]""")
        roadLayers("bridge", """["==", "brunnel", "bridge"]""")

        out += line("boundary", "boundary", """["<=", "admin_level", 4]""", p.boundary, "1", dash = "[4, 2]")

        if (buildings3d) {
            val h = """["to-number", ["get", "render_height"], 0]"""
            out += """{"id": "building-3d-$i", "type": "fill-extrusion", "source": "$s", "source-layer": "building",
             "minzoom": 15.5,
             "paint": {"fill-extrusion-color": "${p.building3d}",
               "fill-extrusion-height": ["case", [">", $h, 0], $h, 6],
               "fill-extrusion-base": ["to-number", ["get", "render_min_height"], 0],
               "fill-extrusion-opacity": ${interp(z(15.5 to 0, 16 to 0.85), base = 1.0)}}}"""
        }

        if (icons) out += poiIconLayers(i, p, withLabels, scale.toDouble(), dark)

        if (withLabels) {
            val sc = scale.toDouble()
            val name = """["coalesce", ["get", "name:latin"], ["get", "name"]]"""
            fun label(
                id: String, layer: String, filter: String, size: String, minzoom: Int, field: String = name,
                color: String = p.text, halo: String = p.textHalo, maxWidth: Int = 8, padding: Int = 3,
                extra: String = "", haloWidth: Double = 1.4, maxzoom: Int? = null,
            ): String {
                val mz = if (maxzoom != null) ""","maxzoom": $maxzoom""" else ""
                return """{"id": "$id-$i", "type": "symbol", "source": "$s", "source-layer": "$layer", "minzoom": $minzoom$mz,
                 "filter": $filter,
                 "layout": {"text-field": $field, "text-font": ["$FONT"], "text-size": $size,
                   "text-max-width": $maxWidth, "text-padding": $padding$extra},
                 "paint": {"text-color": "$color", "text-halo-color": "$halo", "text-halo-width": ${num(haloWidth)}}}"""
            }
            fun sz(vararg pairs: Pair<Number, Number>) = interp(z(*pairs), sc, 1.0)
            val hasName = """["has", "name"]"""
            val placeClass = { c: String -> """["all", $hasName, ["==", "class", "$c"]]""" }

            out += label("label-country", "place", placeClass("country"), sz(2 to 11, 6 to 15), 2, maxzoom = 7,
                extra = """, "text-transform": "uppercase"""")
            out += label("label-city", "place", placeClass("city"), sz(5 to 12, 12 to 20), 5, maxWidth = 7, padding = 4)
            out += label("label-town", "place", placeClass("town"), sz(7 to 11, 13 to 17), 7, maxWidth = 7, padding = 4)
            out += label("label-village", "place", """["all", $hasName, ["in", "class", "village", "hamlet"]]""",
                sz(10 to 10, 15 to 14), 11, padding = 4)
            out += label("label-suburb", "place", """["all", $hasName, ["in", "class", "suburb", "neighbourhood", "quarter"]]""",
                sz(12 to 10, 16 to 13), 13, maxzoom = 17, padding = 4)
            out += label("label-water", "water_name", hasName, sz(8 to 10, 14 to 13), 8, color = p.textWater,
                extra = """, "text-letter-spacing": 0.1""")
            out += label("label-peak", "mountain_peak", hasName, sz(12 to 10, 15 to 12), 12, maxWidth = 6)
            if (!icons) out += label("label-poi", "poi", """["all", $hasName, ["in", "class", "hospital", "fuel", "college", "school"]]""",
                sz(16 to 10, 19 to 12), 16, padding = 6)
            // 21a: house numbers only from zoom 18 (the closest follow zoom at a junction). From 17 on, the dense numbers fought
            // the street names for the room in every frame of the moving camera and flashed in the corners of the map.
            out += label("label-housenumber", "housenumber", """["has", "housenumber"]""", sz(18 to 10, 20 to 12), HOUSENUMBER_MINZOOM,
                field = """["get", "housenumber"]""", maxWidth = 4, padding = 2, haloWidth = 1.0)

            // Road names along the line, bigger classes appear earlier. The layer higher in the stack is placed first: the
            // minor names are added first and the major ones last, so a main road keeps its name when names collide.
            // 21a: a small padding (2, was 6) so neighbouring names do not push each other out while the map turns.
            val roadExtra = """, "symbol-placement": "line", "text-rotation-alignment": "map", "symbol-spacing": 300"""
            fun roadName(id: String, classes: String, size: String, mz: Int) =
                label(id, "transportation_name", """["all", $hasName, $classes]""", size, mz, color = p.textRoad,
                    padding = ROAD_NAME_PADDING, extra = roadExtra)
            out += roadName("label-road-minor", """["in", "class", "minor", "service"]""", sz(15 to 9, 18 to 12), 15)
            out += roadName("label-road-secondary", """["in", "class", "secondary", "tertiary"]""", sz(13 to 10, 17 to 12), 13)
            out += roadName("label-road-major", """["in", "class", "motorway", "trunk", "primary"]""", sz(11 to 10, 17 to 13), 11)
            // Route numbers ("shields" as plain haloed text, no icon) for roads that have a ref
            if (icons) out += shieldLayer(i, p, sc, dark)
            else out += label("label-road-ref", "transportation_name",
                """["all", ["has", "ref"], ["!=", "ref", ""], ["in", "class", "motorway", "trunk", "primary"]]""",
                sz(9 to 9, 16 to 12), 9, field = """["get", "ref"]""", color = p.textRoad, padding = 8,
                haloWidth = 2.0, extra = """, "symbol-placement": "line", "symbol-spacing": 500""")
            // One-way arrows with a text glyph along the line (no sprite). 21a: they never take part in the collision of the
            // labels (allow-overlap + ignore-placement): a glyph every 90 px won the room before street names and house numbers,
            // and which of them won changed from frame to frame while the camera moved (the labels flashed)
            out += """{"id": "road-oneway-$i", "type": "symbol", "source": "$s", "source-layer": "transportation", "minzoom": 16,
                 "filter": ["all", ["==", "oneway", 1], ["in", "class", "motorway", "trunk", "primary", "secondary", "tertiary", "minor", "service"]],
                 "layout": {"symbol-placement": "line", "symbol-spacing": 90, "text-field": "$ONEWAY_GLYPH",
                   "text-font": ["$FONT"], "text-size": ${sz(16 to 14, 19 to 22)}, "text-keep-upright": false,
                   "text-rotation-alignment": "map", "text-padding": 2, "text-allow-overlap": true,
                   "text-ignore-placement": true},
                 "paint": {"text-color": "${p.oneway}", "text-opacity": 0.9}}"""
        }
        return out
    }
}
