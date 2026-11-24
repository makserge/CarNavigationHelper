package com.smsoft.carnavigationhelper.ui.screen.settings

import com.smsoft.carnavigationhelper.nav.AutoZoom
import com.smsoft.carnavigationhelper.nav.LayoutMode
import com.smsoft.carnavigationhelper.nav.NavLayout
import com.smsoft.carnavigationhelper.ui.composable.SearchPanelRules
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SettingsTabsTest {

    @Test
    fun thereIsOneTabPerKindOfSettingAndNavigationComesFirst() {
        assertEquals(10, SettingsTab.entries.size)
        assertEquals(SettingsTab.NAVIGATION, SettingsTab.entries.first())
        assertEquals(SettingsTab.ABOUT, SettingsTab.entries.last())
        assertEquals(SettingsTab.NAVIGATION, SettingsNavState().tab)
        assertNull(SettingsNavState().detail)
    }

    @Test
    fun unknownTabNameGivesTheFirstTab() {
        assertEquals(SettingsTab.MUSIC, SettingsTab.fromName("MUSIC"))
        assertEquals(SettingsTab.NAVIGATION, SettingsTab.fromName("nope"))
        assertEquals(SettingsTab.NAVIGATION, SettingsTab.fromName(null))
    }

    @Test
    fun selectingATabClosesTheOpenPage() {
        val operators = SettingsNavState().open(SettingsDetail.OPERATORS)
        assertEquals(SettingsNavState(SettingsTab.EV, SettingsDetail.OPERATORS), operators)
        assertEquals(SettingsNavState(SettingsTab.VOICE, null), operators.select(SettingsTab.VOICE))
        // A tap on the tab that is already shown returns from the page to the tab
        assertEquals(SettingsNavState(SettingsTab.EV, null), operators.select(SettingsTab.EV))
    }

    @Test
    fun openingAPageSwitchesToItsTab() {
        val state = SettingsNavState(SettingsTab.MAP).open(SettingsDetail.BLACKLIST)
        assertEquals(SettingsTab.MUSIC, state.tab)
        assertEquals(SettingsDetail.BLACKLIST, state.detail)
    }

    @Test
    fun backClosesThePageFirstThenLeavesTheSettings() {
        val page = SettingsNavState(SettingsTab.MUSIC, SettingsDetail.BLACKLIST)
        assertEquals(SettingsNavState(SettingsTab.MUSIC, null), page.back())
        assertNull(SettingsNavState(SettingsTab.MUSIC).back())
    }

    @Test
    fun stateSurvivesEncodeAndDecode() {
        for (tab in SettingsTab.entries) {
            assertEquals(SettingsNavState(tab), SettingsNavState.decode(SettingsNavState(tab).encode()))
        }
        for (detail in SettingsDetail.entries) {
            val state = SettingsNavState().open(detail)
            assertEquals(state, SettingsNavState.decode(state.encode()))
        }
    }

    @Test
    fun badSavedTextIsRepaired() {
        assertEquals(SettingsNavState(), SettingsNavState.decode(null))
        assertEquals(SettingsNavState(), SettingsNavState.decode(""))
        assertEquals(SettingsNavState(), SettingsNavState.decode("X/Y"))
        // A page that does not belong to the tab is dropped
        assertEquals(SettingsNavState(SettingsTab.VOICE), SettingsNavState.decode("VOICE/BLACKLIST"))
        assertEquals(SettingsNavState(SettingsTab.EV), SettingsNavState.decode("EV/unknown"))
    }

    @Test
    fun everyPageBelongsToATab() {
        assertEquals(SettingsTab.EV, SettingsDetail.OPERATORS.parent)
        assertEquals(SettingsTab.MUSIC, SettingsDetail.BLACKLIST.parent)
    }

    @Test
    fun wideCarScreenGetsTheLeftRailPortraitTheTopRow() {
        assertEquals(SettingsTabPlacement.LEFT_RAIL, SettingsTabs.placement(LayoutMode.WIDE_LANDSCAPE))
        assertEquals(SettingsTabPlacement.TOP_ROW, SettingsTabs.placement(LayoutMode.PORTRAIT))
        // The car display 1272 x 673 dp and a phone
        assertEquals(SettingsTabPlacement.LEFT_RAIL, SettingsTabs.placement(NavLayout.layoutMode(1272f, 673f)))
        assertEquals(SettingsTabPlacement.TOP_ROW, SettingsTabs.placement(NavLayout.layoutMode(411f, 891f)))
    }

    @Test
    fun railWidthStaysInsideItsLimits() {
        assertEquals(305, SettingsTabs.railWidthDp(1272f))
        assertEquals(SettingsTabs.RAIL_MIN_DP, SettingsTabs.railWidthDp(411f))
        assertEquals(SettingsTabs.RAIL_MAX_DP, SettingsTabs.railWidthDp(2000f))
    }

    @Test
    fun allTabsAndTheTitleFitTheCarScreenHeight() {
        val needed = SettingsTab.entries.size * SettingsTabs.RAIL_ROW_DP + SettingsTabs.MIN_ROW_DP
        // 673 dp is the whole car screen; some of it goes to the system bars
        assertTrue(needed <= 673 - 48)
        assertTrue(SettingsTabs.RAIL_ROW_DP >= SettingsTabs.MIN_ROW_DP)
        assertEquals(NavLayout.MIN_TOUCH_DP, SettingsTabs.MIN_ROW_DP)
        assertEquals(NavLayout.MIN_TEXT_SP, SettingsTabs.MIN_TEXT_SP)
    }

    @Test
    fun zoomSlidersMoveInHalfLevels() {
        // 12, 12.5 .. 16.5 are 10 values: 8 steps between the ends
        assertEquals(8, SettingsTabs.zoomSteps(AutoZoom.FAR_RANGE.start, AutoZoom.FAR_RANGE.endInclusive))
        // 15, 15.5 .. 19 are 9 values: 7 steps between the ends
        assertEquals(7, SettingsTabs.zoomSteps(AutoZoom.NEAR_RANGE.start, AutoZoom.NEAR_RANGE.endInclusive))
        assertEquals(0, SettingsTabs.zoomSteps(15.0, 15.0))
        assertEquals(15.5, SettingsTabs.snapZoom(15.4f), 1e-9)
        assertEquals(15.0, SettingsTabs.snapZoom(15.2f), 1e-9)
        assertEquals(16.5, SettingsTabs.snapZoom(16.5f), 1e-9)
    }

    @Test
    fun recentDestinationsShowOnlyWhileNothingIsTyped() {
        assertTrue(SearchPanelRules.showHistory("", 3, noData = false))
        assertTrue(SearchPanelRules.showHistory("  ", 1, noData = false))
        assertFalse(SearchPanelRules.showHistory("Mun", 3, noData = false))
        assertFalse(SearchPanelRules.showHistory("", 0, noData = false))
        assertFalse(SearchPanelRules.showHistory("", 3, noData = true))
    }
}

class AudioSettingsLayoutTest {
    @Test
    fun theWholeEqualiserWithBothLabelRowsFitsThePaneOfTheCarScreen() {
        // The 448 dp high car screen: the pane is what the system bars and the pane title leave. Status bar only
        // (24 dp), status and navigation bar (24 + 48 dp), and the emulator with its tall cutout bar (78 + 24 dp)
        for (bars in listOf(0, 24, 24 + 48, 78 + 24)) {
            val pane = 448 - bars - SettingsTabs.PANE_HEADER_DP
            val track = SettingsTabs.eqTrackHeightDp(pane.toFloat())
            // Title row with the switch + preset row + gap + frequency line + value line + sliders
            val block = 2 * SettingsTabs.MIN_ROW_DP + SettingsTabs.EQ_GAP_DP +
                SettingsTabs.EQ_LABEL_LINES * SettingsTabs.EQ_LABEL_LINE_DP + track
            assertEquals(block, SettingsTabs.eqBlockHeightDp(track))
            assertTrue("bars $bars: block $block in pane $pane", block <= pane)
            // ... and the sliders stay long enough to set a value
            assertTrue("bars $bars: track $track", track >= 110)
        }
        // Both labels are lines of their own above the slider, in the 18 sp text of the settings
        assertEquals(2, SettingsTabs.EQ_LABEL_LINES)
        assertTrue(SettingsTabs.EQ_LABEL_LINE_DP >= SettingsTabs.MIN_TEXT_SP)
    }

    @Test
    fun equaliserSlidersUseThePaneHeightInsideTheirLimits() {
        assertEquals(368 - SettingsTabs.EQ_FIXED_DP - SettingsTabs.EQ_MARGIN_DP, SettingsTabs.eqTrackHeightDp(368f))
        assertEquals(196, SettingsTabs.eqTrackHeightDp(368f))
        // A pane too low for it: the shortest slider, the pane scrolls
        assertEquals(SettingsTabs.EQ_TRACK_MIN_DP, SettingsTabs.eqTrackHeightDp(200f))
        assertEquals(SettingsTabs.EQ_TRACK_MAX_DP, SettingsTabs.eqTrackHeightDp(1200f))
    }

    @Test
    fun equaliserColumnsAreAtLeastATouchTargetWide() {
        // 910 dp screen minus the 240 dp rail and the 48 dp padding: about 62 dp per band
        assertEquals(62, SettingsTabs.eqColumnWidthDp(622f, 10))
        assertEquals(SettingsTabs.MIN_ROW_DP, SettingsTabs.eqColumnWidthDp(300f, 10))
        assertEquals(SettingsTabs.MIN_ROW_DP, SettingsTabs.eqColumnWidthDp(300f, 0))
    }

    @Test
    fun sliderStepsBetweenTheEnds() {
        assertEquals(23, SettingsTabs.sliderSteps(0.0, 12.0, 0.5))
        assertEquals(15, SettingsTabs.sliderSteps(0.0, 80.0, 5.0))
        assertEquals(14, SettingsTabs.sliderSteps(0.0, 1500.0, 100.0))
        assertEquals(39, SettingsTabs.sliderSteps(-100.0, 100.0, 5.0))
        assertEquals(0, SettingsTabs.sliderSteps(0.0, 0.5, 1.0))
    }
}
