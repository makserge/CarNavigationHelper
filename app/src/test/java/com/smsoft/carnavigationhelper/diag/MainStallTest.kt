package com.smsoft.carnavigationhelper.diag

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

// 17a: the watchdog of the main thread (pure part) and the new fields of the prompt line
class MainStallTest {
    @Test
    fun aMainThreadThatAnswersInTimeWritesNothing() {
        val t = StallTracker()
        var sampled = 0
        assertTrue(t.tick(0L, { sampled++; "S" }))
        assertNull(t.answered(40L))
        assertTrue(t.tick(100L, { sampled++; "S" }))
        assertFalse(t.tick(200L, { sampled++; "S" }))
        assertNull(t.answered(250L))
        assertEquals(0, sampled)
    }

    @Test
    fun aStallIsOneLineWithItsLengthAndTheStackSampledOnce() {
        val t = StallTracker()
        var sampled = 0
        assertTrue(t.tick(1_000L, { "X" }, { "gc=5" }))
        assertFalse(t.tick(1_100L, { sampled++; "early" }))
        assertFalse(t.tick(1_250L, { sampled++; "MapLayer.applyRoute:531 < Looper.loop:1" }))
        assertFalse(t.tick(1_900L, { sampled++; "later" }))
        val line = t.answered(2_240L, "gc=6")
        assertEquals("stall main=1240ms before=[gc=5] after=[gc=6] at(+250ms)=MapLayer.applyRoute:531 < Looper.loop:1", line)
        assertEquals(1, sampled)
        // the next question starts fresh
        assertTrue(t.tick(2_300L, { "S" }))
        assertNull(t.answered(2_310L))
        assertNull(t.answered(2_320L))
    }

    @Test
    fun aStallThatEndedBeforeTheStackWasReadIsStillCounted() {
        val t = StallTracker()
        assertTrue(t.tick(0L, { "S" }))
        assertEquals("stall main=230ms at(+-ms)=not sampled", t.answered(230L))
    }

    @Test
    fun onlySoManyLinesAMinuteAndTheRestIsCounted() {
        val t = StallTracker(maxPerMinute = 2)
        var now = 0L
        fun stall(): String? {
            t.tick(now, { "S" })
            t.tick(now + 300, { "S" })
            now += 400
            return t.answered(now)
        }
        assertTrue(stall() != null)
        assertTrue(stall() != null)
        assertNull(stall())
        assertNull(stall())
        now += 60_000L
        val line = stall()!!
        assertTrue(line, line.contains("suppressed=2"))
    }

    @Test
    fun theFramesAreShortAndWithoutPackages() {
        val stack = arrayOf(
            StackTraceElement("com.smsoft.carnavigationhelper.ui.map.RouteGeoJson", "line", "RouteGeoJson.kt", 20),
            StackTraceElement("android.os.Looper", "loop", "Looper.java", 288),
        )
        assertEquals("RouteGeoJson.line:20 < Looper.loop:288", StallTracker.frames(stack))
        assertEquals("RouteGeoJson.line:20", StallTracker.frames(stack, 1))
        assertEquals("no stack", StallTracker.frames(emptyArray()))
    }

    @Test
    fun thePromptLineHasTheStartTimesOnlyWhenTheyWereMeasured() {
        val base = PromptDiag(timeText = "2026-12-17 10:00:00.000", route = "MIX_ALONE", priority = "URGENT")
        val old = AnnounceDiag.line(base)
        assertFalse(old.contains("startCall") || old.contains("startLate") || old.contains("afterCut"))
        val line = AnnounceDiag.line(base.copy(startCallMs = 38, startLateMs = 1240, afterCut = true))
        assertTrue(line, line.endsWith(" startCall=38ms startLate=1240ms afterCut=yes"))
        assertTrue(line.startsWith(old))
    }
}
