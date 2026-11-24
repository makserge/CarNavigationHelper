package com.smsoft.carnavigationhelper.nav

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class NowPlayingLogicTest {
    private val wide = LayoutMode.WIDE_LANDSCAPE
    private val portrait = LayoutMode.PORTRAIT

    @Test
    fun visibleOnlyWithSettingTrackAndMap() {
        assertTrue(NowPlayingLogic.visible(settingOn = true, trackLoaded = true, mapInFront = true))
        assertFalse(NowPlayingLogic.visible(settingOn = false, trackLoaded = true, mapInFront = true))
        assertFalse(NowPlayingLogic.visible(settingOn = true, trackLoaded = false, mapInFront = true))
        assertFalse(NowPlayingLogic.visible(settingOn = true, trackLoaded = true, mapInFront = false))
    }

    @Test
    fun wideNavigationTitleSitsInTheRightPartOfTheBar() {
        val s = ScreenDp(910f, 448f)
        val m = NavLayout.metrics(wide, s)
        val slots = NavLayout.navSlots(wide, s, NavWants(informer = true))
        val pill = slots.informer!!
        // the song title: the right part of the bar at the bottom up to its end, 48 dp high, half of the screen
        // width; the menu button and the trip values (in two lines when needed) keep their room at the left
        assertEquals(48f, pill.height, 0.01f)
        // shorter than on the idle map (455 dp), so the trip values get the room
        assertEquals(455f * NavLayout.TRIP_SONG_SHARE, pill.width, 0.01f)
        assertEquals(0.5f, NavLayout.INFORMER_WIDTH_FRACTION, 0.0001f)
        assertTrue(pill.left >= slots.eta.left + NavLayout.etaStackedWidthDp(m))
        assertEquals(slots.eta.right, pill.right, 0.01f)
        assertTrue(pill.right <= slots.mapControls.left - m.gapDp)
        // far below the turn card and its pills, left of the button column
        assertTrue(pill.top > slots.turnCard.bottom && pill.right < slots.buttons.left)
        assertTrue(pill.top >= slots.eta.top && pill.bottom <= slots.eta.bottom)
        // not wanted: no slot
        assertNull(NavLayout.navSlots(wide, s, NavWants()).informer)
    }

    @Test
    fun wideNavigationPillShrinksAndThenHidesWithoutRoom() {
        var last = Float.MAX_VALUE
        var hidden = false
        // (half of the screen while the menu button and the trip values keep 300 dp; then the title gets the rest)
        var w = 900f
        while (w >= 200f) {
            val s = ScreenDp(w, 448f)
            val m = NavLayout.metrics(wide, s)
            val pill = NavLayout.navSlots(wide, s, NavWants(informer = true)).informer
            if (pill == null) {
                hidden = true
            } else {
                assertFalse("the pill does not come back at $w", hidden)
                assertTrue(pill.width <= last + 0.01f)
                assertTrue(pill.width >= m.informerMinWidthDp - 0.01f && pill.width <= m.informerMaxWidthDp + 0.01f)
                last = pill.width
            }
            w -= 10f
        }
        assertTrue(hidden)
    }

    @Test
    fun pillNeverMeetsTheTurnCardColumn() {
        // a low screen: the column (turn card, "Then" tab, notice pill) and the bottom row come close
        var h = 448f
        while (h >= 150f) {
            for (font in listOf(1f, 1.3f)) {
                val s = ScreenDp(700f, h, fontScale = font)
                val m = NavLayout.metrics(wide, s)
                val slots = NavLayout.navSlots(wide, s, NavWants(then = true, notice = true, informer = true))
                val pill = slots.informer ?: continue
                for (r in listOfNotNull(slots.turnCard, slots.noticePill)) {
                    assertFalse("height $h font $font", r.inflate(m.gapDp).intersects(pill))
                }
            }
            h -= 6f
        }
    }

    @Test
    fun portraitNavigationPillSitsAboveTheEtaBar() {
        val s = ScreenDp(411f, 891f, insetTopDp = 48f, insetBottomDp = 24f)
        val slots = NavLayout.navSlots(portrait, s, NavWants(informer = true))
        val pill = slots.informer!!
        assertTrue(pill.bottom < slots.eta.top)
        assertTrue(pill.left > slots.speed.right && pill.right < slots.buttons.left && pill.right < slots.mapControls.left)
        assertTrue(pill.width <= 240f)
    }

    @Test
    fun idlePillSitsAtTheBottomLeft() {
        val s = ScreenDp(910f, 448f)
        val m = NavLayout.metrics(wide, s)
        val pill = NavLayout.idleSlots(wide, s, IdleWants(informer = true)).informer!!
        assertEquals(m.edgeDp, pill.left, 0.01f)
        assertEquals(448f - m.edgeDp, pill.bottom, 0.01f)
        // half of the screen width, the same rule as while a trip runs
        assertEquals(455f, pill.width, 0.01f)
        assertEquals(NavLayout.navSlots(wide, s, NavWants(informer = true)).informer!!.width, pill.width * NavLayout.TRIP_SONG_SHARE, 0.01f)
        assertEquals(48f, pill.height, 0.01f)
        // portrait: left of the zoom column
        val p = NavLayout.idleSlots(portrait, ScreenDp(411f, 891f), IdleWants(informer = true))
        assertTrue(p.informer!!.right < p.mapControls.left)
    }

    @Test
    fun idleButtonsPlace() {
        val top = NowPlayingLogic.IdleButtonsPlace.TOP_COLUMN
        val bottom = NowPlayingLogic.IdleButtonsPlace.BOTTOM_COLUMN
        assertEquals(top, NowPlayingLogic.idleButtonsPlace(wide = true, navigationIdle = true, picking = false))
        assertEquals(top, NowPlayingLogic.idleButtonsPlace(wide = true, navigationIdle = false, picking = true))
        assertEquals(top, NowPlayingLogic.idleButtonsPlace(wide = false, navigationIdle = true, picking = false))
        assertEquals(bottom, NowPlayingLogic.idleButtonsPlace(wide = false, navigationIdle = true, picking = true))
        assertEquals(bottom, NowPlayingLogic.idleButtonsPlace(wide = false, navigationIdle = false, picking = false))
    }

    @Test
    fun startDialogNeverReachesTheButtonColumn() {
        // the dialog is centred, so its right edge stays left of the column at the right edge, on every wide screen
        for ((w, h) in listOf(910f to 448f, 1273f to 674f, 1000f to 480f, 853f to 480f, 800f to 400f, 640f to 330f)) {
            val s = ScreenDp(w, h)
            val m = NavLayout.metrics(wide, s)
            val max = NowPlayingLogic.startDialogMaxWidthDp(w, h, wide = true)
            assertEquals(max, NavLayout.startDialogMaxWidthDp(wide, s), 0.001f)
            val slots = NavLayout.idleSlots(wide, s, IdleWants(startDialog = true))
            // 640 dp on the car box, more only on a screen with a bigger scale
            assertTrue(max <= 640f * maxOf(1f, m.scale) + 0.01f)
            assertEquals(max, slots.dialogRightDp - slots.dialogLeftDp, 0.01f)
            assertTrue("right edge ${slots.dialogRightDp} at $w", slots.dialogRightDp + m.gapDp <= slots.buttons.left + 0.01f)
            // the three buttons are one column of at least 48 dp buttons that always fits above the bottom edge
            assertTrue(slots.buttons.bottom <= h - minOf(m.edgeDp, NavLayout.COLUMN_MIN_GAP_DP) + 0.01f)
            assertTrue(m.buttonDp >= 48f && slots.buttonDp >= 48f)
        }
        assertEquals(864f, NowPlayingLogic.startDialogMaxWidthDp(1273f, 674f, wide = true), 0.01f)
        assertEquals(640f, NowPlayingLogic.startDialogMaxWidthDp(910f, 448f, wide = true))
        assertEquals(560f, NowPlayingLogic.startDialogMaxWidthDp(800f, 1280f, wide = false))
        assertEquals(312f, NowPlayingLogic.startDialogMaxWidthDp(360f, 800f, wide = false))
        // side insets (a cutout) narrow the dialog too
        val inset = ScreenDp(700f, 380f, insetLeftDp = 40f, insetRightDp = 40f)
        val slots = NavLayout.idleSlots(wide, inset, IdleWants(startDialog = true))
        assertTrue(slots.dialogRightDp < slots.buttons.left)
    }

    @Test
    fun informerHidesWhenItWouldTouchTheStartDialog() {
        // car box: the pill would end at 252 dp, the dialog starts at 135 dp: hidden
        assertNull(NavLayout.idleSlots(wide, ScreenDp(910f, 448f), IdleWants(informer = true, startDialog = true)).informer)
        assertNotNull(NavLayout.idleSlots(wide, ScreenDp(910f, 448f), IdleWants(informer = true)).informer)
        // portrait: the dialog takes the width, the pill at the bottom left would lie under it
        assertNull(NavLayout.idleSlots(portrait, ScreenDp(411f, 891f), IdleWants(informer = true, startDialog = true)).informer)
    }

    @Test
    fun startDialogUpOnlyOnForcedIdleMap() {
        assertTrue(NowPlayingLogic.startDialogUp(true, true, false, true))
        assertFalse(NowPlayingLogic.startDialogUp(true, true, true, true))
        assertFalse(NowPlayingLogic.startDialogUp(true, false, false, true))
        assertFalse(NowPlayingLogic.startDialogUp(false, true, false, true))
        assertFalse(NowPlayingLogic.startDialogUp(true, true, false, false))
    }

    @Test
    fun idleOverlayHidesUnderPanels() {
        // nothing open: everything shows, also with the start dialog (it is drawn below the overlay)
        assertEquals(NowPlayingLogic.IdleOverlay(true, true), NowPlayingLogic.idleOverlay(false, true, wide = true, panelOpen = false))
        assertEquals(NowPlayingLogic.IdleOverlay(true, true), NowPlayingLogic.idleOverlay(false, true, wide = false, panelOpen = false))
        // a panel is open: informer always off, buttons only stay in the wide layout
        assertEquals(NowPlayingLogic.IdleOverlay(true, false), NowPlayingLogic.idleOverlay(false, true, wide = true, panelOpen = true))
        assertEquals(NowPlayingLogic.IdleOverlay(false, false), NowPlayingLogic.idleOverlay(false, true, wide = false, panelOpen = true))
        // navigating or another screen in front: the idle overlay is not drawn at all
        assertEquals(NowPlayingLogic.IdleOverlay(false, false), NowPlayingLogic.idleOverlay(true, true, wide = true, panelOpen = false))
        assertEquals(NowPlayingLogic.IdleOverlay(false, false), NowPlayingLogic.idleOverlay(false, false, wide = true, panelOpen = false))
    }

    @Test
    fun widePanelsStayClearOfTheButtonColumn() {
        // search, place and EV panels are 640 dp wide at the top centre; the column at the right edge is beside them
        for ((w, h) in listOf(910f to 448f, 907f to 480f, 960f to 540f, 1273f to 674f)) {
            val slots = NavLayout.idleSlots(wide, ScreenDp(w, h), IdleWants())
            assertTrue("at $w", (w + 640f) / 2f <= slots.buttons.left)
        }
    }

    @Test
    fun touchTargetOfThePillIsAtLeast48Dp() {
        // the pill is lower than 48 dp, the UI grows its touch area to this minimum
        assertEquals(48f, NavLayout.MAP_MIN_TOUCH_DP, 0.001f)
        val m = NavLayout.metrics(wide, ScreenDp(910f, 448f))
        assertTrue(m.informerHeightDp <= NavLayout.MAP_MIN_TOUCH_DP)
        assertTrue(m.informerTextDp >= 14f)
    }

    @Test
    fun titleAndArtistLines() {
        assertEquals("Song", NowPlayingLogic.titleLine(" Song ", "Band", "file.mp3"))
        assertEquals("file.mp3", NowPlayingLogic.titleLine(null, "Band", "file.mp3"))
        assertEquals("Band", NowPlayingLogic.titleLine("", "Band", ""))
        assertEquals("", NowPlayingLogic.titleLine(null, null, null))
        assertEquals("Band", NowPlayingLogic.artistLine("Song", "Band"))
        assertEquals("", NowPlayingLogic.artistLine("Band", "band"))
        assertEquals("", NowPlayingLogic.artistLine("Song", null))
    }

    @Test
    fun songLineShowsTheArtistBeforeTheTitle() {
        val line = NowPlayingLogic.songLine("Brrr (Original Mix)", "Some Artist")
        assertEquals("Some Artist – ", line.artistPart)
        assertEquals("Brrr (Original Mix)", line.title)
    }

    @Test
    fun songLineSkipsAnUnknownOrRepeatedArtist() {
        assertEquals("", NowPlayingLogic.songLine("Song", "").artistPart)
        assertEquals("", NowPlayingLogic.songLine("Song", "  ").artistPart)
        assertEquals("", NowPlayingLogic.songLine("Song", "<unknown>").artistPart)
        assertEquals("", NowPlayingLogic.songLine("Song", "song").artistPart)
        assertEquals("Song", NowPlayingLogic.songLine(" Song ", "").title)
    }
}
