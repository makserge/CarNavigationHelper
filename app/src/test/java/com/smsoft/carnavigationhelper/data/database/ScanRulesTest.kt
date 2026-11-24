package com.smsoft.carnavigationhelper.data.database

import com.smsoft.carnavigationhelper.data.database.repository.ScanRules
import com.smsoft.carnavigationhelper.data.database.repository.ScanState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ScanRulesTest {
    @Test
    fun secondScanCannotStartWhileOneRuns() {
        val running = ScanRules.started(ScanState())
        assertFalse(ScanRules.canStart(running))
        assertTrue(ScanRules.canStart(ScanState()))
    }

    @Test
    fun progressKeepsRunning() {
        val s = ScanRules.progress(ScanRules.started(ScanState()), 3, 1000, 2000)
        assertTrue(s.running)
        assertEquals(3, s.count)
    }

    @Test
    fun finishedUsesTheGivenTotalsAndStops() {
        val s = ScanRules.finished(ScanRules.progress(ScanRules.started(ScanState()), 9, 1, 1), 5, 10, 20)
        assertEquals(ScanState(false, 5, 10, 20), s)
    }
}
