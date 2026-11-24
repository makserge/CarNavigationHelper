package com.smsoft.carnavigationhelper.ui.map

/**
 * Pure registry of the map images that are generated at runtime (the style has no sprite file):
 * road shields (stretchable, the text comes from the symbol layer via icon-text-fit) and POI icons.
 * Names carry a "-night" suffix for the night variants. The style JSON only references names from here
 * ([required] is checked by tests), [MapIconBitmaps] draws them and [MapIconRegistrar] adds them to a style.
 */
object MapIcons {
    enum class Kind { SHIELD, POI }

    enum class Glyph { NONE, FUEL, CHARGER, PARKING, HOSPITAL, PHARMACY, RESTAURANT, CAFE, SUPERMARKET }

    /** 9-patch metadata in image pixels: stretchable columns/rows and the area where fitted text goes. */
    class NinePatch(
        val stretchX: Pair<Int, Int>, val stretchY: Pair<Int, Int>,
        val contentLeft: Int, val contentTop: Int, val contentRight: Int, val contentBottom: Int,
    )

    class IconSpec(
        val name: String,
        val kind: Kind,
        val widthPx: Int,
        val heightPx: Int,
        val fill: Int,
        val border: Int,
        val glyphColor: Int,
        val glyph: Glyph = Glyph.NONE,
        /** Text drawn by the bitmap factory (only the parking "P"); shield text is drawn by the map. */
        val text: String? = null,
        val ninePatch: NinePatch? = null,
    )

    /** Bitmaps are drawn for xhdpi, so one image pixel is 0.5 dp. */
    const val DENSITY_DPI = 320

    enum class Shield(
        val key: String,
        val dayFill: Long, val dayBorder: Long, val dayText: Long,
        val nightFill: Long, val nightBorder: Long, val nightText: Long,
    ) {
        BLUE("blue", 0xFF0B5CAB, 0xFFFFFFFF, 0xFFFFFFFF, 0xFF0A2F5C, 0xFF8FB4E3, 0xFFE6EEFB),
        YELLOW("yellow", 0xFFFFD200, 0xFF1A1A1A, 0xFF111111, 0xFF6E5A10, 0xFFD9C25A, 0xFFF2EAD0),
        WHITE("white", 0xFFFFFFFF, 0xFF333333, 0xFF222222, 0xFF2B303C, 0xFF8C93A6, 0xFFE6E9F0),
        GREEN("green", 0xFF00873E, 0xFFFFFFFF, 0xFFFFFFFF, 0xFF0A3D22, 0xFF7FCF9D, 0xFFE3F5EA);

        fun text(dark: Boolean) = hex(if (dark) nightText else dayText)
    }

    /** Shield colour of an OpenMapTiles road class: Autobahn blue, Bundesstrasse yellow, the rest white. */
    fun shieldFor(roadClass: String): Shield = when (roadClass) {
        "motorway" -> Shield.BLUE
        "trunk", "primary" -> Shield.YELLOW
        else -> Shield.WHITE
    }

    /** Road classes that get a shield (when they have a ref). */
    val SHIELD_CLASSES = listOf("motorway", "trunk", "primary", "secondary", "tertiary")

    fun hex(argb: Long): String = String.format(java.util.Locale.ROOT, "#%06x", argb and 0xFFFFFF)

    fun suffix(dark: Boolean) = if (dark) "-night" else ""

    fun shieldName(s: Shield, dark: Boolean) = "shield-${s.key}${suffix(dark)}"

    fun poiName(icon: String, dark: Boolean) = "poi-$icon${suffix(dark)}"

    private class PoiLook(val icon: String, val glyph: Glyph, val day: Long, val night: Long, val text: String? = null)

    private val POI_LOOKS = listOf(
        PoiLook("fuel", Glyph.FUEL, 0xFF1E6FC0, 0xFF1B3F66),
        PoiLook("charging", Glyph.CHARGER, 0xFF2E9E4F, 0xFF1D5A31),
        PoiLook("parking", Glyph.PARKING, 0xFF3F6FD1, 0xFF283F72, "P"),
        PoiLook("hospital", Glyph.HOSPITAL, 0xFFD64545, 0xFF6E2626),
        PoiLook("pharmacy", Glyph.PHARMACY, 0xFF2EA37A, 0xFF1B5C45),
        PoiLook("restaurant", Glyph.RESTAURANT, 0xFFE0892B, 0xFF70451A),
        PoiLook("cafe", Glyph.CAFE, 0xFF9A6A47, 0xFF55392A),
        PoiLook("supermarket", Glyph.SUPERMARKET, 0xFFB5528F, 0xFF5E2B4B),
    )

    val POI_ICONS: List<String> = POI_LOOKS.map { it.icon }

    /** POI icons that appear from zoom 13; everything else from zoom 15. */
    val MAJOR_POI_ICONS = listOf("fuel", "charging")
    const val MAJOR_POI_MINZOOM = 13
    const val MINOR_POI_MINZOOM = 15

    /** OpenMapTiles poi `class` value -> icon name. */
    val POI_CLASS_TO_ICON: Map<String, String> = mapOf(
        "fuel" to "fuel",
        "charging_station" to "charging",
        "parking" to "parking",
        "hospital" to "hospital",
        "pharmacy" to "pharmacy",
        "restaurant" to "restaurant",
        "fast_food" to "restaurant",
        "cafe" to "cafe",
        "grocery" to "supermarket",
    )

    /** Fallback by poi `subclass` (the class of chargers and supermarkets differs between tile builds). */
    val POI_SUBCLASS_TO_ICON: Map<String, String> = mapOf(
        "fuel" to "fuel",
        "charging_station" to "charging",
        "parking" to "parking",
        "hospital" to "hospital",
        "pharmacy" to "pharmacy",
        "restaurant" to "restaurant",
        "fast_food" to "restaurant",
        "cafe" to "cafe",
        "supermarket" to "supermarket",
        "convenience" to "supermarket",
    )

    fun iconForPoi(poiClass: String?, subclass: String? = null): String? =
        POI_CLASS_TO_ICON[poiClass] ?: POI_SUBCLASS_TO_ICON[subclass]

    fun isMajor(icon: String) = icon in MAJOR_POI_ICONS

    private val SHIELD_NINE_PATCH = NinePatch(14 to 22, 14 to 22, 8, 8, 28, 28)

    fun specs(dark: Boolean): List<IconSpec> {
        val shields = Shield.entries.map { s ->
            IconSpec(
                shieldName(s, dark), Kind.SHIELD, 36, 36,
                fill = (if (dark) s.nightFill else s.dayFill).toInt(),
                border = (if (dark) s.nightBorder else s.dayBorder).toInt(),
                glyphColor = (if (dark) s.nightText else s.dayText).toInt(),
                ninePatch = SHIELD_NINE_PATCH,
            )
        }
        val pois = POI_LOOKS.map { l ->
            IconSpec(
                poiName(l.icon, dark), Kind.POI, 48, 48,
                fill = (if (dark) l.night else l.day).toInt(),
                border = (if (dark) 0xFFD6DAE3 else 0xFFFFFFFF).toInt(),
                glyphColor = (if (dark) 0xFFE6E9F0 else 0xFFFFFFFF).toInt(),
                glyph = l.glyph, text = l.text,
            )
        }
        return shields + pois
    }

    /** Every image name the style can reference (day and night, shields and POIs). */
    fun required(): List<String> = specs(false).map { it.name } + specs(true).map { it.name }

    fun requiredFor(dark: Boolean): List<String> = specs(dark).map { it.name }
}
