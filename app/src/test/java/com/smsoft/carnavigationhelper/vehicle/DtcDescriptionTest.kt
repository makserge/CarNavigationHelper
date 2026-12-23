package com.smsoft.carnavigationhelper.vehicle

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class DtcDescriptionTest {
    @Test
    fun bmsCodeDecodesToSaeFormAndFailureType() {
        val d = DtcDescriber.describe(0, "00A624", german = false)
        assertEquals("P00A6-24", d.sae)
        assertEquals("Signal stuck high", d.failureType)
        assertNull(d.known)
        assertEquals("Signal hängt auf High", DtcDescriber.describe(0, "00A624", german = true).failureType)
    }

    @Test
    fun chassisCodeAndUnknownFailureType() {
        val d = DtcDescriber.describe(2, "71F201", german = false)
        assertEquals("C31F2-01", d.sae)
        assertEquals("General electrical failure", d.failureType)
        assertNull(DtcDescriber.describe(2, "71F2EE", german = false).failureType)
        assertNull(DtcDescriber.describe(2, "zz", german = false).failureType)
    }
}
