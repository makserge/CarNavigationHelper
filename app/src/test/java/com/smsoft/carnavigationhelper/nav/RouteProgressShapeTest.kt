package com.smsoft.carnavigationhelper.nav

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class RouteProgressShapeTest {
    // about 111 m per 0.001 degree of latitude: three segments northwards
    private val shape = listOf(
        RoutePoint(49.000, 12.0), RoutePoint(49.001, 12.0), RoutePoint(49.002, 12.0), RoutePoint(49.003, 12.0),
    )
    private val s = RouteProgressShape(shape)

    @Test
    fun noProgressKeepsTheWholeLine() {
        assertEquals(shape, s.ahead(0.0))
        assertTrue(s.driven(0.0).isEmpty())
    }

    @Test
    fun progressInTheMiddleOfASegmentCutsThere() {
        val seg = shape[0].distanceTo(shape[1])
        val ahead = s.ahead(seg * 1.5)
        assertEquals(3, ahead.size)
        assertEquals(49.0015, ahead[0].lat, 1e-6)
        assertEquals(49.003, ahead.last().lat, 1e-9)
        val driven = s.driven(seg * 1.5)
        assertEquals(3, driven.size)
        assertEquals(49.0015, driven.last().lat, 1e-6)
        assertEquals(49.0, driven.first().lat, 1e-9)
    }

    @Test
    fun aheadAndDrivenShareTheCutPoint() {
        val p = s.totalMeters * 0.4
        assertEquals(s.ahead(p).first(), s.driven(p).last())
    }

    @Test
    fun endOfRoute() {
        assertEquals(1, s.ahead(s.totalMeters + 5).size)
        assertEquals(shape, s.driven(s.totalMeters + 5))
    }

    @Test
    fun shortShapesAreLeftAlone() {
        val one = RouteProgressShape(listOf(RoutePoint(1.0, 1.0)))
        assertEquals(1, one.ahead(10.0).size)
        assertTrue(one.driven(10.0).isEmpty())
        assertEquals(0, RouteProgressShape(emptyList()).ahead(1.0).size)
    }
}
