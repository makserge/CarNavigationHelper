package com.smsoft.carnavigationhelper.ui.map

import com.smsoft.carnavigationhelper.nav.Route
import com.smsoft.carnavigationhelper.nav.RoutePoint
import org.junit.Assert.assertEquals
import org.junit.Test

class RouteGeoJsonTest {
    @Test
    fun nullAndShortRoutesAreEmpty() {
        assertEquals(RouteGeoJson.EMPTY, RouteGeoJson.of(null))
        assertEquals(RouteGeoJson.EMPTY, RouteGeoJson.of(Route(listOf(RoutePoint(1.0, 2.0)), emptyList(), 0.0, 0.0)))
    }

    @Test
    fun coordinatesAreLonLat() {
        val json = RouteGeoJson.of(Route(listOf(RoutePoint(49.5, 11.25), RoutePoint(49.6, 11.3)), emptyList(), 1.0, 1.0))
        assertEquals(
            """{"type":"Feature","properties":{},"geometry":{"type":"LineString","coordinates":[[11.250000,49.500000],[11.300000,49.600000]]}}""",
            json
        )
    }
}
