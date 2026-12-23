package com.smsoft.carnavigationhelper.vehicle.ui

import java.math.BigDecimal
import java.math.RoundingMode

// The one number formatter of all vehicle tiles (screenshot review 2026-12-10, section 2). Decimal point always ".", rounding from the
// shortest decimal text of the value (15.065 -> "15.07", not the binary 15.06499...), a negative that rounds to zero has no sign.
internal object VehicleFormat {
    fun round(v: Double?, decimals: Int): String? = scaled(v, decimals, RoundingMode.HALF_UP)

    // Counters (odometer, energy totals): floored, never shown before they are reached
    fun floor(v: Double?, decimals: Int = 0): String? = scaled(v, decimals, RoundingMode.FLOOR)

    private fun scaled(v: Double?, decimals: Int, mode: RoundingMode): String? {
        if (v == null || v.isNaN() || v.isInfinite()) return null
        return BigDecimal(java.lang.Double.toString(v)).setScale(decimals, mode).toPlainString()
    }
}

// Pure layout arithmetic of the Charge and Car tabs (dp), the numbers the tile rules were designed against
internal object TileLayout {
    const val RAIL_DP = 184
    const val CONTENT_PAD_DP = 16
    const val TILE_PAD_DP = 12

    fun contentDp(screenDp: Int): Int = screenDp - RAIL_DP - 2 * CONTENT_PAD_DP

    // Inner width (inside the tile padding) of tile [index] in a row of the given weights
    fun tileInnerDp(contentDp: Double, weights: List<Float>, index: Int, gapDp: Double = VEHICLE_GAP_DP): Double {
        val free = contentDp - gapDp * (weights.size - 1)
        return free * weights[index] / weights.sum() - 2 * TILE_PAD_DP
    }

    const val VEHICLE_GAP_DP = 8.0
}

internal object CarTabLayout {
    const val TILES = 11

    fun columns(wide: Boolean): Int = if (wide) 3 else 2

    fun rows(wide: Boolean): Int = (TILES + columns(wide) - 1) / columns(wide)

    // Height of the wide Car tab's tile grid: rows of the fixed Car tile plus the gaps
    fun wideHeightDp(): Double = rows(true) * TileSpecs.CAR_WIDE.heightDp.toDouble() + (rows(true) - 1) * TileLayout.VEHICLE_GAP_DP
}

// One tile anatomy, always three fixed lines (label, value + unit, reserved note line), nothing wraps (card height review 2026-12-14,
// section 4). dp here are the CSS px of the adapter's web page: the same table drives both (tools/check_tile_heights.py).
internal data class TileSpec(
    val heightDp: Int,
    val padV: Int,
    val labelDp: Int,
    val valueDp: Int,
    val noteDp: Int,
    val valueSp: Int,
) {
    val contentDp: Int get() = 2 * padV + labelDp + valueDp + noteDp

    /** The same tile with another value type (the line boxes stay the same). */
    fun withValueSp(sp: Int): TileSpec = copy(valueSp = sp)
}

internal enum class TileGrid { CAR, CHARGE, BATTERY_HEROES }

internal object TileSpecs {
    val CAR_WIDE = TileSpec(heightDp = 86, padV = 7, labelDp = 22, valueDp = 32, noteDp = 18, valueSp = 28)
    val CAR_COMPACT = TileSpec(heightDp = 76, padV = 5, labelDp = 20, valueDp = 30, noteDp = 16, valueSp = 26)
    val CHARGE_WIDE = TileSpec(heightDp = 112, padV = 8, labelDp = 22, valueDp = 56, noteDp = 18, valueSp = 30)
    val CHARGE_COMPACT = TileSpec(heightDp = 100, padV = 6, labelDp = 20, valueDp = 52, noteDp = 16, valueSp = 30)
    val CHARGE_DENSE = TileSpec(heightDp = 92, padV = 5, labelDp = 20, valueDp = 46, noteDp = 16, valueSp = 30)
    val HERO_WIDE = TileSpec(heightDp = 112, padV = 8, labelDp = 22, valueDp = 56, noteDp = 18, valueSp = 48)
    val HERO_COMPACT = TileSpec(heightDp = 100, padV = 6, labelDp = 20, valueDp = 52, noteDp = 16, valueSp = 46)
    val HERO_DENSE = TileSpec(heightDp = 92, padV = 5, labelDp = 20, valueDp = 46, noteDp = 16, valueSp = 40)
    val PHONE = TileSpec(heightDp = 96, padV = 10, labelDp = 22, valueDp = 36, noteDp = 18, valueSp = 30)

    /** Value type of the three wide hero tiles of the Charge tab (row 1) at the normal level; the other Charge tiles use [CHARGE_WIDE]'s. */
    const val CHARGE_HERO_SP = 48
    const val LABEL_SP = 18
    const val NOTE_SP = 15
    const val ICON_DP = 16

    /** Line box of a value type: 1.1 x the size (digits only need that), always inside [TileSpec.valueDp]. */
    const val VALUE_LINE_FACTOR = 1.1

    /** Value type of the Charge tab's row 1 per level (the line boxes and the height are those of [CHARGE_WIDE] / [CHARGE_COMPACT] / [CHARGE_DENSE]). */
    fun chargeHeroSp(d: TileDensity): Int = when (d) {
        TileDensity.NORMAL -> CHARGE_HERO_SP
        TileDensity.COMPACT -> 46
        TileDensity.DENSE -> 40
    }

    fun forGrid(grid: TileGrid, wide: Boolean, density: TileDensity = TileDensity.NORMAL): TileSpec = when {
        !wide -> PHONE
        grid == TileGrid.CAR -> if (density == TileDensity.NORMAL) CAR_WIDE else CAR_COMPACT
        grid == TileGrid.CHARGE -> when (density) { TileDensity.NORMAL -> CHARGE_WIDE; TileDensity.COMPACT -> CHARGE_COMPACT; TileDensity.DENSE -> CHARGE_DENSE }
        else -> when (density) { TileDensity.NORMAL -> HERO_WIDE; TileDensity.COMPACT -> HERO_COMPACT; TileDensity.DENSE -> HERO_DENSE }
    }

    val ALL: List<TileSpec> get() = listOf(CAR_WIDE, CAR_COMPACT, CHARGE_WIDE, CHARGE_COMPACT, CHARGE_DENSE, HERO_WIDE, HERO_COMPACT, HERO_DENSE, PHONE)
}

// Three density levels of the wide layout; all tiles of one grid keep one height at every level (screen fit review 2026-12-14, 3.3)
internal enum class TileDensity { NORMAL, COMPACT, DENSE }

internal enum class FitTab { CAR, CHARGE, BATTERY, CELLS }

/** [density] is the first level whose body fits; [scrolls] is true when even the densest does not (the tab then scrolls, with a fade and a chevron). */
internal data class Fit(val density: TileDensity, val scrolls: Boolean)

/** What stands above the tab body: nothing, the fixed 28 dp problem line, or that line at 56 dp with the "Allow Bluetooth" button at its right end. */
internal enum class ProblemBlock(val heightDp: Int) { NONE(0), LINE(28), WITH_BUTTON(56) }

// The pure fit rule. Heights in dp; the layout rounds every dp value on its own to pixels, so the comparison is done in pixels with the same sums
// ([bodyPx]), never in dp with a safety margin. The usable height of the box is MEASURED at run time (BoxWithConstraints); the numbers below are the
// measured box frame, used by the tests only.
internal object VehicleFit {
    const val GAP = 8
    const val CONTENT_PAD = 8
    const val ACTION_ROW = 56
    const val PAUSED_ROW = 56
    const val CELLS_GRID_CARD = 316
    const val CELLS_SUMMARY = 226

    /** Measured on the box (10q screenshots): 1354 x 666 px at 238 dpi, status bar 36 px, nothing below. */
    const val BOX_PX_PER_DP = 1.4875f
    const val BOX_SCREEN_PX = 666
    const val BOX_STATUS_BAR_PX = 36
    const val BOX_USABLE_PX = BOX_SCREEN_PX - BOX_STATUS_BAR_PX

    private fun car(d: TileDensity) = if (d == TileDensity.NORMAL) 86 else 76
    private fun charge(d: TileDensity) = when (d) { TileDensity.NORMAL -> 112; TileDensity.COMPACT -> 100; TileDensity.DENSE -> 92 }
    private fun hero(d: TileDensity) = charge(d)
    private fun cards(d: TileDensity) = if (d == TileDensity.NORMAL) 200 else 188

    /** The elements of the tab body in dp, gaps included, top to bottom (each is rounded to pixels on its own). */
    fun pieces(tab: FitTab, wide: Boolean, d: TileDensity, pausedRow: Boolean = false): List<Int> {
        val l = ArrayList<Int>()
        if (pausedRow) { l += PAUSED_ROW; l += GAP }
        if (!wide) {
            // The phone has one tile height (96 dp). Estimates of the non-tile parts; the phone scrolls on every tab
            when (tab) {
                FitTab.CAR, FitTab.CHARGE -> for (i in 0 until 6) { if (i > 0) l += GAP; l += 96 }
                FitTab.BATTERY -> l += listOf(128, GAP, 28, GAP, 96, GAP, 96, GAP, 56, GAP, 336, GAP, 280)
                FitTab.CELLS -> l += listOf(56, GAP, 56, GAP, 28, GAP, 340, GAP, 226, GAP, 96)
            }
            return l
        }
        when (tab) {
            FitTab.CAR -> for (i in 0 until 4) { if (i > 0) l += GAP; l += car(d) }
            FitTab.CHARGE -> for (i in 0 until 3) { if (i > 0) l += GAP; l += charge(d) }
            FitTab.BATTERY -> l += listOf(ACTION_ROW, GAP, hero(d), GAP, cards(d))
            FitTab.CELLS -> l += listOf(ACTION_ROW, GAP, maxOf(CELLS_GRID_CARD, CELLS_SUMMARY + GAP + hero(d)))
        }
        return l
    }

    fun bodyDp(tab: FitTab, wide: Boolean, d: TileDensity, pausedRow: Boolean = false): Int = pieces(tab, wide, d, pausedRow).sum()

    fun px(dp: Int, pxPerDp: Float): Int = Math.round(dp * pxPerDp)

    fun bodyPx(tab: FitTab, wide: Boolean, d: TileDensity, pxPerDp: Float, pausedRow: Boolean = false): Int =
        pieces(tab, wide, d, pausedRow).sumOf { px(it, pxPerDp) }

    /** Height of the problem block plus its gap to the body, in pixels (0 for none). */
    fun problemPx(p: ProblemBlock, pxPerDp: Float): Int = if (p == ProblemBlock.NONE) 0 else px(p.heightDp, pxPerDp) + px(GAP, pxPerDp)

    /** The whole content column in pixels: padding top and bottom, problem block, body. */
    fun totalPx(tab: FitTab, wide: Boolean, d: TileDensity, pxPerDp: Float, pausedRow: Boolean = false, problem: ProblemBlock = ProblemBlock.NONE): Int =
        2 * px(CONTENT_PAD, pxPerDp) + problemPx(problem, pxPerDp) + bodyPx(tab, wide, d, pxPerDp, pausedRow)

    /** Tile rows (grid rows and card rows) of the wide tab that share the free height; the fixed rows (action row, paused row) never grow. Cells: none. */
    fun stretchRows(tab: FitTab, wide: Boolean): Int = if (!wide) 0 else when (tab) {
        FitTab.CAR -> 4
        FitTab.CHARGE -> 3
        FitTab.BATTERY -> 2
        FitTab.CELLS -> 0
    }

    /**
     * Pixels added to the height of every stretch row so that the body ends at the bottom of the viewport (no empty strip under the last row).
     * 0 when the body does not fit (the tab scrolls) or has no stretch rows. Floored per row, so the sum never exceeds the free height.
     */
    fun extraPerRowPx(tab: FitTab, wide: Boolean, d: TileDensity, availablePx: Int, pxPerDp: Float, pausedRow: Boolean = false): Int {
        val rows = stretchRows(tab, wide)
        if (rows == 0) return 0
        val free = availablePx - bodyPx(tab, wide, d, pxPerDp, pausedRow)
        return if (free <= 0) 0 else free / rows
    }

    /** The first level whose body fits [availablePx] (the free height of the tab body: container minus padding and problem block); the densest with scrolls = true when none does. */
    fun pick(tab: FitTab, wide: Boolean, availablePx: Int, pxPerDp: Float = 1f, pausedRow: Boolean = false): Fit {
        for (d in TileDensity.entries) if (bodyPx(tab, wide, d, pxPerDp, pausedRow) <= availablePx) return Fit(d, false)
        return Fit(TileDensity.entries.last(), true)
    }
}
// Result of [TileText.valueStep]: [percent] of the grid's value type; [ellipsis] when even the smallest step does not fit
internal data class ValueStep(val percent: Int, val ellipsis: Boolean)

// Pure text rules of the tile (the page script has the same two functions)
internal object TileText {
    private const val SEP = " · "
    private val BREAKS = Regex("\\s*[\\r\\n]+\\s*")

    /**
     * The one note line of a tile. No value: the [reason]. Value and stale ([age] != null): the age FIRST, then the [note] (an ellipsis
     * can only cut the note). Value, fresh: the [note]. Empty when there is nothing to say. Never a line break.
     */
    fun noteLine(hasValue: Boolean, reason: String?, note: String?, age: String?): String {
        val n = note?.takeIf { it.isNotBlank() }
        val raw = when {
            !hasValue -> reason.orEmpty()
            age != null -> if (n != null) age + SEP + n else age
            else -> n.orEmpty()
        }
        return raw.replace(BREAKS, " ").trim()
    }

    // Width model (estimate, calibrate on the box): digit 0.60 em, narrow signs 0.30, dashes 0.50, other characters 0.55; the unit and
    // the space before it at 0.6 x the value size
    private fun em(c: Char): Double = when {
        c.isDigit() -> 0.60
        c == '.' || c == ',' || c == ':' || c == ' ' || c == '·' || c == '-' || c == '~' -> 0.30
        c == '–' || c == '—' -> 0.50
        else -> 0.55
    }

    fun widthDp(text: String, unit: String, sizeSp: Double): Double {
        val v = text.sumOf { em(it) } * sizeSp
        val u = if (unit.isEmpty()) 0.0 else (0.30 + unit.sumOf { em(it) }) * sizeSp * 0.6
        return v + u
    }

    /** The first of 100 %, 85 %, 70 % of [baseSp] whose estimated width fits [innerDp]; below 70 % the value is ellipsised. */
    fun valueStep(text: String, unit: String, innerDp: Double, baseSp: Int): ValueStep {
        for (p in listOf(100, 85, 70)) if (widthDp(text, unit, baseSp * p / 100.0) <= innerDp) return ValueStep(p, false)
        return ValueStep(70, true)
    }
}
