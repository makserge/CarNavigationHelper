package com.smsoft.carnavigationhelper.trips

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TripRejectionLogTest {
    @Test
    fun badClockIsNamedAndHasNoPositions() {
        val msg = TripSink.rejectionMessage("0b0e2f1c-0000-4000-8000-000000000001", "time out of range")
        assertTrue(msg.contains("0b0e2f1c-0000-4000-8000-000000000001"))
        assertTrue(msg.contains("GPS clock"))
        assertFalse(msg.contains("lat", ignoreCase = true))
    }

    @Test
    fun otherReasonsAreLoggedAsTheyAre() {
        val msg = TripSink.rejectionMessage("id", "distance_m out of range")
        assertTrue(msg.contains("distance_m out of range"))
        assertFalse(msg.contains("GPS clock"))
    }
}
