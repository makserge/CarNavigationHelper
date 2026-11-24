package com.smsoft.carnavigationhelper.ui.map

import com.smsoft.carnavigationhelper.nav.events.EventMarker
import com.smsoft.carnavigationhelper.nav.events.EventStretch
import com.smsoft.carnavigationhelper.nav.events.RouteEvent
import java.util.Locale

/** The road events as GeoJSON points for the map's event source. The property "type" is roadworks, warning or closure. */
object RoadEventGeoJson {
    fun of(events: List<RouteEvent>): String {
        if (events.isEmpty()) return RouteGeoJson.EMPTY
        val features = events.joinToString(",") {
            val e = it.event
            String.format(
                Locale.US,
                "{\"type\":\"Feature\",\"properties\":{\"type\":\"%s\"},\"geometry\":{\"type\":\"Point\",\"coordinates\":[%.6f,%.6f]}}",
                e.type.path, e.lon, e.lat
            )
        }
        return "{\"type\":\"FeatureCollection\",\"features\":[$features]}"
    }

    /**
     * The markers for the symbol layer: "id" (the event shown on a tap), "icon" (the image name of the day or night
     * style), "sort" (nearer markers are drawn on top: the symbol sort key is the negative rank).
     */
    fun markers(markers: List<EventMarker>, dark: Boolean): String {
        if (markers.isEmpty()) return RouteGeoJson.EMPTY
        val features = markers.joinToString(",") { m ->
            String.format(
                Locale.US,
                "{\"type\":\"Feature\",\"properties\":{\"id\":\"%s\",\"icon\":\"%s\",\"sort\":%d,\"count\":%d}," +
                    "\"geometry\":{\"type\":\"Point\",\"coordinates\":[%.6f,%.6f]}}",
                escape(m.id), RoadEventMarkerIcons.imageName(m.icon, dark), -m.rank, m.count, m.lon, m.lat
            )
        }
        return "{\"type\":\"FeatureCollection\",\"features\":[$features]}"
    }

    /** The stretches of long events as lines with the property "kind" (roadworks, closure, hazard). */
    fun stretches(stretches: List<EventStretch>): String {
        val usable = stretches.filter { it.points.size >= 2 }
        if (usable.isEmpty()) return RouteGeoJson.EMPTY
        val features = usable.joinToString(",") { s ->
            val coords = s.points.joinToString(",") { String.format(Locale.US, "[%.6f,%.6f]", it.lon, it.lat) }
            "{\"type\":\"Feature\",\"properties\":{\"kind\":\"${s.icon.key}\"},\"geometry\":{\"type\":\"LineString\",\"coordinates\":[$coords]}}"
        }
        return "{\"type\":\"FeatureCollection\",\"features\":[$features]}"
    }

    // Identifiers come from the API: quotes and backslashes must not break the JSON
    private fun escape(text: String): String = buildString {
        for (c in text) when {
            c == '"' -> append("\\\"")
            c == '\\' -> append("\\\\")
            c < ' ' -> append(' ')
            else -> append(c)
        }
    }
}
