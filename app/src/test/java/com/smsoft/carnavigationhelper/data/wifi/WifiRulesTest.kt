package com.smsoft.carnavigationhelper.data.wifi

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class WifiRulesTest {

    @Test
    fun ssidNames() {
        assertEquals("HomeWiFi", WifiRules.normalizeSsid("\"HomeWiFi\""))
        assertEquals("HomeWiFi", WifiRules.normalizeSsid("HomeWiFi"))
        // Android hides the name: background without "Allow all the time", or location off
        assertNull(WifiRules.normalizeSsid("<unknown ssid>"))
        assertNull(WifiRules.normalizeSsid("\"\""))
        assertNull(WifiRules.normalizeSsid(null))
    }

    @Test
    fun chosenNetworkGate() {
        assertEquals(WifiGate.SYNC, WifiRules.gate("HomeWiFi", CurrentWifi.Named("HomeWiFi")))
        assertEquals(WifiGate.SKIP, WifiRules.gate("HomeWiFi", CurrentWifi.Named("Office")))
        assertEquals(WifiGate.SKIP, WifiRules.gate("HomeWiFi", CurrentWifi.NotWifi))
        // Never sync on a network that can not be checked
        assertEquals(WifiGate.UNKNOWN, WifiRules.gate("HomeWiFi", CurrentWifi.Unknown))
        // Any Wi-Fi: no check
        assertEquals(WifiGate.SYNC, WifiRules.gate("", CurrentWifi.Unknown))
    }

    @Test
    fun cleartextWarning() {
        assertTrue(WifiRules.tokenSentInClear("http://192.168.1.10:8100", ""))
        assertTrue(WifiRules.tokenSentInClear(" HTTP://ha.local:8100 ", " "))
        assertFalse(WifiRules.tokenSentInClear("http://192.168.1.10:8100", "HomeWiFi"))
        assertFalse(WifiRules.tokenSentInClear("https://ha.example.org", ""))
        assertFalse(WifiRules.tokenSentInClear("", ""))
    }
}
