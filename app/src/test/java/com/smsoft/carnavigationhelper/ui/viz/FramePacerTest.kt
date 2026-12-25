package com.smsoft.carnavigationhelper.ui.viz

import org.junit.Assert.assertEquals
import org.junit.Test

class FramePacerTest {
    private fun frames(vsyncHz: Int, seconds: Int): Int {
        val pacer = FramePacer(40_000_000L)
        return (0 until vsyncHz * seconds).count { pacer.due(it * 1_000_000_000L / vsyncHz) }
    }

    @Test
    fun averagesTwentyFiveFramesPerSecond() {
        assertEquals(250.0, frames(60, 10).toDouble(), 2.0)
        assertEquals(250.0, frames(30, 10).toDouble(), 2.0)
    }

    @Test
    fun noBurstAfterAGap() {
        val pacer = FramePacer(40_000_000L)
        pacer.due(0L)
        assertEquals(true, pacer.due(1_000_000_000L))
        assertEquals(false, pacer.due(1_016_666_666L))
    }
}
