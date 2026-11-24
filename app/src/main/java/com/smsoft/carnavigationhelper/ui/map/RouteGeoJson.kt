package com.smsoft.carnavigationhelper.ui.map

import com.smsoft.carnavigationhelper.nav.Route
import java.util.Locale

/** The route line as GeoJSON text for the map's route source. */
object RouteGeoJson {
    const val EMPTY = """{"type":"FeatureCollection","features":[]}"""

    fun of(route: Route?): String = line(route?.shape)

    /** A line of any point list, [EMPTY] below two points (used for the part of the route still ahead). */
    fun line(shape: List<com.smsoft.carnavigationhelper.nav.RoutePoint>?): String {
        if (shape == null || shape.size < 2) return EMPTY
        val coords = shape.joinToString(",") { String.format(Locale.US, "[%.6f,%.6f]", it.lon, it.lat) }
        return """{"type":"Feature","properties":{},"geometry":{"type":"LineString","coordinates":[$coords]}}"""
    }
}
