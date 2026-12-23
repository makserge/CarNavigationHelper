package com.smsoft.carnavigationhelper.carscreen

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MirrorGeometryTest {
    @Test
    fun equal_sizes_map_one_to_one() {
        val g = MirrorGeometry(800, 400, 800, 400)
        assertTrue(g.valid)
        assertEquals(1f, g.scale, 0f)
        assertEquals(ScreenPoint(10f, 20f), g.toScreen(10f, 20f))
        assertEquals(ScreenPoint(400f, 200f), g.centre)
    }

    @Test
    fun bars_left_and_right_are_not_the_screen() {
        val g = MirrorGeometry(800, 400, 400, 400)
        assertEquals(1f, g.scale, 0f)
        assertEquals(ScreenPoint(0f, 0f), g.toScreen(200f, 0f))
        assertEquals(ScreenPoint(400f, 400f), g.toScreen(600f, 400f))
        assertNull(g.toScreen(199f, 100f))
        assertNull(g.toScreen(601f, 100f))
    }

    @Test
    fun bars_above_and_below_are_not_the_screen() {
        val g = MirrorGeometry(400, 800, 800, 400)
        assertEquals(0.5f, g.scale, 0f)
        assertEquals(ScreenPoint(400f, 200f), g.toScreen(200f, 400f))
        assertNull(g.toScreen(200f, 299f))
        assertNull(g.toScreen(200f, 501f))
    }

    @Test
    fun clamp_keeps_off_the_edges() {
        val g = MirrorGeometry(800, 400, 2000, 1000)
        assertEquals(ScreenPoint(100f, 950f), g.clamp(ScreenPoint(0f, 1000f)))
        assertEquals(ScreenPoint(1900f, 50f), g.clamp(ScreenPoint(5000f, -5f)))
        assertEquals(ScreenPoint(300f, 400f), g.clamp(ScreenPoint(300f, 400f)))
    }

    @Test
    fun invalid_sizes_map_nothing() {
        val g = MirrorGeometry(0, 400, 800, 400)
        assertFalse(g.valid)
        assertEquals(1f, g.scale, 0f)
        assertNull(g.toScreen(10f, 10f))
    }
}
