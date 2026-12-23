package com.smsoft.carnavigationhelper.ui.map

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class MapDiagTest {
    private var now = 1_000_000L
    private val lines = ArrayList<String>()
    private val d = MapDiag({ now }, { lines += it })

    @Test
    fun nothingIsWrittenWhenAllCountersAreZero() {
        now += 25_000
        d.tick()
        assertTrue(lines.isEmpty())
    }

    @Test
    fun theSummaryComesOncePerWindowWithTheCounts() {
        d.count(MapDiag.Counter.STYLES)
        repeat(50) { d.count(MapDiag.Counter.CAMERA) }
        d.count(MapDiag.Counter.LABEL_UPDATES, 3)
        d.count(MapDiag.Counter.ZOOM_LEVELS, 2)
        now += 5_000
        d.tick()
        assertTrue("window not over", lines.isEmpty())
        now += 5_000
        d.tick()
        assertEquals(1, lines.size)
        assertTrue(lines[0], lines[0].contains("styles=1") && lines[0].contains("camera=5.0/s") && lines[0].contains("labelUpdates=3") && lines[0].contains("zoomLevels=2"))
        now += 10_000
        d.tick()
        assertEquals("counters were reset, nothing to say", 1, lines.size)
    }

    @Test
    fun eventsAreRateLimitedAndTheRestIsCounted() {
        repeat(100) { d.event("x$it") }
        assertEquals(30, lines.size)
        now += 10_000
        d.tick()
        assertTrue(lines.last().contains("suppressed=70"))
        now += 60_000
        d.event("again")
        assertEquals("a new minute allows events again", "map: again", lines.last())
    }

    @Test
    fun changedInputsNamesWhatDiffers() {
        val a = listOf<Any?>(listOf("f"), false, true, true, 1f)
        assertTrue(d.changedInputs(null, a).isEmpty())
        assertEquals(listOf("dark", "labelScale"), d.changedInputs(a, listOf<Any?>(listOf("f"), true, true, true, 1.2f)))
        assertTrue(d.changedInputs(a, a.toList()).isEmpty())
    }

    @Test
    fun distanceIsAboutRight() {
        val m = MapDiag.distanceM(49.0, 12.0, 49.0, 12.0 + 0.001)
        assertTrue(m in 70.0..75.0)
    }
}
