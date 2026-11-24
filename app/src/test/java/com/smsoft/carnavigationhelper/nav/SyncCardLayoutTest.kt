package com.smsoft.carnavigationhelper.nav

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

// Where the pill of a running sync sits on the idle map, and that it never covers anything else
class SyncCardLayoutTest {
    private val wide = LayoutMode.WIDE_LANDSCAPE
    private val portrait = LayoutMode.PORTRAIT

    /** The owner's car box first (1354 x 666 px at 238 dpi), then other wide panels. */
    private val wideScreens = listOf(910f to 448f, 853f to 480f, 907f to 480f, 960f to 540f, 1273f to 674f, 1027f to 480f)
    private val interfaceScales = (NavLayout.INTERFACE_PERCENT_MIN..NavLayout.INTERFACE_PERCENT_MAX step NavLayout.INTERFACE_PERCENT_STEP)
        .map { NavLayout.interfaceScale(it) }
    private val fontScales = listOf(1f, 1.15f, 1.3f)
    private val carInsets = listOf(0f to 0f, 24f to 0f, 79f to 24f)

    private fun slot(mode: LayoutMode, screen: ScreenDp, wants: IdleWants): RectDp? =
        SyncCardLayout.slot(mode, screen, NavLayout.idleSlots(mode, screen, wants), wants)

    @Test
    fun onTheCarBoxThePillSitsBetweenTheSongPillAndTheMapButtons() {
        val s = ScreenDp(910f, 448f)
        val m = NavLayout.metrics(wide, s)
        val wants = IdleWants(informer = true)
        val idle = NavLayout.idleSlots(wide, s, wants)
        val pill = slot(wide, s, wants)!!
        // The song pill ends at 467 dp; the sync pill follows it on the same row
        assertEquals(RectDp(12f, 388f, 467f, 436f), idle.informer)
        assertEquals(467f + m.gapDp, pill.left, 0.01f)
        assertEquals(idle.mapControls.left - m.gapDp, pill.right, 0.01f)
        assertEquals(388f, pill.top, 0.01f)
        assertEquals(436f, pill.bottom, 0.01f)
        // Wide enough for "42 % · about 12 min left" in the text of the pills
        assertTrue("width ${pill.width}", pill.width >= 300f)
    }

    @Test
    fun withoutASongPillItStartsAtTheLeftEdge() {
        val s = ScreenDp(910f, 448f)
        val pill = slot(wide, s, IdleWants())!!
        assertEquals(12f, pill.left, 0.01f)
        assertEquals(12f + SyncCardLayout.MAX_WIDTH_DP, pill.right, 0.01f)
        assertEquals(436f, pill.bottom, 0.01f)
    }

    @Test
    fun neverUnderTheStartDialog() {
        for ((w, h) in wideScreens) {
            val s = ScreenDp(w, h)
            assertNull(slot(wide, s, IdleWants(startDialog = true)))
            assertNull(slot(wide, s, IdleWants(informer = true, startDialog = true)))
        }
        assertNull(slot(portrait, ScreenDp(411f, 891f), IdleWants(startDialog = true)))
    }

    @Test
    fun itNeverCoversAnotherElementOfTheIdleMapOnAnyWideScreen() {
        var placed = 0
        for ((w, h) in wideScreens) for (ui in interfaceScales) for (font in fontScales) for ((top, bottom) in carInsets) {
            for (informer in listOf(true, false)) {
                val s = ScreenDp(w, h, fontScale = font, insetTopDp = top, insetBottomDp = bottom, interfaceScale = ui)
                val m = NavLayout.metrics(wide, s)
                val wants = IdleWants(informer = informer)
                val idle = NavLayout.idleSlots(wide, s, wants, m)
                val pill = SyncCardLayout.slot(wide, s, idle, wants, m) ?: continue
                placed++
                val where = "$w x $h ui=$ui font=$font insets=$top/$bottom informer=$informer: $pill"
                for (other in listOfNotNull(idle.search, idle.buttons, idle.mapControls, idle.informer)) {
                    assertTrue("$where touches $other", !pill.intersects(other))
                }
                // Inside the screen and its insets
                assertTrue(where, pill.left >= s.insetLeftDp + m.edgeDp - 0.01f)
                assertTrue(where, pill.bottom <= s.heightDp - s.insetBottomDp - m.edgeDp + 0.01f)
                assertTrue(where, pill.right <= idle.mapControls.left - m.gapDp + 0.01f)
                // Below the search field, with a gap
                assertTrue(where, pill.top >= idle.search.bottom + m.gapDp - 0.01f)
                // As high as the song pill, never wider than its limit, never a sliver
                assertEquals(where, m.informerHeightDp, pill.height, 0.01f)
                assertTrue(where, pill.width <= SyncCardLayout.MAX_WIDTH_DP * m.scale + 0.01f)
                assertTrue(where, pill.width >= SyncCardLayout.MIN_WIDTH_DP * m.scale - 0.01f)
            }
        }
        assertTrue("placed $placed", placed > 100)
    }

    @Test
    fun onTheCarBoxItHasRoomAtEveryInterfaceSize() {
        for (ui in interfaceScales) {
            val s = ScreenDp(910f, 448f, interfaceScale = ui)
            assertNotNull("alone at ui=$ui", slot(wide, s, IdleWants()))
            assertNotNull("beside the song pill at ui=$ui", slot(wide, s, IdleWants(informer = true)))
        }
    }

    @Test
    fun inPortraitItSitsUnderTheSearchFieldAndGivesWayToABanner() {
        val s = ScreenDp(411f, 891f)
        val m = NavLayout.metrics(portrait, s)
        val wants = IdleWants(informer = true)
        val idle = NavLayout.idleSlots(portrait, s, wants)
        val pill = slot(portrait, s, wants)!!
        assertEquals(idle.search.bottom + m.gapDp, pill.top, 0.01f)
        assertEquals(idle.search.left, pill.left, 0.01f)
        assertTrue(pill.right <= idle.buttons.left - m.gapDp + 0.01f)
        for (other in listOfNotNull(idle.search, idle.buttons, idle.mapControls, idle.informer)) {
            assertTrue("touches $other", !pill.intersects(other))
        }
        // A banner at the top (picking, routing, arrival) owns that place
        assertNull(slot(portrait, s, IdleWants(informer = true, bannerAtTop = true)))
    }
}
