package com.smsoft.carnavigationhelper.nav

/**
 * Where the pill of a running sync sits on the idle map (pure, unit-tested). It uses only room that
 * [NavLayout.idleSlots] leaves free, so it never covers the search field, the buttons, the song pill or the start
 * dialog, and it is never placed while navigating (the caller only asks on the idle map).
 *
 * Wide car screen: the bottom row, right of the song pill and left of the map buttons; without a song pill it starts
 * at the left edge. Portrait: one row right under the search field.
 */
object SyncCardLayout {
    /** Widest the pill gets (times the scale). */
    const val MAX_WIDTH_DP = 420f

    /** Below this (times the scale) the pill would only show a cut-off number: it is left out. */
    const val MIN_WIDTH_DP = 150f

    fun slot(
        mode: LayoutMode,
        screen: ScreenDp,
        slots: IdleSlots,
        wants: IdleWants,
        m: NavMetrics = NavLayout.metrics(mode, screen),
    ): RectDp? {
        // The dialog owns the middle of the screen, and a banner at the top of the portrait screen moves the buttons
        if (wants.startDialog) return null
        val left = screen.insetLeftDp + m.edgeDp
        val bottom = screen.heightDp - screen.insetBottomDp - m.edgeDp
        val height = m.informerHeightDp
        val max = MAX_WIDTH_DP * m.scale
        val min = MIN_WIDTH_DP * m.scale
        val rect = if (mode == LayoutMode.WIDE_LANDSCAPE) {
            val from = slots.informer?.let { it.right + m.gapDp } ?: left
            val to = slots.mapControls.left - m.gapDp
            val width = minOf(max, to - from)
            if (width < min) return null
            // Beside the song pill it hugs the pill; alone it sits at the left edge, where the song pill would be
            RectDp(from, bottom - height, from + width, bottom)
        } else {
            if (wants.bannerAtTop) return null
            val top = slots.search.bottom + m.gapDp
            val to = slots.buttons.left - m.gapDp
            val width = minOf(max, to - left)
            if (width < min) return null
            RectDp(left, top, left + width, top + height)
        }
        val taken = listOfNotNull(slots.search, slots.buttons, slots.mapControls, slots.informer)
        return rect.takeIf { r -> taken.none { it.intersects(r) } && r.left >= 0f && r.right <= screen.widthDp && r.bottom <= screen.heightDp }
    }
}
