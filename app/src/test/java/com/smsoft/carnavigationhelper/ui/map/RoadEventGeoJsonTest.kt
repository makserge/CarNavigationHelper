package com.smsoft.carnavigationhelper.ui.map

import com.smsoft.carnavigationhelper.nav.events.RoadEvent
import com.smsoft.carnavigationhelper.nav.events.RoadEventType
import com.smsoft.carnavigationhelper.nav.events.RouteEvent
import org.junit.Assert.assertEquals
import org.junit.Test

class RoadEventGeoJsonTest {

    private fun routeEvent(type: RoadEventType, lat: Double, lon: Double) =
        RouteEvent(RoadEvent("id", type, "t", "", emptyList(), lat, lon, false, false), 0.0, 0.0)

    @Test
    fun noEventsGiveAnEmptyCollection() {
        assertEquals(RouteGeoJson.EMPTY, RoadEventGeoJson.of(emptyList()))
    }

    @Test
    fun pointsHaveTypeAndLonLatOrder() {
        val json = RoadEventGeoJson.of(
            listOf(routeEvent(RoadEventType.CLOSURE, 49.5, 11.25), routeEvent(RoadEventType.ROADWORKS, 48.0, 12.0))
        )
        assertEquals(
            """{"type":"FeatureCollection","features":[""" +
                """{"type":"Feature","properties":{"type":"closure"},"geometry":{"type":"Point","coordinates":[11.250000,49.500000]}},""" +
                """{"type":"Feature","properties":{"type":"roadworks"},"geometry":{"type":"Point","coordinates":[12.000000,48.000000]}}]}""",
            json
        )
    }
}
