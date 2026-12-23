package com.smsoft.carnavigationhelper.vehicle

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

// The pure mapping of the head unit signal (2026-12-14): USB_STATE, the vendor broadcast, the vendor properties, and how they combine
class HeadUnitLinkMonitorTest {
    private val m = HeadUnitLinkMonitor

    @Test
    fun lostWhenUsbSaysNotConnected() {
        assertEquals(false, m.combine(usb = false, vendor = null, props = null))
        assertEquals(false, m.combine(usb = false, vendor = true, props = true))
    }

    @Test
    fun lostWhenTheVendorStatusOrThePropertiesSayZero() {
        assertEquals(false, m.combine(usb = true, vendor = false, props = null))
        assertEquals(false, m.combine(usb = true, vendor = null, props = false))
        assertEquals(false, m.combine(usb = null, vendor = false, props = null))
    }

    @Test
    fun shownOnlyWithUsbConnectedAndNoVendorZero() {
        assertEquals(true, m.combine(usb = true, vendor = null, props = null))
        assertEquals(true, m.combine(usb = true, vendor = true, props = true))
        assertNull("usb unknown and nothing says 0: unknown, no effect", m.combine(usb = null, vendor = true, props = true))
        assertNull(m.combine(null, null, null))
    }

    @Test
    fun theVendorExtrasAreReadOnlyByNameAndOnlyZeroOrOne() {
        assertEquals(false, m.vendorState(mapOf("connect_state" to 0)))
        assertEquals(true, m.vendorState(mapOf("connect_state" to 1)))
        assertEquals(false, m.vendorState(mapOf("status" to "0")))
        assertEquals(true, m.vendorState(mapOf("mConnectStatusValue" to true)))
        assertNull("a value that is not 0 or 1 is not guessed", m.vendorState(mapOf("connect_state" to 2)))
        assertNull("a key that is not named like connect / status is ignored", m.vendorState(mapOf("flag" to 0, "name" to "x")))
        assertEquals("0 wins over 1", false, m.vendorState(mapOf("connect" to 1, "status" to 0)))
        assertNull(m.vendorState(emptyMap()))
    }

    @Test
    fun thePropertiesAreZeroOneOrUnknown() {
        assertEquals(false, m.propertyState(listOf("0", "1")))
        assertEquals(false, m.propertyState(listOf(null, "0")))
        assertEquals(true, m.propertyState(listOf("1", null)))
        assertNull("unreadable or unset", m.propertyState(listOf(null, null)))
        assertNull(m.propertyState(listOf("", "x")))
    }

    @Test
    fun theConstantsNameTheCapturedSources() {
        assertEquals("android.hardware.usb.action.USB_STATE", HeadUnitLinkMonitor.ACTION_USB_STATE)
        assertEquals("com.suding.main.ACTION_RPLAY_CONNECT_STATE", HeadUnitLinkMonitor.ACTION_RPLAY)
        assertTrue(HeadUnitLinkMonitor.PROPERTIES.containsAll(listOf("sys.suding.rplay.connected", "sys.suding.reverse.connect")))
        assertFalse(m.stateKey("flags"))
    }
}
