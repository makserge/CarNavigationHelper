package com.smsoft.carnavigationhelper.ui.map

import com.smsoft.carnavigationhelper.nav.Route

/** The route line as GeoJSON text for the map's route source. */
object RouteGeoJson {
    const val EMPTY = """{"type":"FeatureCollection","features":[]}"""

    fun of(route: Route?): String = line(route?.shape)

    /** A line of any point list, [EMPTY] below two points (used for the part of the route still ahead). */
    fun line(shape: List<com.smsoft.carnavigationhelper.nav.RoutePoint>?): String {
        if (shape == null || shape.size < 2) return EMPTY
        // StringBuilder and integer maths: String.format per point made ~20 objects per point on every redraw
        val sb = StringBuilder(shape.size * 24 + 96)
        sb.append("""{"type":"Feature","properties":{},"geometry":{"type":"LineString","coordinates":[""")
        for (i in shape.indices) {
            if (i > 0) sb.append(',')
            sb.append('[')
            append6(sb, shape[i].lon)
            sb.append(',')
            append6(sb, shape[i].lat)
            sb.append(']')
        }
        sb.append("]}}")
        return sb.toString()
    }

    /** [v] with 6 decimals (like %.6f in Locale.US), no allocation. */
    internal fun append6(sb: StringBuilder, v: Double) {
        val scaled = Math.round(Math.abs(v) * 1_000_000.0)
        if (v < 0 && scaled != 0L) sb.append('-')
        sb.append(scaled / 1_000_000L)
        sb.append('.')
        val frac = scaled % 1_000_000L
        val digits = frac.toString()
        for (k in digits.length until 6) sb.append('0')
        sb.append(digits)
    }
}
