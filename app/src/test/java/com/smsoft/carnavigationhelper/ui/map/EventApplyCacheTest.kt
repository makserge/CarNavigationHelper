package com.smsoft.carnavigationhelper.ui.map

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class EventApplyCacheTest {
    @Test
    fun theSameJsonOnTheSameStyleIsSkipped() {
        val c = EventApplyCache()
        val style = Any()
        c.bind(style)
        assertFalse(c.sameMarkers("a"))
        c.markers = "a"
        c.stretch = "s"
        c.bind(style)
        assertTrue(c.sameMarkers("a"))
        assertTrue(c.sameStretch("s"))
        assertFalse(c.sameMarkers("b"))
    }

    @Test
    fun aNewStyleInstanceForgetsEverything() {
        val c = EventApplyCache()
        val first = Any()
        c.bind(first)
        c.markers = "a"
        c.stretch = "s"
        c.bind(Any())
        assertFalse(c.sameMarkers("a"))
        assertFalse(c.sameStretch("s"))
    }
}
