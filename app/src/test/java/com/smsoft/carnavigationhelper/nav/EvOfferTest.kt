package com.smsoft.carnavigationhelper.nav

import com.smsoft.carnavigationhelper.ui.ev.evOffered
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class EvOfferTest {
    @Test
    fun offeredWhenSettingOnOrLinkConnected() {
        assertTrue(evOffered(linkConnected = false, settingOn = true))
        assertTrue(evOffered(linkConnected = true, settingOn = false))
        assertFalse(evOffered(linkConnected = false, settingOn = false))
    }
}
