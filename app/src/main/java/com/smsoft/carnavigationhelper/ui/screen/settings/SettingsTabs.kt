package com.smsoft.carnavigationhelper.ui.screen.settings

import com.smsoft.carnavigationhelper.nav.LayoutMode
import com.smsoft.carnavigationhelper.nav.NavLayout

/** The tabs of the settings screen, in display order. One tab per kind of setting. */
enum class SettingsTab {
    NAVIGATION,
    VOICE,
    MAP,
    ROAD_EVENTS,
    OFFLINE,
    EV,
    VEHICLE,
    SYNC,
    MUSIC,
    ABOUT;

    companion object {
        fun fromName(name: String?): SettingsTab = entries.firstOrNull { it.name == name } ?: NAVIGATION
    }
}

/** A page that opens inside a tab (it replaces the tab content, Back returns to the tab). */
enum class SettingsDetail(val parent: SettingsTab) {
    OPERATORS(SettingsTab.EV),
    BLACKLIST(SettingsTab.MUSIC),
    USB_IMPORT(SettingsTab.OFFLINE),
    FIRMWARE(SettingsTab.VEHICLE),
}

/** Where the tabs are shown. */
enum class SettingsTabPlacement { LEFT_RAIL, TOP_ROW }

/** Selection state of the settings screen (pure, unit-tested): the tab and the page that is open inside it. */
data class SettingsNavState(
    val tab: SettingsTab = SettingsTab.NAVIGATION,
    val detail: SettingsDetail? = null,
) {
    /** A tap on a tab: shows the tab itself, an open page inside any tab is closed. */
    fun select(target: SettingsTab): SettingsNavState = SettingsNavState(target, null)

    /** Opens [target] and switches to the tab it belongs to. */
    fun open(target: SettingsDetail): SettingsNavState = SettingsNavState(target.parent, target)

    /** Back: closes the open page first. Null means the settings screen itself is left. */
    fun back(): SettingsNavState? = if (detail != null) copy(detail = null) else null

    /** Text form for the saved instance state. */
    fun encode(): String = if (detail == null) tab.name else tab.name + SEPARATOR + detail.name

    companion object {
        private const val SEPARATOR = "/"

        /** Reads [encode]. Unknown text gives the first tab, a page that does not belong to the tab is dropped. */
        fun decode(text: String?): SettingsNavState {
            val parts = text.orEmpty().split(SEPARATOR)
            val tab = SettingsTab.fromName(parts.getOrNull(0))
            val detail = SettingsDetail.entries.firstOrNull { it.name == parts.getOrNull(1) && it.parent == tab }
            return SettingsNavState(tab, detail)
        }
    }
}

/** Pure layout decisions of the settings screen (unit-tested). */
object SettingsTabs {
    /** Smallest row height and text size of the settings (touch use on the car screen). */
    const val MIN_ROW_DP = 56
    const val MIN_TEXT_SP = 18

    /** Height of one tab in the left rail. */
    const val RAIL_ROW_DP = 56

    /** The left rail takes this share of the width, inside its limits. */
    const val RAIL_FRACTION = 0.24f
    const val RAIL_MIN_DP = 240
    const val RAIL_MAX_DP = 320

    /** Wide car screen: a vertical tab rail at the left. Portrait: a scrolling tab row at the top. */
    fun placement(mode: LayoutMode): SettingsTabPlacement =
        if (mode == LayoutMode.WIDE_LANDSCAPE) SettingsTabPlacement.LEFT_RAIL else SettingsTabPlacement.TOP_ROW

    fun railWidthDp(screenWidthDp: Float): Int =
        (screenWidthDp * RAIL_FRACTION).toInt().coerceIn(RAIL_MIN_DP, RAIL_MAX_DP)

    /** Steps between the ends of a zoom slider that moves in half levels. */
    fun zoomSteps(min: Double, max: Double): Int = (((max - min) / 0.5).toInt() - 1).coerceAtLeast(0)

    fun snapZoom(value: Float): Double = Math.round(value * 2.0) / 2.0

    /**
     * The equaliser from its title to the foot of the sliders: the title row with the switch, the preset row, a gap,
     * then per band the frequency and the dB value in two short lines above the slider. Both labels are above the
     * slider, so a finger on the slider never hides them and nothing hangs below the visible part of the pane.
     */
    const val EQ_GAP_DP = 8
    const val EQ_LABEL_LINE_DP = 22
    const val EQ_LABEL_LINES = 2
    const val EQ_MARGIN_DP = 8
    const val EQ_TRACK_MIN_DP = 96
    const val EQ_TRACK_MAX_DP = 280

    /** Height of the pane title above the scrolling content. */
    const val PANE_HEADER_DP = 56

    /** Everything of the equaliser block except the sliders. */
    const val EQ_FIXED_DP = 2 * MIN_ROW_DP + EQ_GAP_DP + EQ_LABEL_LINES * EQ_LABEL_LINE_DP

    fun eqBlockHeightDp(trackDp: Int): Int = EQ_FIXED_DP + trackDp

    /**
     * Track height of the vertical equaliser sliders: what the visible part of the pane ([paneHeightDp], below the
     * pane title and inside the system bars) leaves after the rows above, so title row, presets, both labels and the
     * sliders are on one screen. Never below [EQ_TRACK_MIN_DP] (then the pane scrolls) or above [EQ_TRACK_MAX_DP].
     */
    fun eqTrackHeightDp(paneHeightDp: Float): Int =
        (paneHeightDp.toInt() - EQ_FIXED_DP - EQ_MARGIN_DP).coerceIn(EQ_TRACK_MIN_DP, EQ_TRACK_MAX_DP)

    /** Width of one equaliser column: the share of [contentWidthDp], never below a touch target. */
    fun eqColumnWidthDp(contentWidthDp: Float, bands: Int): Int =
        if (bands <= 0) MIN_ROW_DP else maxOf(MIN_ROW_DP, (contentWidthDp / bands).toInt())

    /** Steps of a slider from [min] to [max] in [step] (the values between the ends). */
    fun sliderSteps(min: Double, max: Double, step: Double): Int = (Math.round((max - min) / step).toInt() - 1).coerceAtLeast(0)
}

/** A page inside a tab that the next settings screen opens first (set by the card "USB update found", read once). */
object SettingsLaunch {
    @Volatile
    var pending: SettingsDetail? = null

    fun take(): SettingsDetail? = pending.also { pending = null }

    /** A tab the next settings screen opens on (set by the sync pill on the map, read once). */
    @Volatile
    var pendingTab: SettingsTab? = null

    fun takeTab(): SettingsTab? = pendingTab.also { pendingTab = null }

    /** What the next settings screen shows first: the asked page, else the asked tab, else [initialTab]. Read once. */
    fun takeStart(initialTab: SettingsTab): SettingsNavState {
        val detail = take()
        val tab = takeTab()
        return when {
            detail != null -> SettingsNavState().open(detail)
            tab != null -> SettingsNavState(tab)
            else -> SettingsNavState(initialTab)
        }
    }
}
