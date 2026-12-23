package com.smsoft.carnavigationhelper.nav

/** The two layouts of the navigation display. */
enum class LayoutMode { PORTRAIT, WIDE_LANDSCAPE }

/** Map padding in pixels: the camera keeps the car in the middle of the area that is left free. */
data class MapPaddingPx(val left: Int, val top: Int, val right: Int, val bottom: Int)

/** A rectangle on the screen in dp. */
data class RectDp(val left: Float, val top: Float, val right: Float, val bottom: Float) {
    val width: Float get() = right - left
    val height: Float get() = bottom - top
    val area: Float get() = width.coerceAtLeast(0f) * height.coerceAtLeast(0f)

    /** True when the two rectangles share any area (touching edges do not count). */
    fun intersects(o: RectDp): Boolean = left < o.right && o.left < right && top < o.bottom && o.top < bottom

    fun inflate(by: Float): RectDp = RectDp(left - by, top - by, right + by, bottom + by)
}

/**
 * The window in dp with the system font scale and the safe-drawing insets (status bar, navigation bar, cutout).
 * [interfaceScale] is the setting "Interface size" (1.0 = 100 %).
 */
data class ScreenDp(
    val widthDp: Float,
    val heightDp: Float,
    val fontScale: Float = 1f,
    val insetLeftDp: Float = 0f,
    val insetTopDp: Float = 0f,
    val insetRightDp: Float = 0f,
    val insetBottomDp: Float = 0f,
    val interfaceScale: Float = 1f,
)

/**
 * Every size of the map overlay, in dp. All of them come from the screen ([NavLayout.metrics]), nothing is a fixed
 * big value. The text sizes are final sizes in dp too: the system font scale is already inside (damped), so the UI
 * draws them without applying the font scale a second time.
 */
data class NavMetrics(
    /** Scale of everything: the screen (1.0 on the 448 dp high car display) times the setting "Interface size". */
    val scale: Float,
    /** What the font scale adds to the text and to the height of the elements. */
    val textFactor: Float,
    val heightFactor: Float,
    val edgeDp: Float,
    val gapDp: Float,
    /**
     * Turn card: the arrow, next to it the distance and below the distance the street name. [turnCardHeightDp] is
     * the card with one line of the street name and without the "then" row ([NavLayout.turnCardHeightDp] gives the
     * height with a second line and the row).
     */
    val turnCardWidthDp: Float,
    val turnCardHeightDp: Float,
    val turnArrowDp: Float,
    val turnDistanceTextDp: Float,
    val turnStreetTextDp: Float,
    val shieldTextDp: Float,
    /** The "then" row at the bottom of the turn card ([thenWidthDp] is not used any more). */
    val thenWidthDp: Float,
    val thenHeightDp: Float,
    val thenTextDp: Float,
    val thenArrowDp: Float,
    /** Road event / EV pill under the turn card. */
    val pillHeightDp: Float,
    val pillTextDp: Float,
    val pillIconDp: Float,
    val pillMinWidthDp: Float,
    val speedBubbleDp: Float,
    val speedTextDp: Float,
    val speedUnitTextDp: Float,
    /** The speed limit sign that overlaps the right edge of the speed bubble at its top. */
    val limitSignDp: Float,
    val etaHeightDp: Float,
    /** Room the menu button and the three values of the ETA bar need; the song title gets the rest of the bar. */
    val etaMaxWidthDp: Float,
    val etaPrimaryTextDp: Float,
    val etaSecondaryTextDp: Float,
    /**
     * Round buttons over the map (never below 48 dp). The button column at the right edge may use a smaller size
     * when six of these do not fit into the height ([NavSlots.buttonDp]).
     */
    val buttonDp: Float,
    val informerHeightDp: Float,
    /** Width of the song banner without a trip: [NavLayout.INFORMER_WIDTH_FRACTION] of the screen width. While a trip runs it takes all the room the trip elements leave ([SongInformerWidth]). */
    val informerMaxWidthDp: Float,
    val informerMinWidthDp: Float,
    val informerTextDp: Float,
    /** The menu that opens from the ETA bar. */
    val panelWidthDp: Float,
    val panelTileDp: Float,
    val panelTextDp: Float,
    /** The closed search field of the idle map. */
    val searchWidthDp: Float,
    /** The pill with the name of the current road under the car. */
    val roadPillHeightDp: Float = 0f,
    val roadPillMaxWidthDp: Float = 0f,
) {
    /** How far the limit sign sticks out of the speed bubble to the right (it does not stick out at the top). */
    val limitOverhangDp: Float get() = limitSignDp * NavLayout.LIMIT_OVERHANG_FRACTION

    /** Width of the speed bubble with the limit sign; its height is the bubble. */
    val speedClusterDp: Float get() = speedBubbleDp + limitOverhangDp
}

/** What the navigation overlay would like to show; [NavLayout.navSlots] decides what gets a place. */
data class NavWants(
    val then: Boolean = false,
    val notice: Boolean = false,
    val informer: Boolean = false,
    /** Lines the street name of the turn card needs (1 or 2, see [NavLayout.streetLines]). */
    val streetLines: Int = 1,
    /** The name of the current road is known: a pill under the car shows it. */
    val roadName: Boolean = false,
    /** The lane row (lane guidance) is wanted under the main part of the turn card. */
    val lanes: Boolean = false,
)

/** The places of the navigation overlay. A null slot is hidden (no room or not wanted). */
data class NavSlots(
    /** The whole turn card, with the second line of the street name and the "then" row when they are shown. */
    val turnCard: RectDp,
    /** The "then" row: the bottom part of [turnCard], null when not wanted or without room. */
    val thenRow: RectDp?,
    val noticePill: RectDp?,
    /** The speed bubble with the room for the limit sign at its right edge. */
    val speed: RectDp,
    /** The bar at the bottom: on the wide screen from the left edge to the button column. */
    val eta: RectDp,
    /**
     * The song title: without a trip [NavLayout.INFORMER_WIDTH_FRACTION] of the screen wide, while navigating all the
     * room the trip elements leave ([SongInformerWidth]). Wide: the right part of the bar [eta]
     * up to its right end (it is inside that rectangle). Portrait: a pill of its own in the row above the bar.
     */
    val informer: RectDp?,
    /**
     * The column of round buttons at the right edge, always shown, at the same place as on the idle map: settings,
     * player and minimise ([buttons], the first [buttonCount] of them), then recenter, zoom in and zoom out
     * ([mapControls], the first [mapControlCount] of them). A count is below three only on a screen too low for six
     * buttons of 48 dp (wide) or without room above the ETA bar (portrait).
     */
    val buttons: RectDp,
    val buttonCount: Int,
    val mapControls: RectDp,
    val mapControlCount: Int,
    /** The menu behind the ETA bar (beside it on the wide screen, at the bottom in portrait, never over the turn card). */
    val panel: RectDp,
    /** Size of the buttons of the column and the gap between them ([NavMetrics.buttonDp] unless the column is squeezed). */
    val buttonDp: Float,
    val columnGapDp: Float,
    /** Lines of the street name in the turn card (2 only when wanted and there is room). */
    val streetLines: Int = 1,
    /** The pill with the name of the current road under the car, null when not wanted or without room. */
    val roadPill: RectDp? = null,
    /** The lane row: the part of [turnCard] above the "then" row, null when not wanted or without room. */
    val laneRow: RectDp? = null,
) {
    /** The parts of the button column that hold at least one button. */
    fun buttonColumn(): List<RectDp> =
        listOfNotNull(buttons.takeIf { buttonCount > 0 }, mapControls.takeIf { mapControlCount > 0 })

    /** Everything that stays on the map while driving. */
    fun permanent(): List<RectDp> =
        listOfNotNull(turnCard, noticePill, speed, eta, informer?.takeUnless { it.intersects(eta) }, roadPill) + buttonColumn()
}

data class IdleWants(
    val informer: Boolean = false,
    val startDialog: Boolean = false,
    /** Portrait: a banner fills the top (picking, routing, arrival, error), the buttons move to the bottom right. */
    val bannerAtTop: Boolean = false,
)

/** The places of the idle map (no route). */
data class IdleSlots(
    val search: RectDp,
    /** Column of settings, player and minimise. */
    val buttons: RectDp,
    val mapControls: RectDp,
    val mapControlCount: Int,
    val informer: RectDp?,
    /** Horizontal extent of the start dialog (it is centred vertically and as high as its content). */
    val dialogLeftDp: Float,
    val dialogRightDp: Float,
    /** Size of the buttons of the column and the gap between them, as in [NavSlots]. */
    val buttonDp: Float,
    val columnGapDp: Float,
)

/** Which line sits in the one pill under the turn card. */
enum class NoticeKind { EV_AT_STOP, ROAD_EVENT, EV_REPLAN, EV_NEXT_STOP }

/** Where the notice is shown right now ([NavLayout.noticeShow]): each line is on the screen only once. */
data class NoticeShow(
    /** The pill under the turn card. */
    val pill: Boolean,
    /** The line of the next road event in the menu behind the ETA bar. */
    val menuEventLine: Boolean,
)

/** Pure layout decisions (unit-tested). The car display is a very wide and low landscape screen. */
object NavLayout {
    /** Width / height from which the screen counts as the wide car display. */
    const val WIDE_ASPECT = 1.8f

    /** The owner's car box: 1354 x 666 px at 238 dpi = 910 x 448 dp. The screen scale is 1.0 at this height. */
    const val REFERENCE_HEIGHT_DP = 448f
    const val REFERENCE_PORTRAIT_WIDTH_DP = 411f
    const val SCALE_MIN = 0.9f
    const val SCALE_MAX = 1.35f
    const val SCALE_MAX_PORTRAIT = 1.2f

    /** The scale never goes below this, however small the screen is. */
    const val SCALE_FLOOR = 0.5f

    /**
     * The sizes below are made for the car screen, read from the driver's seat. A phone in the hand or in a holder is
     * closer: the phone layout uses this share of them (32 sp turn distance, 48 dp buttons).
     */
    const val PORTRAIT_SIZE_FACTOR = 0.8f

    /** Setting "Interface size" in percent: it multiplies the screen scale and the size of the map labels. */
    const val INTERFACE_PERCENT_MIN = 85
    const val INTERFACE_PERCENT_MAX = 150
    const val INTERFACE_PERCENT_STEP = 5
    const val INTERFACE_PERCENT_DEFAULT = 100

    /** The stored percent value snapped to a step inside the limits. */
    fun interfacePercent(percent: Int): Int {
        val p = percent.coerceIn(INTERFACE_PERCENT_MIN, INTERFACE_PERCENT_MAX)
        return Math.round(p / INTERFACE_PERCENT_STEP.toFloat()) * INTERFACE_PERCENT_STEP
    }

    fun interfaceScale(percent: Int): Float = interfacePercent(percent) / 100f

    /** Road names, place names, house numbers and road signs of the map are this much bigger on the car screen. */
    const val MAP_LABEL_SCALE_WIDE = 1.3f

    /** Factor for the label sizes of the map style: bigger on the car screen, times the setting "Interface size". */
    fun mapLabelScale(mode: LayoutMode, interfaceScale: Float): Float =
        (if (mode == LayoutMode.WIDE_LANDSCAPE) MAP_LABEL_SCALE_WIDE else 1f) *
            interfaceScale.coerceIn(INTERFACE_PERCENT_MIN / 100f, INTERFACE_PERCENT_MAX / 100f)

    /**
     * Sizes at scale 1.0 and font scale 1.0, about as on the driving screen of Waze on a car display: read from the
     * driver's seat. Text in sp, the rest in dp.
     */
    const val TURN_DISTANCE_SP = 40f
    const val TURN_STREET_SP = 26f
    const val SHIELD_SP = 18f
    const val THEN_SP = 20f
    const val ETA_PRIMARY_SP = 36f
    const val ETA_SECONDARY_SP = 22f
    const val PILL_SP = 20f
    const val INFORMER_SP = 26f
    const val SPEED_SP = 30f
    const val SPEED_UNIT_SP = 18f
    const val PANEL_SP = 20f
    const val TURN_ARROW_DP = 72f
    const val SPEED_BUBBLE_DP = 76f
    /** The speed limit sign: a little smaller than the speed bubble (76 dp), still read at a glance from the driver's seat. */
    const val LIMIT_SIGN_DP = 60f
    /** The sign is never higher than this part of the speed bubble, so it does not stick out at the top. */
    const val LIMIT_SIGN_MAX_OF_BUBBLE = 0.9f
    /** This part of the sign sticks out of the bubble to the right; the rest overlaps its edge, clear of the number. */
    const val LIMIT_OVERHANG_FRACTION = 0.85f
    const val ETA_HEIGHT_DP = 68f
    const val BUTTON_DP = 60f
    const val EDGE_WIDE_DP = 12f
    const val EDGE_PORTRAIT_DP = 8f
    const val GAP_DP = 8f

    /** Share of the width the turn card (and the ETA bar below it) takes in the wide layout, and its limits. */
    const val TURN_CARD_FRACTION = 0.40f
    const val TURN_CARD_MAX_FRACTION = 0.47f
    const val TURN_CARD_MAX_DP = 400f
    const val TURN_CARD_HEIGHT_DP = 96f

    /** Room in the turn card beside the distance text at scale 1.0: the arrow, the gap and the padding. */
    const val TURN_CARD_FIXED_DP = TURN_ARROW_DP + 34f

    /** The distance text is at most this many characters ("12.5 km"). */
    const val TURN_DISTANCE_CHARS = 7

    /** Narrowest turn card at scale 1.0 that holds the arrow and the distance with the text factor [textFactor]. */
    fun turnCardMinDp(textFactor: Float): Float =
        TURN_CARD_FIXED_DP + TURN_DISTANCE_SP * textFactor * CHAR_EM * TURN_DISTANCE_CHARS

    /**
     * Share of the height that is kept free above the car. Wide: the car sits in the middle between this line and
     * the bar at the bottom ([mapPadding]), which is the lower third of the map.
     */
    const val CAR_TOP_FRACTION_WIDE = 0.42f
    const val CAR_TOP_FRACTION_PORTRAIT = 0.30f

    /** The road events list closes by itself after this time without a touch, so it never stays over the map. */
    const val EVENTS_PANEL_AUTO_CLOSE_MS = 15_000L

    /** The card of a tapped road event marker closes by itself after this time. */
    const val EVENT_CARD_AUTO_CLOSE_MS = 6_000L

    /** Road event markers on the map: about 44 dp on the car screen, scaled like the rest, never below 32 dp. */
    const val EVENT_MARKER_DP = 44f
    const val EVENT_MARKER_MIN_DP = 32f

    fun eventMarkerDp(m: NavMetrics): Float = maxOf(EVENT_MARKER_MIN_DP, EVENT_MARKER_DP * m.scale)

    /** Width of the road event card at scale 1.0, and its height: three lines of text. */
    const val EVENT_CARD_WIDTH_DP = 400f

    fun eventCardHeightDp(m: NavMetrics): Float = m.pillTextDp * 1.2f * 3 + 2 * 10f * m.scale + 4f * m.scale

    /**
     * Where the card of a tapped road event marker goes: under the turn card column, at the left, where the map
     * padding keeps the route away (the markers sit on the route ahead of the car, so the card never hides them), and
     * clear of the speed bubble and the map buttons. When the column leaves no room there (wide screen with a large
     * interface size or font), at the top between the turn card and the map buttons, under a notice pill that sits
     * there.
     */
    fun eventCard(mode: LayoutMode, screen: ScreenDp, slots: NavSlots, m: NavMetrics = metrics(mode, screen)): RectDp {
        val wide = mode == LayoutMode.WIDE_LANDSCAPE
        val h = eventCardHeightDp(m)
        val want = EVENT_CARD_WIDTH_DP * m.scale
        val l = screen.insetLeftDp + m.edgeDp
        // Only what hangs under the turn card counts (the notice pill may sit beside the card)
        val hanging = listOfNotNull(slots.noticePill).filter { it.left < slots.turnCard.right }
        val top = maxOf(slots.turnCard.bottom, hanging.maxOfOrNull { it.bottom } ?: 0f) + m.gapDp
        val right = if (wide) l + maxOf(want, slots.turnCard.width) else minOf(slots.buttons.left - m.gapDp, l + want)
        val under = RectDp(l, top, right, top + h)
        val blocked = listOfNotNull(slots.speed, slots.informer, slots.eta, slots.noticePill, slots.roadPill) + slots.buttonColumn()
        if (blocked.none { it.inflate(m.gapDp / 2).intersects(under) }) return under
        val left = slots.turnCard.right + 2 * m.gapDp
        val end = slots.buttons.left - 2 * m.gapDp
        val width = minOf(want, end - left).coerceAtLeast(0f)
        val x = left + (end - left - width) / 2f
        val beside = slots.noticePill?.takeIf { it.left >= slots.turnCard.right }
        val y = beside?.let { it.bottom + m.gapDp } ?: slots.turnCard.top
        return RectDp(x, y, x + width, y + h)
    }

    /** The menu behind the ETA bar closes after this time without a touch. */
    const val MENU_AUTO_CLOSE_MS = 8_000L

    /** Smallest touch target and smallest text of the settings screens. */
    const val MIN_TOUCH_DP = 56
    const val MIN_TEXT_SP = 18

    /** Smallest touch target and, at scale 1.0, smallest text over the map. */
    const val MAP_MIN_TOUCH_DP = 48f
    const val MAP_MIN_TEXT_SP = 18

    /** Screen scale: from the height on the wide car screen, from the short side in the phone layout. */
    fun scale(mode: LayoutMode, widthDp: Float, heightDp: Float): Float = when (mode) {
        LayoutMode.WIDE_LANDSCAPE -> (heightDp / REFERENCE_HEIGHT_DP).coerceIn(SCALE_MIN, SCALE_MAX)
        LayoutMode.PORTRAIT ->
            (minOf(widthDp, heightDp) / REFERENCE_PORTRAIT_WIDTH_DP).coerceIn(SCALE_MIN, SCALE_MAX_PORTRAIT)
    }

    /**
     * Biggest scale at which the elements that always stay still fit into the safe area of [screen]. Wide: the turn
     * card, the speed bubble and the ETA bar one above the other in the height, and the arrow with a distance like
     * "12.5 km" in a turn card of at most [TURN_CARD_MAX_FRACTION] of the width. Portrait: the same text in the turn
     * card across the width.
     */
    fun fitScale(mode: LayoutMode, screen: ScreenDp): Float {
        val tf = textFactor(screen.fontScale)
        val hf = heightFactor(screen.fontScale)
        val width = screen.widthDp - screen.insetLeftDp - screen.insetRightDp
        val height = screen.heightDp - screen.insetTopDp - screen.insetBottomDp
        return when (mode) {
            LayoutMode.WIDE_LANDSCAPE -> {
                val margins = 2 * EDGE_WIDE_DP + 2 * GAP_DP
                val stack = (TURN_CARD_HEIGHT_DP + SPEED_BUBBLE_DP) * hf
                var byHeight = height / (margins + stack + ETA_HEIGHT_DP * hf)
                // The ETA bar is a touch target: it stops shrinking at 48 dp
                if (ETA_HEIGHT_DP * hf * byHeight < MAP_MIN_TOUCH_DP) byHeight = (height - MAP_MIN_TOUCH_DP) / (margins + stack)
                minOf(byHeight, width * TURN_CARD_MAX_FRACTION / turnCardMinDp(tf))
            }
            LayoutMode.PORTRAIT -> width / (2 * EDGE_PORTRAIT_DP + turnCardMinDp(tf))
        }
    }

    /**
     * The scale of everything over the map: the screen scale times the setting "Interface size" (and
     * [PORTRAIT_SIZE_FACTOR] in the phone layout), never bigger than what fits ([fitScale]). So a large interface
     * size on a low screen shrinks back instead of overlapping.
     */
    fun scale(mode: LayoutMode, screen: ScreenDp): Float {
        val ui = screen.interfaceScale.coerceIn(INTERFACE_PERCENT_MIN / 100f, INTERFACE_PERCENT_MAX / 100f)
        val size = if (mode == LayoutMode.PORTRAIT) PORTRAIT_SIZE_FACTOR else 1f
        return minOf(scale(mode, screen.widthDp, screen.heightDp) * size * ui, fitScale(mode, screen)).coerceAtLeast(SCALE_FLOOR)
    }

    /** Text follows the system font scale (0.85 to 1.3) by half: 1.3 gives 15 % bigger text. */
    fun textFactor(fontScale: Float): Float = 1f + (fontScale.coerceIn(0.85f, 1.3f) - 1f) * 0.5f

    /** The elements grow less than the text, so the map keeps its room. */
    fun heightFactor(fontScale: Float): Float = 1f + (fontScale.coerceIn(0.85f, 1.3f) - 1f) * 0.35f

    /**
     * Width of the turn card in the wide layout: [TURN_CARD_FRACTION] of the screen, wide enough for the arrow and
     * the distance, at most [TURN_CARD_MAX_DP] at scale 1.0 and never more than [TURN_CARD_MAX_FRACTION] of the screen.
     */
    fun turnCardWidthDp(screenWidthDp: Float, scale: Float, textFactor: Float = 1f): Float {
        val min = turnCardMinDp(textFactor) * scale
        return (screenWidthDp * TURN_CARD_FRACTION)
            .coerceIn(min, maxOf(min, TURN_CARD_MAX_DP * scale))
            .coerceAtMost(maxOf(screenWidthDp * TURN_CARD_MAX_FRACTION, turnCardMinDp(1f) * SCALE_FLOOR))
    }

    fun metrics(mode: LayoutMode, screen: ScreenDp): NavMetrics {
        val s = scale(mode, screen)
        val tf = textFactor(screen.fontScale)
        val hf = heightFactor(screen.fontScale)
        val kt = s * tf
        val kh = s * hf
        val wide = mode == LayoutMode.WIDE_LANDSCAPE
        val edge = (if (wide) EDGE_WIDE_DP else EDGE_PORTRAIT_DP) * s
        val usable = screen.widthDp - screen.insetLeftDp - screen.insetRightDp - 2 * edge
        val turnCardWidth = if (wide) turnCardWidthDp(screen.widthDp, s, tf).coerceAtMost(usable) else usable
        return NavMetrics(
            scale = s, textFactor = tf, heightFactor = hf,
            edgeDp = edge, gapDp = GAP_DP * s,
            turnCardWidthDp = turnCardWidth,
            turnCardHeightDp = TURN_CARD_HEIGHT_DP * kh,
            turnArrowDp = TURN_ARROW_DP * s,
            turnDistanceTextDp = TURN_DISTANCE_SP * kt,
            turnStreetTextDp = TURN_STREET_SP * kt,
            shieldTextDp = SHIELD_SP * kt,
            thenWidthDp = 62f * kt + 60f * s,
            thenHeightDp = 40f * kh,
            thenTextDp = THEN_SP * kt,
            thenArrowDp = 28f * s,
            pillHeightDp = 48f * kh,
            pillTextDp = PILL_SP * kt,
            pillIconDp = 26f * s,
            pillMinWidthDp = 170f * s,
            speedBubbleDp = SPEED_BUBBLE_DP * kh,
            speedTextDp = SPEED_SP * kt,
            speedUnitTextDp = SPEED_UNIT_SP * kt,
            limitSignDp = minOf(LIMIT_SIGN_DP * s, SPEED_BUBBLE_DP * kh * LIMIT_SIGN_MAX_OF_BUBBLE),
            etaHeightDp = maxOf(MAP_MIN_TOUCH_DP, ETA_HEIGHT_DP * kh),
            etaMaxWidthDp = ETA_VALUES_DP * kt,
            etaPrimaryTextDp = ETA_PRIMARY_SP * kt,
            etaSecondaryTextDp = ETA_SECONDARY_SP * kt,
            buttonDp = maxOf(MAP_MIN_TOUCH_DP, BUTTON_DP * s),
            informerHeightDp = 48f * kh,
            informerMaxWidthDp = screen.widthDp * INFORMER_WIDTH_FRACTION,
            informerMinWidthDp = 140f * s,
            informerTextDp = INFORMER_SP * kt,
            panelWidthDp = if (wide) minOf(440f * kt, usable * 0.5f) else usable,
            panelTileDp = 68f * kh,
            panelTextDp = PANEL_SP * kt,
            searchWidthDp = minOf(250f * kt, usable * 0.5f),
            roadPillHeightDp = 36f * kh,
            roadPillMaxWidthDp = 280f * s,
        )
    }

    /** Line height of a single-line text of [textDp] in the cards. */
    fun lineHeightDp(textDp: Float): Float = textDp * 1.16f

    /** Vertical padding inside the turn card. */
    fun turnCardPaddingDp(m: NavMetrics): Float = 8f * m.scale

    /** Room of the menu button, the paddings and the three values of the ETA bar at scale 1.0 ("11:59 PM", "38 min", "61.4 km"). */
    const val ETA_VALUES_DP = 460f

    /**
     * The song banner is this share of the screen width on the idle map; while a trip runs it takes the maximum room
     * the trip elements leave ([SongInformerWidth]). Hidden below [NavMetrics.informerMinWidthDp].
     */
    const val INFORMER_WIDTH_FRACTION = 0.5f

    /**
     * The least room the menu button, the paddings and the three values of the ETA bar need at scale 1.0 beside the
     * song: the two small values in two lines beside the big one ([fitEta]), all at the smallest text size
     * ("11:59 PM", "12 h 05 min", "1234 km" need 294 dp at most sizes, 246.14 of 246.1 at 115 %; the rest covers the rounding of the text sizes).
     */
    const val ETA_STACKED_DP = 304f

    /** [ETA_STACKED_DP] at the scale and font of [m]. */
    fun etaStackedWidthDp(m: NavMetrics): Float = ETA_STACKED_DP * m.scale * m.textFactor

    /** Height of the turn card with [streetLines] lines of the street name and, with [then], the "then" row. */
    fun turnCardHeightDp(m: NavMetrics, streetLines: Int, then: Boolean, lanes: Boolean = false): Float =
        m.turnCardHeightDp + (streetLines.coerceIn(1, 2) - 1) * lineHeightDp(m.turnStreetTextDp) + (if (then) m.thenHeightDp else 0f) +
            (if (lanes) laneRowHeightDp(m) else 0f)

    /** Height of the lane row of the turn card: that of the "then" row. */
    fun laneRowHeightDp(m: NavMetrics): Float = m.thenHeightDp

    /** Width of one lane cell: 36 dp at scale 1, shrinking to fit [lanes] in [innerWidthDp], never under 24 dp; null = it does not fit, no row. */
    fun laneCellDp(lanes: Int, innerWidthDp: Float, scale: Float): Float? {
        if (lanes <= 0) return null
        val gap = 4f * scale
        val fit = (innerWidthDp - gap * (lanes - 1)) / lanes
        val cell = minOf(36f * scale, fit)
        return if (cell >= 24f * scale) cell else null
    }

    /** Room for the street name in the turn card: the card without the arrow, the gap and the paddings. */
    fun turnStreetWidthDp(m: NavMetrics): Float = m.turnCardWidthDp - TURN_CARD_FIXED_DP * m.scale

    /**
     * Lines the street name needs in the turn card: 2 when [text] is wider than the room left beside the signs
     * ([signsDp] wide), else 1. Bold text, so the safe character width.
     */
    fun streetLines(text: String, m: NavMetrics, signsDp: Float = 0f): Int =
        if (text.length * m.turnStreetTextDp * CHAR_EM_BOLD > turnStreetWidthDp(m) - signsDp) 2 else 1

    /** Width of a character of a bold text in em. */
    const val CHAR_EM_BOLD = 0.58f

    /**
     * Where the car sits on the screen while the camera follows it, in dp from the top: in the middle of the map
     * padding ([mapPadding]), on the wide screen between [CAR_TOP_FRACTION_WIDE] of the height and the bar at
     * [barTopDp].
     */
    fun carCentreYDp(mode: LayoutMode, screen: ScreenDp, barTopDp: Float): Float = when (mode) {
        LayoutMode.WIDE_LANDSCAPE -> (screen.heightDp * CAR_TOP_FRACTION_WIDE + barTopDp) / 2f
        LayoutMode.PORTRAIT -> screen.heightDp * (CAR_TOP_FRACTION_PORTRAIT + (1f - CAR_TOP_FRACTION_PORTRAIT) / 2f)
    }

    /** Half the height of the car arrow on the map with its halo, in dp. */
    const val CAR_HALF_DP = 34f

    /** True when the distance line and the street line fit into the turn card height. */
    fun turnCardTextFits(m: NavMetrics): Boolean =
        lineHeightDp(m.turnDistanceTextDp) + lineHeightDp(m.turnStreetTextDp) + 2 * turnCardPaddingDp(m) <= m.turnCardHeightDp

    private fun column(count: Int, buttonDp: Float, gapDp: Float): Float =
        if (count <= 0) 0f else count * buttonDp + (count - 1) * gapDp

    private fun column(count: Int, m: NavMetrics): Float = column(count, m.buttonDp, m.gapDp)

    /** How many buttons of a column fit into [roomDp] (at most [want]). */
    fun buttonsThatFit(roomDp: Float, want: Int, m: NavMetrics): Int = buttonsThatFit(roomDp, want, m.buttonDp, m.gapDp)

    private fun buttonsThatFit(roomDp: Float, want: Int, buttonDp: Float, gapDp: Float): Int {
        var n = want
        while (n > 0 && column(n, buttonDp, gapDp) > roomDp) n--
        return n
    }

    /** The gap between the two groups of the button column is this many gaps between buttons. */
    const val COLUMN_GROUP_GAPS = 1.5f

    /** Gap between the two groups of the button column (settings / player / minimise and the map controls). */
    fun columnGroupGapDp(m: NavMetrics): Float = COLUMN_GROUP_GAPS * m.gapDp

    /** How many buttons of each group of the button column are shown. */
    data class ColumnFit(val buttons: Int, val mapControls: Int)

    /**
     * Splits [roomDp] of height between the two groups of the button column. Settings, player and minimise come first
     * (they have no other place while the column holds them). The map controls get what is left; without room for all
     * three, zoom out goes first, then zoom in, recenter last ([mapButtons]).
     */
    fun columnFit(roomDp: Float, m: NavMetrics): ColumnFit = columnFit(roomDp, m.buttonDp, m.gapDp)

    private fun columnFit(roomDp: Float, buttonDp: Float, gapDp: Float): ColumnFit {
        val buttons = buttonsThatFit(roomDp, 3, buttonDp, gapDp)
        if (buttons < 3) return ColumnFit(buttons, 0)
        val rest = roomDp - column(3, buttonDp, gapDp) - COLUMN_GROUP_GAPS * gapDp
        return ColumnFit(3, buttonsThatFit(rest, 3, buttonDp, gapDp))
    }

    /** Smallest gap between the buttons of a squeezed column and smallest distance of the column to the safe area. */
    const val COLUMN_MIN_GAP_DP = 4f

    /** The button column of the wide layout: where it starts, how big its buttons are and how many there are. */
    data class ColumnPlan(val topDp: Float, val buttonDp: Float, val gapDp: Float, val fit: ColumnFit) {
        val groupGapDp: Float get() = COLUMN_GROUP_GAPS * gapDp
    }

    /**
     * Fits the six buttons of the column at the right edge into the height of the wide screen, the same on the idle
     * map and while navigating (nothing else is in that column). With room: buttons of [NavMetrics.buttonDp] from the
     * top edge. On a lower screen first the gaps shrink (to [COLUMN_MIN_GAP_DP]), then the buttons (never below
     * [MAP_MIN_TOUCH_DP]), then the column moves closer to the top and bottom of the safe area; only when six buttons
     * of 48 dp still do not fit, buttons are dropped ([columnFit]).
     */
    fun columnPlan(screen: ScreenDp, m: NavMetrics): ColumnPlan {
        val safeTop = screen.insetTopDp
        val safeBottom = screen.heightDp - screen.insetBottomDp
        // Six buttons, four gaps inside the groups and the gap between the groups
        val gaps = 4f + COLUMN_GROUP_GAPS
        fun height(buttonDp: Float, gapDp: Float) = 6 * buttonDp + gaps * gapDp
        val room = safeBottom - safeTop - 2 * m.edgeDp
        val top = safeTop + m.edgeDp
        if (height(m.buttonDp, m.gapDp) <= room) return ColumnPlan(top, m.buttonDp, m.gapDp, ColumnFit(3, 3))
        val minGap = minOf(m.gapDp, COLUMN_MIN_GAP_DP)
        if (height(m.buttonDp, minGap) <= room) {
            return ColumnPlan(top, m.buttonDp, (room - 6 * m.buttonDp) / gaps, ColumnFit(3, 3))
        }
        if (height(MAP_MIN_TOUCH_DP, minGap) <= room) {
            return ColumnPlan(top, (room - gaps * minGap) / 6f, minGap, ColumnFit(3, 3))
        }
        // Buttons of 48 dp from here on: closer to the edges first, then fewer of them
        val margin = minOf(m.edgeDp, COLUMN_MIN_GAP_DP)
        val tightRoom = safeBottom - safeTop - 2 * margin
        return ColumnPlan(safeTop + margin, MAP_MIN_TOUCH_DP, minGap, columnFit(tightRoom, MAP_MIN_TOUCH_DP, minGap))
    }

    /**
     * The places of the navigation overlay. The turn card, the speed and the bar at the bottom always stay. The rest
     * gets a place only when it overlaps nothing: the second line of the street name goes first, then the "then" row
     * of the turn card; the notice pill moves from under the turn card to the top beside it (wide) before it is
     * hidden, so a warning stays on the screen; the song title and the road pill are hidden without room.
     *
     * Wide (as on the driving screen of Waze): the black turn card at the top left with the "then" row inside it,
     * the notice pill under it, one bar along the bottom from the left edge to the button column (menu button, the
     * trip values, the song title in its right part), the speed bubble with the limit sign directly above the bar at
     * the left, the name of the current road in a pill under the car, and the button column at the right edge over
     * the full height, exactly as on the idle map. Portrait: the turn card across the top, the bar across the bottom,
     * the speed, the song pill and the button column on the row above it.
     */
    fun navSlots(mode: LayoutMode, screen: ScreenDp, wants: NavWants, m: NavMetrics = metrics(mode, screen)): NavSlots {
        val wide = mode == LayoutMode.WIDE_LANDSCAPE
        val l = screen.insetLeftDp + m.edgeDp
        val t = screen.insetTopDp + m.edgeDp
        val r = screen.widthDp - screen.insetRightDp - m.edgeDp
        val b = screen.heightDp - screen.insetBottomDp - m.edgeDp
        val small = m.gapDp * 0.75f

        // The button column at the right edge, the same for every [wants] (it never moves while driving). Wide: over
        // the full height, exactly as on the idle map. Portrait: see below.
        val plan = if (wide) columnPlan(screen, m) else null
        val columnButton = plan?.buttonDp ?: m.buttonDp
        val columnGap = plan?.gapDp ?: m.gapDp
        val columnLeft = r - columnButton
        val wideColumn = plan != null && plan.fit.buttons + plan.fit.mapControls > 0

        // The bar at the bottom: wide from the left edge to the button column, portrait across the screen
        val eta = RectDp(l, b - m.etaHeightDp, if (wideColumn) columnLeft - m.gapDp else r, b)
        // The speed sits directly above the bar at the left
        val speedBottom = eta.top - m.gapDp
        val speed = RectDp(l, speedBottom - m.speedBubbleDp, l + m.speedClusterDp, speedBottom)
        // Portrait: the column ends above the bar
        val columnEnd = eta.top - m.gapDp

        // The turn card grows downwards with the second line of the street name and the "then" row, as far as the
        // speed leaves room: the second line goes first, then the row
        val columnLimit = speed.top - m.gapDp
        val cardRight = if (wide) l + m.turnCardWidthDp else r
        var lines = wants.streetLines.coerceIn(1, 2)
        var thenIn = wants.then
        // Drop order when the column is too short: second street line, then the "then" row, the lane row last
        var lanesIn = wants.lanes
        if (t + turnCardHeightDp(m, lines, thenIn, lanesIn) > columnLimit) lines = 1
        if (t + turnCardHeightDp(m, lines, thenIn, lanesIn) > columnLimit) thenIn = false
        if (t + turnCardHeightDp(m, lines, thenIn, lanesIn) > columnLimit) lanesIn = false
        val turnCard = RectDp(l, t, cardRight, t + turnCardHeightDp(m, lines, thenIn, lanesIn))
        val then = if (thenIn) RectDp(l, turnCard.bottom - m.thenHeightDp, cardRight, turnCard.bottom) else null
        val laneBottom = if (thenIn) turnCard.bottom - m.thenHeightDp else turnCard.bottom
        val laneRow = if (lanesIn) RectDp(l, laneBottom - laneRowHeightDp(m), cardRight, laneBottom) else null

        // The notice pill under the turn card
        var notice: RectDp? = null
        val noticeRight = if (wide) turnCard.right else minOf(turnCard.right, l + TURN_CARD_MAX_DP * m.scale)
        if (wants.notice) {
            val top = turnCard.bottom + small
            val rect = RectDp(l, top, noticeRight, top + m.pillHeightDp)
            if (rect.bottom <= columnLimit && rect.width >= m.pillMinWidthDp) {
                notice = rect
            } else if (wide) {
                // No room between the turn card and the speed (large interface size, low screen): the pill goes to
                // the top beside the turn card, so a warning is never lost
                val from = turnCard.right + m.gapDp
                val width = minOf(m.turnCardWidthDp, columnLeft - m.gapDp - from)
                if (width >= m.pillMinWidthDp) notice = RectDp(from, t, from + width, t + m.pillHeightDp)
            }
        }

        val buttons: RectDp
        val mapControls: RectDp
        val fit: ColumnFit
        if (plan != null) {
            fit = plan.fit
            buttons = RectDp(columnLeft, plan.topDp, r, plan.topDp + column(fit.buttons, columnButton, columnGap))
            val top = plan.topDp + column(3, columnButton, columnGap) + plan.groupGapDp
            mapControls = RectDp(columnLeft, top, r, top + column(fit.mapControls, columnButton, columnGap))
        } else {
            // Portrait: the turn card fills the top, so the column stands on the row above the bar; it starts under
            // the turn card, or under the pill below it when that reaches that far right.
            val pillsBottom = turnCard.bottom + small + m.pillHeightDp
            val columnTop = (if (noticeRight + m.gapDp > columnLeft) pillsBottom else turnCard.bottom) + m.gapDp
            fit = columnFit(columnEnd - columnTop, m)
            val controlsTop = columnEnd - column(fit.mapControls, m)
            mapControls = RectDp(columnLeft, controlsTop, r, columnEnd)
            val buttonsBottom = if (fit.mapControls > 0) controlsTop - columnGroupGapDp(m) else columnEnd
            buttons = RectDp(columnLeft, buttonsBottom - column(fit.buttons, m), r, buttonsBottom)
        }
        val hasColumn = fit.buttons + fit.mapControls > 0

        // The song title: all the room the trip elements leave (half of the screen width only without a trip, see
        // SongInformerWidth). Wide: the right part of the bar up to its end (the trip values
        // go into two lines beside it when they need to, see fitEta); narrower only when the menu button and the
        // values would not fit otherwise. Portrait: a pill in the row above the bar between the speed and the button
        // column. Hidden without room.
        var informer: RectDp? = null
        if (wants.informer) {
            if (wide) {
                // The widest it can be: all of the bar but the room the menu button and the trip values need (stacked)
                val width = SongInformerWidth.compute(true, screen.widthDp, eta.width - etaStackedWidthDp(m), minDp = m.informerMinWidthDp)
                if (width > 0f) {
                    val centreY = (eta.top + eta.bottom) / 2f
                    informer = RectDp(eta.right - width, centreY - m.informerHeightDp / 2f, eta.right, centreY + m.informerHeightDp / 2f)
                }
            } else {
                val from = speed.right + m.gapDp
                val to = (if (hasColumn) columnLeft - m.gapDp else r)
                val width = SongInformerWidth.compute(true, screen.widthDp, to - from, minDp = m.informerMinWidthDp)
                if (width > 0f) {
                    val centreY = columnEnd - m.buttonDp / 2f
                    val x = from + (to - from - width) / 2f
                    val rect = RectDp(x, centreY - m.informerHeightDp / 2f, x + width, centreY + m.informerHeightDp / 2f)
                    val column = listOfNotNull(turnCard, notice)
                    if (column.none { it.inflate(m.gapDp).intersects(rect) }) informer = rect
                }
            }
        }

        // The name of the current road: a pill under the car, in the middle of the width (wide only). Hidden when it
        // would touch the bar or anything else
        var roadPill: RectDp? = null
        if (wants.roadName && wide) {
            val top = carCentreYDp(mode, screen, eta.top) + CAR_HALF_DP
            val width = m.roadPillMaxWidthDp
            val x = screen.widthDp / 2f - width / 2f
            val rect = RectDp(x, top, x + width, top + m.roadPillHeightDp)
            val others = listOfNotNull(turnCard, notice, speed, eta) + listOf(buttons, mapControls)
            if (others.none { it.inflate(small).intersects(rect) }) roadPill = rect
        }

        // The menu: a panel that grows from the bar upwards, right of the turn card and left of the button column
        // (wide), or a sheet at the bottom that covers the column like the bar (portrait); the turn card, the speed
        // and the bar stay visible on the wide screen
        val panel = if (wide) {
            val left = turnCard.right + m.gapDp
            val end = if (hasColumn) columnLeft - m.gapDp else r
            RectDp(left, t, maxOf(left, minOf(left + m.panelWidthDp, end)), maxOf(t, eta.top - m.gapDp))
        } else {
            RectDp(l, maxOf(turnCard.bottom + m.gapDp, b - 6f * m.panelTileDp), r, b)
        }

        return NavSlots(
            turnCard = turnCard, thenRow = then, noticePill = notice, speed = speed, eta = eta, informer = informer,
            buttons = buttons, buttonCount = fit.buttons, mapControls = mapControls,
            mapControlCount = fit.mapControls, panel = panel, buttonDp = columnButton, columnGapDp = columnGap,
            streetLines = lines, roadPill = roadPill, laneRow = laneRow,
        )
    }

    /** Share of the screen (0..1) that the permanent elements of [slots] leave to the map. */
    fun mapFreeFraction(slots: NavSlots, screen: ScreenDp): Float {
        val total = screen.widthDp * screen.heightDp
        if (total <= 0f) return 0f
        return 1f - slots.permanent().sumOf { it.area.toDouble() }.toFloat() / total
    }

    /** Width of the start dialog at scale 1.0 on the wide screen (it grows with a bigger scale). */
    const val START_DIALOG_WIDTH_DP = 640f

    /**
     * Widest the start dialog may be: the screen minus a button column at both sides, at most 640 dp times the scale
     * (portrait 560 dp).
     */
    fun startDialogMaxWidthDp(mode: LayoutMode, screen: ScreenDp, m: NavMetrics = metrics(mode, screen)): Float {
        val side = maxOf(screen.insetLeftDp, screen.insetRightDp) + m.edgeDp + m.buttonDp + 2 * m.gapDp
        return if (mode == LayoutMode.WIDE_LANDSCAPE) minOf(START_DIALOG_WIDTH_DP * maxOf(1f, m.scale), screen.widthDp - 2 * side)
        else minOf(560f, screen.widthDp - 48f)
    }

    /**
     * The places of the idle map: the search field at the top left, a column of three round buttons at the top right
     * with the recenter and zoom buttons below it (the same column as while navigating), the informer pill at the
     * bottom left.
     */
    fun idleSlots(mode: LayoutMode, screen: ScreenDp, wants: IdleWants, m: NavMetrics = metrics(mode, screen)): IdleSlots {
        val wide = mode == LayoutMode.WIDE_LANDSCAPE
        val l = screen.insetLeftDp + m.edgeDp
        val t = screen.insetTopDp + m.edgeDp
        val r = screen.widthDp - screen.insetRightDp - m.edgeDp
        val b = screen.heightDp - screen.insetBottomDp - m.edgeDp
        val search = RectDp(l, t, l + m.searchWidthDp, t + m.buttonDp)
        val three = column(3, m)
        val buttons: RectDp
        val controls: RectDp
        val controlCount: Int
        val plan = if (wide) columnPlan(screen, m) else null
        if (plan != null) {
            // The same column as while navigating ([navSlots])
            val left = r - plan.buttonDp
            buttons = RectDp(left, plan.topDp, r, plan.topDp + column(plan.fit.buttons, plan.buttonDp, plan.gapDp))
            val top = plan.topDp + column(3, plan.buttonDp, plan.gapDp) + plan.groupGapDp
            controlCount = plan.fit.mapControls
            controls = RectDp(left, top, r, top + column(controlCount, plan.buttonDp, plan.gapDp))
        } else {
            val room = if (wants.bannerAtTop) b - t - three - m.gapDp else b - (t + three + 2 * m.gapDp)
            controlCount = buttonsThatFit(room, 3, m)
            controls = RectDp(r - m.buttonDp, b - column(controlCount, m), r, b)
            buttons = if (wants.bannerAtTop) {
                RectDp(r - m.buttonDp, controls.top - m.gapDp - three, r, controls.top - m.gapDp)
            } else {
                RectDp(r - m.buttonDp, t, r, t + three)
            }
        }
        val dialogWidth = startDialogMaxWidthDp(mode, screen, m)
        val dialogLeft = (screen.widthDp - dialogWidth) / 2f
        var informer: RectDp? = null
        if (wants.informer) {
            val to = controls.left - m.gapDp
            val width = SongInformerWidth.compute(false, screen.widthDp, availableIdleDp = to - l, minDp = m.informerMinWidthDp)
            val rect = RectDp(l, b - m.informerHeightDp, l + width, b)
            // With the start dialog up the pill only stays when it ends left of the dialog
            val clear = !wants.startDialog || rect.right + m.gapDp <= dialogLeft
            if (width > 0f && clear) informer = rect
        }
        return IdleSlots(
            search, buttons, controls, controlCount, informer, dialogLeft, dialogLeft + dialogWidth,
            buttonDp = plan?.buttonDp ?: m.buttonDp, columnGapDp = plan?.gapDp ?: m.gapDp,
        )
    }

    /** Widest a banner at the top centre of the idle map may be (picking, routing, arrival, error). */
    fun bannerMaxWidthDp(mode: LayoutMode, screen: ScreenDp, m: NavMetrics = metrics(mode, screen)): Float =
        if (mode == LayoutMode.WIDE_LANDSCAPE) minOf(600f * m.scale, startDialogMaxWidthDp(mode, screen, m))
        else screen.widthDp - screen.insetLeftDp - screen.insetRightDp - 2 * m.edgeDp

    /**
     * The one line under the turn card. At a charging stop the EV line wins (it has the Continue action). A replan
     * notice shows while no road event is within 5 km. Else the nearer of the road event and the next charging stop.
     * The other line stays reachable in the menu behind the ETA bar.
     */
    fun noticeKind(
        roadEventMeters: Double?,
        evAtStop: Boolean,
        evHasNextStop: Boolean,
        evNextStopMeters: Double?,
        evReplanNotice: Boolean,
    ): NoticeKind? = when {
        evAtStop -> NoticeKind.EV_AT_STOP
        evReplanNotice && (roadEventMeters == null || roadEventMeters > 5_000.0) -> NoticeKind.EV_REPLAN
        roadEventMeters != null && evHasNextStop ->
            if (evNextStopMeters != null && evNextStopMeters < roadEventMeters) NoticeKind.EV_NEXT_STOP
            else NoticeKind.ROAD_EVENT
        roadEventMeters != null -> NoticeKind.ROAD_EVENT
        evHasNextStop -> NoticeKind.EV_NEXT_STOP
        else -> null
    }

    /**
     * Shows every notice once. The card of a tapped marker names its event itself, so the pill goes while the card
     * is open for the event the pill is about ([cardOnNoticeEvent]); the card then takes the pill's place
     * ([eventCard] on slots without the pill). A pill about something else (EV trip, or a card of another event)
     * stays. The menu drops its line of the next road event while the map already shows that event beside it
     * ([eventOnMap]: the pill has a place, or the card stands in for it, and the menu does not cover it); with the
     * menu closed the pill is as before.
     */
    fun noticeShow(kind: NoticeKind?, cardOnNoticeEvent: Boolean, menuOpen: Boolean, eventOnMap: Boolean = true): NoticeShow {
        val roadEvent = kind == NoticeKind.ROAD_EVENT
        return NoticeShow(
            pill = kind != null && !(roadEvent && cardOnNoticeEvent),
            menuEventLine = menuOpen && !(roadEvent && eventOnMap),
        )
    }

    /** Font sizes of the ETA values and how many of them are shown (the first, big one and the last always stay). */
    data class InfoBarFit(val sizesSp: List<Int>, val visible: List<Int>)

    /** Width of a character in em: a safe value for mixed text, and the closer one for the digits of the ETA bar. */
    const val CHAR_EM = 0.62f
    const val CHAR_EM_ETA = 0.56f

    /** Rough width of [text] in dp at [sp] (digits and letters of a medium weight font are about 0.62 em wide). */
    fun estimateWidthDp(text: String, sp: Int, charEm: Float = CHAR_EM): Float = text.length * sp * charEm

    /**
     * Fits the ETA [texts] (arrival or time, the other one, distance) into [availableDp]: first all sizes shrink
     * towards [minSp], then the middle values are dropped, so the last value is never cut off. [gapDp] is the
     * space around each divider (2 dp wide).
     */
    fun fitInfoBar(
        texts: List<String>,
        availableDp: Float,
        primarySp: Int,
        secondarySp: Int,
        gapDp: Float,
        minSp: Int = MIN_TEXT_SP,
        charEm: Float = CHAR_EM,
    ): InfoBarFit {
        fun widthOf(indices: List<Int>, p: Int, s: Int): Float =
            indices.sumOf { i -> estimateWidthDp(texts[i], if (i == 0) p else s, charEm).toDouble() }.toFloat() +
                (indices.size - 1).coerceAtLeast(0) * (2f + 2f * gapDp)
        val pMin = minOf(minSp, primarySp)
        val sMin = minOf(minSp, secondarySp)
        var keep = texts.indices.toList()
        while (true) {
            var p = primarySp
            var s = secondarySp
            while (true) {
                if (widthOf(keep, p, s) <= availableDp) return InfoBarFit(keep.map { if (it == 0) p else s }, keep)
                if (p <= pMin && s <= sMin) break
                p = maxOf(pMin, p - 1)
                s = maxOf(sMin, s - 1)
            }
            if (keep.size <= 2) return InfoBarFit(keep.map { if (it == 0) pMin else sMin }, keep)
            keep = keep.filterIndexed { n, _ -> n != 1 }
        }
    }

    /** How the ETA bar shows its three values. */
    data class EtaFit(
        /** True: the big value at the left and the two others in two lines beside it. False: all in one line. */
        val stacked: Boolean,
        val primarySp: Int,
        val secondarySp: Int,
    )

    /**
     * Fits the three ETA [texts] (the big one first) into [availableDp]. One line when all three fit at their size or
     * a little smaller (down to 90 %). Else the two secondary values go into two lines beside the big one, so none of
     * them is dropped; they shrink towards [minSp] only when even that is too wide.
     */
    fun fitEta(
        texts: List<String>,
        availableDp: Float,
        primarySp: Int,
        secondarySp: Int,
        gapDp: Float,
        minSp: Int = MAP_MIN_TEXT_SP,
        charEm: Float = CHAR_EM_ETA,
    ): EtaFit {
        val divider = 2f + 2f * gapDp
        fun line(p: Int, s: Int): Float =
            texts.withIndex().sumOf { (i, t) -> estimateWidthDp(t, if (i == 0) p else s, charEm).toDouble() }.toFloat() +
                (texts.size - 1).coerceAtLeast(0) * divider
        fun stack(p: Int, s: Int): Float =
            estimateWidthDp(texts.first(), p, charEm) + divider +
                (texts.drop(1).maxOfOrNull { estimateWidthDp(it, s, charEm) } ?: 0f)
        val pLine = maxOf(minOf(minSp, primarySp), Math.round(primarySp * 0.9f))
        val sLine = maxOf(minOf(minSp, secondarySp), Math.round(secondarySp * 0.9f))
        var p = primarySp
        var s = secondarySp
        while (true) {
            if (line(p, s) <= availableDp) return EtaFit(false, p, s)
            if (p <= pLine && s <= sLine) break
            p = maxOf(pLine, p - 1)
            s = maxOf(sLine, s - 1)
        }
        val pMin = minOf(minSp, primarySp)
        val sMin = minOf(minSp, secondarySp)
        p = primarySp
        s = secondarySp
        while (stack(p, s) > availableDp && (p > pMin || s > sMin)) {
            p = maxOf(pMin, p - 1)
            s = maxOf(sMin, s - 1)
        }
        return EtaFit(true, p, s)
    }

    /** The "Display" line of Settings > About: the real values of the screen the app runs on. */
    fun displayLine(widthPx: Int, heightPx: Int, densityDpi: Int, fontScale: Float): String {
        val d = if (densityDpi > 0) densityDpi / 160f else 1f
        return String.format(
            java.util.Locale.US, "%d x %d px, %d dpi, %d x %d dp, font scale %.2f",
            widthPx, heightPx, densityDpi, Math.round(widthPx / d), Math.round(heightPx / d), fontScale,
        )
    }

    /** The layout is chosen by the aspect ratio of the screen. */
    fun layoutMode(widthDp: Float, heightDp: Float): LayoutMode =
        if (heightDp > 0f && widthDp / heightDp >= WIDE_ASPECT) LayoutMode.WIDE_LANDSCAPE else LayoutMode.PORTRAIT

    /** Columns of the settings screen: two columns of cards on the wide car screen, one column otherwise. */
    fun settingsColumns(mode: LayoutMode): Int = if (mode == LayoutMode.WIDE_LANDSCAPE) 2 else 1

    /** The buttons at the right edge of the map. */
    enum class MapButton { RECENTER, ZOOM_IN, ZOOM_OUT }

    /**
     * Fixed order from top to bottom: recenter (only when shown), zoom in, zoom out. They share one column, so they
     * never overlap, and they always show, on the idle map and while navigating. With room for fewer than all: while
     * [navigating] zoom out goes first, then zoom in, the recenter button last (the automatic zoom and the pinch do
     * the rest); on the idle map the zoom pair stays.
     */
    fun mapButtons(showRecenter: Boolean, maxCount: Int = 3, navigating: Boolean = true): List<MapButton> {
        val all = if (showRecenter) listOf(MapButton.RECENTER, MapButton.ZOOM_IN, MapButton.ZOOM_OUT)
        else listOf(MapButton.ZOOM_IN, MapButton.ZOOM_OUT)
        val max = maxCount.coerceAtLeast(0)
        if (all.size <= max) return all
        return (if (navigating) all else all.filter { it != MapButton.RECENTER }).take(max)
    }

    /**
     * Padding of the map while navigating: the car sits in the middle of what the padding leaves, in the middle of
     * the width. Wide: between [CAR_TOP_FRACTION_WIDE] of the height and the bar at the bottom ([bottomPx] is the
     * height of the bar with its margin), so it is in the lower third and never under the bar. Portrait: in the lower
     * part. Without navigation no padding.
     */
    fun mapPadding(mode: LayoutMode, widthPx: Int, heightPx: Int, navigating: Boolean, bottomPx: Int = 0): MapPaddingPx {
        if (!navigating || widthPx <= 0 || heightPx <= 0) return MapPaddingPx(0, 0, 0, 0)
        return when (mode) {
            LayoutMode.WIDE_LANDSCAPE -> {
                val top = (heightPx * CAR_TOP_FRACTION_WIDE).toInt()
                MapPaddingPx(0, top, 0, bottomPx.coerceIn(0, (heightPx - top) / 2))
            }
            LayoutMode.PORTRAIT -> MapPaddingPx(0, (heightPx * CAR_TOP_FRACTION_PORTRAIT).toInt(), 0, 0)
        }
    }
}
