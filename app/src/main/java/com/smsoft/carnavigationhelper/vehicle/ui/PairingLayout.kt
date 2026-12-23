package com.smsoft.carnavigationhelper.vehicle.ui

import kotlin.math.max
import kotlin.math.min

/** Pure layout rules of the pairing step screen (all values in dp), so they can be tested without a device. */
internal object PairingLayout {
    /** Three step circles of 32 dp. */
    const val CIRCLES = 96f
    /** Space left of the three labels (8 dp each). */
    const val LABEL_PADDING = 24f
    /** Two connector lines, at least 28 dp each (12 dp line + 2 x 8 dp padding). */
    const val LINES_MIN = 56f
    const val STROKE_FRACTION = 1f / 15f
    const val WIDE_MIN_WIDTH = 560f
    const val WIDE_MIN_HEIGHT = 200f

    /** All three labels in the row only when their measured widths fit next to the circles and the shortest lines. */
    fun allLabelsFit(labelsWidthDp: Float, availableDp: Float): Boolean =
        labelsWidthDp + CIRCLES + LABEL_PADDING + LINES_MIN <= availableDp

    /** Room of the one label of the compact form (it may take two lines). Never below 0. */
    fun compactLabelMaxDp(availableDp: Float): Float = max(0f, availableDp - CIRCLES - 8f - LINES_MIN)

    /** Chosen from the room of the pane, not from the screen: two columns need width and some height. */
    fun isWide(widthDp: Float, heightDp: Float): Boolean = widthDp >= WIDE_MIN_WIDTH && heightDp >= WIDE_MIN_HEIGHT

    /** Header 56 + steps 40 + gap 12 + bottom padding 24 + one button row 64 above/below the body. */
    private const val WIDE_CHROME = 196f
    /** Same, with the two stacked buttons (64 + 8 + 56) instead of one row. */
    private const val NARROW_CHROME = 56f + 40f + 12f + 24f + 128f

    fun ringSizeDp(wide: Boolean, widthDp: Float, heightDp: Float): Float =
        if (wide) min(120f, max(72f, heightDp - WIDE_CHROME))
        else when {
            heightDp - NARROW_CHROME < 320f -> 72f
            widthDp >= 400f -> 120f
            else -> 96f
        }

    /** The countdown has a fixed size (no font scaling): "10:00" is about 2.9 times as wide as it is high. */
    fun countdownTextDp(ringDp: Float): Float = ringDp * 0.26f

    /** Width of "10:00" at [countdownTextDp] (about 2.5 times the font size), to be checked against the inner circle. */
    fun countdownWidthDp(ringDp: Float): Float = countdownTextDp(ringDp) * 2.5f

    fun innerDiameterDp(ringDp: Float): Float = ringDp - 2f * ringDp * STROKE_FRACTION
}
