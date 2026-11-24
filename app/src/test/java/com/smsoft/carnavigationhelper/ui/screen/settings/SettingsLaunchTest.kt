package com.smsoft.carnavigationhelper.ui.screen.settings

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

// What the settings screen opens on when a card of the map asked for a page or a tab
class SettingsLaunchTest {
    @After
    fun clear() {
        SettingsLaunch.pending = null
        SettingsLaunch.pendingTab = null
    }

    @Test
    fun withoutARequestTheGivenTabOpens() {
        assertEquals(SettingsNavState(SettingsTab.NAVIGATION), SettingsLaunch.takeStart(SettingsTab.NAVIGATION))
        assertEquals(SettingsNavState(SettingsTab.MUSIC), SettingsLaunch.takeStart(SettingsTab.MUSIC))
    }

    @Test
    fun theSyncPillOpensItsTabOnce() {
        SettingsLaunch.pendingTab = SettingsTab.SYNC
        assertEquals(SettingsNavState(SettingsTab.SYNC), SettingsLaunch.takeStart(SettingsTab.NAVIGATION))
        // Read once: the next settings screen opens as usual
        assertNull(SettingsLaunch.pendingTab)
        assertEquals(SettingsNavState(SettingsTab.NAVIGATION), SettingsLaunch.takeStart(SettingsTab.NAVIGATION))
    }

    @Test
    fun aPageWinsOverATabAndBothAreUsedUp() {
        SettingsLaunch.pending = SettingsDetail.USB_IMPORT
        SettingsLaunch.pendingTab = SettingsTab.SYNC
        assertEquals(SettingsNavState(SettingsTab.OFFLINE, SettingsDetail.USB_IMPORT), SettingsLaunch.takeStart(SettingsTab.NAVIGATION))
        assertNull(SettingsLaunch.pending)
        assertNull(SettingsLaunch.pendingTab)
    }
}
