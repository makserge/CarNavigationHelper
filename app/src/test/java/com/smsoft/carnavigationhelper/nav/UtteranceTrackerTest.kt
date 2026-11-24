package com.smsoft.carnavigationhelper.nav

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class UtteranceTrackerTest {
    @Test fun lastFinishReleasesFocus() {
        val t = UtteranceTracker()
        t.begin("a"); t.begin("b")
        assertFalse(t.finish("a"))
        assertTrue(t.finish("b"))
        assertEquals(0, t.count)
    }

    @Test fun lateCallbackOfEarlierUtteranceAfterStopIsIgnored() {
        val t = UtteranceTracker()
        t.begin("a")
        t.clear() // stop()
        t.begin("b")
        assertFalse(t.finish("a")) // late onStop of "a"
        assertEquals(1, t.count)
        assertTrue(t.finish("b"))
    }

    @Test fun duplicateAndUnknownCallbacksDoNothing() {
        val t = UtteranceTracker()
        t.begin("a"); t.begin("b")
        assertFalse(t.finish("a"))
        assertFalse(t.finish("a"))
        assertFalse(t.finish(null))
        assertFalse(t.finish("zzz"))
        assertEquals(1, t.count)
    }
}
