package com.smsoft.carnavigationhelper.nav

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PlayerLayoutTest {
    private val wide = LayoutMode.WIDE_LANDSCAPE
    private val portrait = LayoutMode.PORTRAIT

    private fun assertFloors(m: PlayerMetrics) {
        for (touch in listOf(m.playDp, m.skipDp, m.secondaryDp, m.rowDp, m.headerDp)) assertTrue("touch $touch", touch >= 56f)
        assertTrue(m.sliderDp >= 48f)
        for (text in listOf(m.titleSp, m.textSp, m.smallSp)) assertTrue("text $text", text >= 18f)
    }

    @Test
    fun carScreenAtStandardSizeHasTheBigButtons() {
        // The car box: 910 x 448 dp, here without system bars
        val m = PlayerLayout.metrics(wide, 910f, 448f, 1f)
        assertEquals(1f, m.scale, 0.001f)
        assertEquals(92f, m.playDp, 0.01f)
        assertEquals(72f, m.skipDp, 0.01f)
        assertEquals(48f, m.playIconDp, 0.01f)
        assertEquals(40f, m.skipIconDp, 0.01f)
        assertEquals(56f, m.rowDp, 0.01f)
        assertEquals(20f, m.textSp, 0.01f)
        assertFloors(m)
    }

    @Test
    fun smallestInterfaceSizeKeepsTouchTargetsAndText() {
        val m = PlayerLayout.metrics(wide, 910f, 448f, 0.85f)
        assertEquals(0.85f, m.scale, 0.001f)
        assertEquals(PlayerLayout.COVER_WIDE_DP * 0.85f, m.coverDp, 0.01f)
        assertEquals(78.2f, m.playDp, 0.01f)
        assertEquals(61.2f, m.skipDp, 0.01f)
        assertEquals(56f, m.rowDp, 0.01f)
        assertEquals(18f, m.smallSp, 0.01f)
        assertFloors(m)
    }

    @Test
    fun systemBarsCostTheCoverNotTheButtons() {
        // The emulator: about 323 dp of the 448 dp are left between its bars
        val m = PlayerLayout.metrics(wide, 910f, 323f, 1f, 910f, 448f)
        assertEquals(1f, m.scale, 0.001f)
        assertEquals(92f, m.playDp, 0.01f)
        assertEquals(72f, m.skipDp, 0.01f)
        assertTrue(m.coverDp < PlayerLayout.COVER_WIDE_DP)
        assertTrue(m.coverDp >= PlayerLayout.MIN_COVER_DP)
        assertTrue(PlayerLayout.fixedHeightDp(wide, m) <= 323.01f)
    }

    @Test
    fun largestInterfaceSizeGrowsOnlyAsFarAsTheScreenAllows() {
        val standard = PlayerLayout.metrics(wide, 910f, 448f, 1f)
        val large = PlayerLayout.metrics(wide, 910f, 448f, 1.5f)
        // The width beside the playlist is the limit here: the gaps and the shuffle button give way first
        assertTrue(large.scale > 1.25f)
        assertTrue(large.playDp > 115f)
        assertTrue(large.skipDp > 90f)
        // The rows of the playlist grow only a little, so the song names keep their room
        assertEquals(PlayerLayout.MAX_ROW_TEXT_SP, large.textSp, 0.01f)
        assertTrue(PlayerLayout.fixedHeightDp(wide, large) <= 448.01f)
        // The three buttons stay inside the part beside the playlist: the gaps between them give way
        assertTrue(PlayerLayout.controlsWidthDp(large) <= PlayerLayout.paneWidthDp(wide, 910f) + 0.01f)
        assertTrue(large.buttonGapDp >= PlayerLayout.MIN_BUTTON_GAP_DP)
        // Between system bars the cover and the gaps give way, then everything shrinks together
        val bars = PlayerLayout.metrics(wide, 910f, 323f, 1.5f, 910f, 448f)
        assertTrue(bars.scale < 1.5f)
        assertTrue(bars.scale > standard.scale)
        assertTrue(bars.playDp > standard.playDp)
        assertTrue(PlayerLayout.fixedHeightDp(wide, bars) <= 323.01f)
        assertFloors(bars)
    }

    @Test
    fun everyInterfaceSizeFitsAndKeepsTheFloors() {
        for (percent in 85..150 step 5) {
            for (height in listOf(360f, 390f, 448f, 600f)) {
                val m = PlayerLayout.metrics(wide, 910f, height, percent / 100f)
                assertTrue("$percent % at $height dp", PlayerLayout.fixedHeightDp(wide, m) <= height + 0.01f)
                assertTrue("$percent % at $height dp", PlayerLayout.controlsWidthDp(m) <= PlayerLayout.paneWidthDp(wide, 910f) + 0.01f)
                assertFloors(m)
            }
            val p = PlayerLayout.metrics(portrait, 448f, 910f, percent / 100f)
            assertTrue(PlayerLayout.fixedHeightDp(portrait, p) <= 910.01f)
            assertTrue(PlayerLayout.controlsWidthDp(p) <= PlayerLayout.paneWidthDp(portrait, 448f) + 0.01f)
            assertFloors(p)
        }
    }

    @Test
    fun portraitUsesTheSmallerCoverAndKeepsRowsOfThePlaylist() {
        val m = PlayerLayout.metrics(portrait, 411f, 891f, 1f)
        assertEquals(PlayerLayout.COVER_PORTRAIT_DP * m.scale, m.coverDp, 0.01f)
        assertTrue(PlayerLayout.fixedHeightDp(portrait, m) > PlayerLayout.fixedHeightDp(wide, m))
        assertFloors(m)
    }

    @Test
    fun progressAndSeekPosition() {
        assertEquals(0f, PlayerLayout.progress(0, 0), 0f)
        assertEquals(0f, PlayerLayout.progress(5_000, 0), 0f)
        assertEquals(0.5f, PlayerLayout.progress(60_000, 120_000), 0.0001f)
        assertEquals(1f, PlayerLayout.progress(130_000, 120_000), 0f)
        assertEquals(60_000L, PlayerLayout.seekPositionMs(0.5f, 120_000))
        assertEquals(120_000L, PlayerLayout.seekPositionMs(1.4f, 120_000))
        assertEquals(0L, PlayerLayout.seekPositionMs(-1f, 120_000))
        assertEquals(0L, PlayerLayout.seekPositionMs(0.5f, 0))
    }

    @Test
    fun aTappedSongIsFoundByItsIdThenByItsFile() {
        val queue = listOf("7" to "content://a", "3" to "content://b", "9" to null)
        assertEquals(1, PlayerLayout.queueIndexOf(queue, "3", "content://b"))
        // The id wins over the file
        assertEquals(0, PlayerLayout.queueIndexOf(queue, "7", "content://b"))
        // After a sync the same file has a new id
        assertEquals(1, PlayerLayout.queueIndexOf(queue, "42", "content://b"))
        assertEquals(-1, PlayerLayout.queueIndexOf(queue, "42", "content://zzz"))
        assertEquals(-1, PlayerLayout.queueIndexOf(queue, "42", null))
        assertEquals(2, PlayerLayout.queueIndexOf(queue, "9", null))
        assertEquals(-1, PlayerLayout.queueIndexOf(emptyList(), "9", "content://a"))
    }

    @Test
    fun aTapStartsAnotherSongButNeverRestartsThePlayingOne() {
        assertEquals(PlayerLayout.RowTap.START_SONG, PlayerLayout.rowTap(4, 1, playing = true))
        assertEquals(PlayerLayout.RowTap.START_SONG, PlayerLayout.rowTap(4, 1, playing = false))
        assertEquals(PlayerLayout.RowTap.NOTHING, PlayerLayout.rowTap(1, 1, playing = true))
        assertEquals(PlayerLayout.RowTap.PLAY, PlayerLayout.rowTap(1, 1, playing = false))
        assertEquals(PlayerLayout.RowTap.NOTHING, PlayerLayout.rowTap(-1, 1, playing = false))
    }

    @Test
    fun timeText() {
        assertEquals("00:00", PlayerLayout.time(0))
        assertEquals("00:00", PlayerLayout.time(-5))
        assertEquals("03:45", PlayerLayout.time(225_000))
        assertEquals("75:10", PlayerLayout.time(4_510_999))
    }
}
