package com.smsoft.carnavigationhelper.nav

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class EngineRetryTest {
    @Test
    fun pausesGrowAndNeverEnd() {
        val retry = EngineRetry()
        assertEquals(listOf(2_000L, 5_000L, 15_000L, 60_000L, 60_000L), List(5) { retry.failed() })
        retry.reset()
        assertEquals(2_000L, retry.failed())
    }

    @Test
    fun aSlowEngineGetsMoreTimeAfterEachFailure() {
        val retry = EngineRetry()
        assertEquals(20_000L, retry.initTimeoutMs)
        retry.failed()
        assertEquals(40_000L, retry.initTimeoutMs)
        repeat(50) { retry.failed() }
        assertEquals(60_000L, retry.initTimeoutMs)
    }

    @Test
    fun oldPromptsAreDroppedOnlyAfterAFailedStart() {
        val retry = EngineRetry()
        assertTrue(retry.stillUseful(15_000L))
        retry.failed()
        assertFalse(retry.stillUseful(15_000L))
        assertTrue(retry.stillUseful(1_000L))
    }
}
