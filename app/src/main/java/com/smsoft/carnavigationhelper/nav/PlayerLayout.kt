package com.smsoft.carnavigationhelper.nav

/**
 * Every size of the player screen. Text in sp, the rest in dp. Nothing is below a touch target of
 * [PlayerLayout.MIN_TOUCH_DP] or a text size of [PlayerLayout.MIN_TEXT_SP], whatever the scale.
 */
data class PlayerMetrics(
    /** The screen scale times the setting "Interface size", never more than what fits the height. */
    val scale: Float,
    val playDp: Float,
    val skipDp: Float,
    val playIconDp: Float,
    val skipIconDp: Float,
    val buttonGapDp: Float,
    /** The smaller buttons beside the three big ones (shuffle). */
    val secondaryDp: Float,
    val secondaryIconDp: Float,
    /** Height of one playlist row and size of its dislike button. */
    val rowDp: Float,
    val coverDp: Float,
    /** The line with Back and the screen title. */
    val headerDp: Float,
    /** Touch height of the progress bar. */
    val sliderDp: Float,
    val gapDp: Float,
    val edgeDp: Float,
    val radiusDp: Float,
    /** Screen title and the song line. */
    val titleSp: Float,
    /** Playlist rows. */
    val textSp: Float,
    /** Times, durations, codec line. */
    val smallSp: Float,
)

/**
 * Pure layout decisions of the player screen (unit-tested). The sizes at scale 1.0 are for the 448 dp high car screen
 * seen from the driver's seat: a 92 dp play button between 72 dp previous / next buttons, 56 dp playlist rows.
 */
object PlayerLayout {
    const val PLAY_DP = 92f
    const val SKIP_DP = 72f
    const val PLAY_ICON_DP = 48f
    const val SKIP_ICON_DP = 40f
    const val BUTTON_GAP_DP = 28f
    const val SECONDARY_DP = 56f
    const val SECONDARY_ICON_DP = 28f
    const val ROW_DP = 56f
    const val COVER_WIDE_DP = 96f
    const val COVER_PORTRAIT_DP = 72f
    const val HEADER_DP = 56f
    const val SLIDER_DP = 48f
    const val GAP_DP = 12f
    const val EDGE_DP = 12f
    const val RADIUS_DP = 20f
    const val TITLE_SP = 26f
    const val TEXT_SP = 20f
    const val SMALL_SP = 18f

    const val MIN_TOUCH_DP = 56f
    const val MIN_SLIDER_DP = 48f
    const val MIN_TEXT_SP = 18f

    /** The rows of the playlist stop growing here, so a large interface size still leaves room for the song names. */
    const val MAX_ROW_TEXT_SP = 24f
    const val MAX_ROW_SMALL_SP = 22f

    /** What gives way first when the height is short: the cover and the gaps shrink to these before the buttons do. */
    const val MIN_COVER_DP = 56f
    const val MIN_GAP_DP = 6f
    const val MIN_BUTTON_GAP_DP = 12f

    /** The playlist takes this share of the width on the wide screen. */
    const val PLAYLIST_FRACTION = 0.45f

    /** Space at the left of the song block and the buttons on the wide screen, and at both sides in portrait. */
    const val SIDE_WIDE_DP = 24f
    const val SIDE_PORTRAIT_DP = 16f

    /** Rows of the playlist that stay visible under the controls in the stacked (portrait) layout. */
    const val PORTRAIT_MIN_ROWS = 2

    private const val SCALE_STEP = 0.01f

    /** The sizes at [scale], with the floors for touch targets and text applied. */
    fun metricsAt(mode: LayoutMode, scale: Float): PlayerMetrics {
        val cover = if (mode == LayoutMode.WIDE_LANDSCAPE) COVER_WIDE_DP else COVER_PORTRAIT_DP
        return PlayerMetrics(
            scale = scale,
            playDp = (PLAY_DP * scale).coerceAtLeast(MIN_TOUCH_DP),
            skipDp = (SKIP_DP * scale).coerceAtLeast(MIN_TOUCH_DP),
            playIconDp = PLAY_ICON_DP * scale,
            skipIconDp = SKIP_ICON_DP * scale,
            buttonGapDp = BUTTON_GAP_DP * scale,
            secondaryDp = (SECONDARY_DP * scale).coerceAtLeast(MIN_TOUCH_DP),
            secondaryIconDp = (SECONDARY_ICON_DP * scale).coerceAtLeast(SECONDARY_ICON_DP),
            rowDp = (ROW_DP * scale).coerceAtLeast(MIN_TOUCH_DP),
            coverDp = cover * scale,
            headerDp = (HEADER_DP * scale).coerceAtLeast(MIN_TOUCH_DP),
            sliderDp = (SLIDER_DP * scale).coerceAtLeast(MIN_SLIDER_DP),
            gapDp = GAP_DP * scale,
            edgeDp = EDGE_DP,
            radiusDp = RADIUS_DP * scale,
            titleSp = (TITLE_SP * scale).coerceAtLeast(MIN_TEXT_SP),
            textSp = (TEXT_SP * scale).coerceIn(MIN_TEXT_SP, MAX_ROW_TEXT_SP),
            smallSp = (SMALL_SP * scale).coerceIn(MIN_TEXT_SP, MAX_ROW_SMALL_SP),
        )
    }

    /**
     * Height the parts that never scroll need: the header, the song block, the progress bar and the buttons one above
     * the other with gaps between them; in the stacked layout also [PORTRAIT_MIN_ROWS] rows of the playlist.
     */
    fun fixedHeightDp(mode: LayoutMode, m: PlayerMetrics): Float {
        val block = m.headerDp + m.coverDp + m.sliderDp + m.playDp + 3 * m.gapDp + 2 * m.edgeDp
        return if (mode == LayoutMode.WIDE_LANDSCAPE) block else block + PORTRAIT_MIN_ROWS * m.rowDp + m.gapDp
    }

    /** Width the song block, the progress bar and the buttons have: beside the playlist on the wide screen. */
    fun paneWidthDp(mode: LayoutMode, widthDp: Float): Float =
        if (mode == LayoutMode.WIDE_LANDSCAPE) widthDp * (1f - PLAYLIST_FRACTION) - SIDE_WIDE_DP - GAP_DP
        else widthDp - 2 * SIDE_PORTRAIT_DP

    /**
     * Width of the row of buttons: previous, play and next in the middle, and room for one smaller button at each
     * side of them (shuffle sits at the left; the same room stays free at the right, so the three stay centred).
     */
    fun controlsWidthDp(m: PlayerMetrics): Float =
        2 * m.skipDp + m.playDp + 2 * m.buttonGapDp + 2 * (m.secondaryDp + MIN_BUTTON_GAP_DP)

    /**
     * [m] made to fit [widthDp] x [heightDp] without touching the buttons, as far as that goes: the cover shrinks
     * first, then the gaps (down to [MIN_COVER_DP], [MIN_GAP_DP], [MIN_BUTTON_GAP_DP]) and the smaller buttons
     * (down to [MIN_TOUCH_DP]).
     */
    private fun squeezed(mode: LayoutMode, m: PlayerMetrics, widthDp: Float, heightDp: Float): PlayerMetrics {
        var r = m
        val tooHigh = fixedHeightDp(mode, r) - heightDp
        if (tooHigh > 0f) r = r.copy(coverDp = (r.coverDp - tooHigh).coerceAtLeast(minOf(MIN_COVER_DP, r.coverDp)))
        val stillTooHigh = fixedHeightDp(mode, r) - heightDp
        if (stillTooHigh > 0f) r = r.copy(gapDp = (r.gapDp - stillTooHigh / 3f).coerceAtLeast(minOf(MIN_GAP_DP, r.gapDp)))
        val tooWide = controlsWidthDp(r) - paneWidthDp(mode, widthDp)
        if (tooWide > 0f) {
            r = r.copy(buttonGapDp = (r.buttonGapDp - tooWide / 2f).coerceAtLeast(minOf(MIN_BUTTON_GAP_DP, r.buttonGapDp)))
        }
        val stillTooWide = controlsWidthDp(r) - paneWidthDp(mode, widthDp)
        if (stillTooWide > 0f) r = r.copy(secondaryDp = (r.secondaryDp - stillTooWide / 2f).coerceAtLeast(MIN_TOUCH_DP))
        return r
    }

    private fun fits(mode: LayoutMode, m: PlayerMetrics, widthDp: Float, heightDp: Float): Boolean =
        fixedHeightDp(mode, m) <= heightDp + 0.01f && controlsWidthDp(m) <= paneWidthDp(mode, widthDp) + 0.01f

    /**
     * The sizes for a window whose safe area (inside the system bars) is [widthDp] x [heightDp]: the screen scale of
     * the map overlay ([NavLayout.scale], by the height of the whole window [windowWidthDp] x [windowHeightDp] on the
     * car screen) times the setting "Interface size". When that does not fit the safe area, the cover and the gaps
     * give way first; only then everything shrinks together. So a large interface size on a low screen never pushes
     * the buttons off it, and system bars do not cost button size.
     */
    fun metrics(
        mode: LayoutMode,
        widthDp: Float,
        heightDp: Float,
        interfaceScale: Float,
        windowWidthDp: Float = widthDp,
        windowHeightDp: Float = heightDp,
    ): PlayerMetrics {
        val ui = interfaceScale.coerceIn(NavLayout.INTERFACE_PERCENT_MIN / 100f, NavLayout.INTERFACE_PERCENT_MAX / 100f)
        val size = if (mode == LayoutMode.PORTRAIT) NavLayout.PORTRAIT_SIZE_FACTOR else 1f
        var scale = NavLayout.scale(mode, windowWidthDp, windowHeightDp) * size * ui
        var m = squeezed(mode, metricsAt(mode, scale), widthDp, heightDp)
        while (!fits(mode, m, widthDp, heightDp) && scale > NavLayout.SCALE_FLOOR) {
            scale -= SCALE_STEP
            m = squeezed(mode, metricsAt(mode, scale), widthDp, heightDp)
        }
        return m
    }

    /** Position of the progress bar from 0 to 1; 0 while the length of the song is unknown. */
    fun progress(positionMs: Long, durationMs: Long): Float =
        if (positionMs > 0 && durationMs > 0) (positionMs.toFloat() / durationMs).coerceIn(0f, 1f) else 0f

    /** Where a drag of the progress bar to [fraction] lands in a song of [durationMs]. */
    fun seekPositionMs(fraction: Float, durationMs: Long): Long =
        if (durationMs <= 0) 0L else (fraction.coerceIn(0f, 1f).toDouble() * durationMs).toLong()

    /**
     * Where a tapped song is in the queue of the player: by its id, else by its file (a sync may give the same file
     * a new id). -1 when it is not there. [queue] holds the id and the uri of every queue item, in queue order.
     */
    fun queueIndexOf(queue: List<Pair<String, String?>>, songId: String, songUri: String?): Int {
        val byId = queue.indexOfFirst { it.first == songId }
        if (byId >= 0 || songUri == null) return byId
        return queue.indexOfFirst { it.second == songUri }
    }

    /** What a tap on a playlist row does. */
    enum class RowTap { NOTHING, PLAY, START_SONG }

    /**
     * The song that is loaded already is never started again: it keeps playing, or goes on when it was paused. Any
     * other song of the queue starts from its beginning. A song that is not in the queue can not be started.
     */
    fun rowTap(queueIndex: Int, currentIndex: Int, playing: Boolean): RowTap = when {
        queueIndex < 0 -> RowTap.NOTHING
        queueIndex != currentIndex -> RowTap.START_SONG
        playing -> RowTap.NOTHING
        else -> RowTap.PLAY
    }

    /** "03:45"; a song of an hour or more counts on in minutes ("75:10"). */
    fun time(ms: Long): String {
        val seconds = ms.coerceAtLeast(0) / 1000
        return "%02d:%02d".format(seconds / 60, seconds % 60)
    }
}
