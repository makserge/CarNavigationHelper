package com.smsoft.carnavigationhelper.nav

/**
 * Pure decisions of the "now playing" informer and of the idle map overlay (unit-tested). The informer is one small
 * pill with the title only and one tap target that opens the player. Its place and size come from
 * [NavLayout.navSlots] and [NavLayout.idleSlots]: it is the first element that gives way when there is no room.
 */
object NowPlayingLogic {
    /**
     * The song line of the informer and the bar: "Artist - Title" (the artist part is regular, the title bold).
     * [artistPart] is empty when the artist is unknown; [title] is never cut to make room for it.
     */
    data class SongLine(val artistPart: String, val title: String)

    fun songLine(title: String, artist: String): SongLine {
        val t = title.trim()
        val a = artist.trim()
        // An artist that only repeats the title, or "<unknown>" style placeholders, adds nothing
        val useful = a.isNotEmpty() && !a.equals(t, ignoreCase = true) && a != "<unknown>" && !a.equals("unknown", ignoreCase = true)
        return SongLine(if (useful) "$a – " else "", t)
    }

    /** Shown only while the setting is on, the map is in front and a track is loaded (playing or paused). */
    fun visible(settingOn: Boolean, trackLoaded: Boolean, mapInFront: Boolean): Boolean =
        settingOn && trackLoaded && mapInFront

    /** Space kept between the informer and its neighbours at scale 1.0 (the layout uses the scaled gap). */
    const val SLOT_GAP_DP = 8

    /** Where the gear / collapse / player buttons of the idle map sit. */
    enum class IdleButtonsPlace { TOP_COLUMN, BOTTOM_COLUMN }

    /**
     * Wide: always a column at the top right. Portrait: at the top right while nothing is going on (that is where the
     * start dialog shows too, clear of its centre); with a banner at the top (picking a destination, routing, arrival,
     * error) above the zoom column at the bottom right.
     */
    fun idleButtonsPlace(wide: Boolean, navigationIdle: Boolean, picking: Boolean): IdleButtonsPlace =
        if (wide || (navigationIdle && !picking)) IdleButtonsPlace.TOP_COLUMN else IdleButtonsPlace.BOTTOM_COLUMN

    /** The start dialog shows on the forced Main entry while the navigation is idle and no destination is picked. */
    fun startDialogUp(mapInFront: Boolean, navigationIdle: Boolean, picking: Boolean, forced: Boolean): Boolean =
        mapInFront && navigationIdle && !picking && forced

    /**
     * Widest the start dialog may be on a screen without insets. Wide: the screen minus a button column at both sides
     * (centred, so it never reaches the column at the right edge), at most 640 dp. Portrait: 560 dp, with 24 dp at
     * each side.
     */
    fun startDialogMaxWidthDp(screenWidthDp: Float, screenHeightDp: Float, wide: Boolean): Float =
        NavLayout.startDialogMaxWidthDp(
            if (wide) LayoutMode.WIDE_LANDSCAPE else LayoutMode.PORTRAIT, ScreenDp(screenWidthDp, screenHeightDp),
        )

    /** What of the idle map overlay (no running navigation) is drawn. */
    data class IdleOverlay(val buttons: Boolean, val informer: Boolean)

    /**
     * [panelOpen]: the place search, the place actions or the EV trip sheet is open. The informer is hidden then (it
     * would lie over the panel and take its taps). The buttons stay in the wide layout (top right, clear of the
     * 640 dp centred panels) and are hidden in portrait (the panels fill the width).
     */
    fun idleOverlay(navigating: Boolean, mapInFront: Boolean, wide: Boolean, panelOpen: Boolean): IdleOverlay {
        if (navigating || !mapInFront) return IdleOverlay(buttons = false, informer = false)
        return IdleOverlay(buttons = wide || !panelOpen, informer = !panelOpen)
    }

    /** Title line: the title, else the file name (display title), else the artist. Blank when nothing is known. */
    fun titleLine(title: String?, artist: String?, displayTitle: String?): String {
        val t = title?.trim().orEmpty()
        val a = artist?.trim().orEmpty()
        return when {
            t.isNotEmpty() -> t
            !displayTitle.isNullOrBlank() -> displayTitle.trim()
            else -> a
        }
    }

    /** The artist line is left out when it only repeats the title line. */
    fun artistLine(titleLine: String, artist: String?): String {
        val a = artist?.trim().orEmpty()
        return if (a.isEmpty() || a.equals(titleLine, ignoreCase = true)) "" else a
    }
}
