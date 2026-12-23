package com.smsoft.carnavigationhelper.nav

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class NavLayoutTest {
    private val wide = LayoutMode.WIDE_LANDSCAPE
    private val portrait = LayoutMode.PORTRAIT

    /** The owner's car box first (1354 x 666 px at 238 dpi), then the other densities of a 720 px high panel. */
    private val wideScreens = listOf(910f to 448f, 853f to 480f, 907f to 480f, 960f to 540f, 1273f to 674f, 1027f to 480f)
    private val phone = 411f to 891f
    private val fontScales = listOf(1f, 1.15f, 1.3f)
    private val everything = NavWants(then = true, notice = true, informer = true, streetLines = 2, roadName = true)

    /** The owner's car box, and the setting "Interface size" from 85 to 150 % in its steps of 5. */
    private val carBox = 910f to 448f
    private val interfaceScales = (NavLayout.INTERFACE_PERCENT_MIN..NavLayout.INTERFACE_PERCENT_MAX step NavLayout.INTERFACE_PERCENT_STEP)
        .map { NavLayout.interfaceScale(it) }

    /** Status bar and gesture bar: none, the usual 24 dp status bar, and the emulator of the car box (79 and 24 dp). */
    private val carInsets = listOf(0f to 0f, 24f to 0f, 79f to 24f)

    private fun screen(size: Pair<Float, Float>, font: Float = 1f, top: Float = 0f, bottom: Float = 0f, ui: Float = 1f) =
        ScreenDp(size.first, size.second, fontScale = font, insetTopDp = top, insetBottomDp = bottom, interfaceScale = ui)

    /** Everything with a place of its own (the "then" row is a part of the turn card, the song title in the wide bar a part of the bar). */
    private fun named(s: NavSlots): List<Pair<String, RectDp>> = listOfNotNull(
        "turnCard" to s.turnCard, s.noticePill?.let { "notice" to it },
        "speed" to s.speed, "eta" to s.eta, s.informer?.takeUnless { it.intersects(s.eta) }?.let { "informer" to it },
        s.roadPill?.let { "roadPill" to it },
    )

    /** The button column at the right edge: settings / player / minimise and the map controls below them. */
    private fun column(s: NavSlots): List<Pair<String, RectDp>> = listOfNotNull(
        ("buttons" to s.buttons).takeIf { s.buttonCount > 0 }, ("controls" to s.mapControls).takeIf { s.mapControlCount > 0 },
    )

    private fun assertNoOverlap(rects: List<Pair<String, RectDp>>, where: String) {
        for (i in rects.indices) for (j in i + 1 until rects.size) {
            assertFalse("${rects[i].first} overlaps ${rects[j].first} at $where", rects[i].second.intersects(rects[j].second))
        }
    }

    private fun assertInside(rects: List<Pair<String, RectDp>>, s: ScreenDp, where: String) {
        for ((name, r) in rects) {
            assertTrue("$name leaves the screen at $where: $r", r.left >= 0f && r.top >= s.insetTopDp && r.right <= s.widthDp && r.bottom <= s.heightDp - s.insetBottomDp)
            assertTrue("$name is empty at $where", r.width > 0f && r.height > 0f)
        }
    }

    @Test
    fun autoChoosesByAspect() {
        assertEquals(LayoutMode.PORTRAIT, NavLayout.layoutMode(411f, 891f))
        assertEquals(LayoutMode.PORTRAIT, NavLayout.layoutMode(800f, 600f))
        assertEquals(LayoutMode.PORTRAIT, NavLayout.layoutMode(1000f, 600f)) // 1.67
        assertEquals(LayoutMode.WIDE_LANDSCAPE, NavLayout.layoutMode(1080f, 600f)) // exactly 1.8
        assertEquals(LayoutMode.WIDE_LANDSCAPE, NavLayout.layoutMode(1920f, 720f))
        assertEquals(LayoutMode.WIDE_LANDSCAPE, NavLayout.layoutMode(1280f, 480f))
        assertEquals(LayoutMode.PORTRAIT, NavLayout.layoutMode(100f, 0f))
        // the ID.3 box as it really reports (1354 x 666 px at 238 dpi), also minus a 24 dp status bar
        assertEquals(LayoutMode.WIDE_LANDSCAPE, NavLayout.layoutMode(910f, 448f))
        assertEquals(LayoutMode.WIDE_LANDSCAPE, NavLayout.layoutMode(910f, 424f))
        assertEquals(LayoutMode.WIDE_LANDSCAPE, NavLayout.layoutMode(1272f, 673f))
        assertEquals(LayoutMode.WIDE_LANDSCAPE, NavLayout.layoutMode(1440f, 673f))
        // tablet landscape 16:10 is not wide, nor is a phone in portrait
        assertEquals(LayoutMode.PORTRAIT, NavLayout.layoutMode(1280f, 800f))
        assertEquals(LayoutMode.PORTRAIT, NavLayout.layoutMode(360f, 800f))
    }

    @Test
    fun mapPaddingKeepsTheCarInTheLowerPartAndTheMiddleOfTheWidth() {
        assertEquals(MapPaddingPx(0, 0, 0, 0), NavLayout.mapPadding(wide, 1920, 720, false))
        assertEquals(MapPaddingPx(0, 0, 0, 0), NavLayout.mapPadding(wide, 1920, 720, false, bottomPx = 100))
        // no side of the map is taken: the top 42 % are padded, and the bottom by the height of the bar, so the car
        // sits in the middle between that line and the bar
        assertEquals(MapPaddingPx(0, 302, 0, 0), NavLayout.mapPadding(wide, 1920, 720, true))
        assertEquals(MapPaddingPx(0, 279, 0, 0), NavLayout.mapPadding(wide, 1354, 666, true))
        // the car box: the bar with its margin is 76 dp = 113 px high
        assertEquals(MapPaddingPx(0, 279, 0, 113), NavLayout.mapPadding(wide, 1354, 666, true, bottomPx = 113))
        // a nonsense bar height never takes more than half of the rest
        assertEquals(MapPaddingPx(0, 279, 0, 193), NavLayout.mapPadding(wide, 1354, 666, true, bottomPx = 5000))
        assertEquals(MapPaddingPx(0, 279, 0, 0), NavLayout.mapPadding(wide, 1354, 666, true, bottomPx = -5))
        assertEquals(MapPaddingPx(0, 300, 0, 0), NavLayout.mapPadding(portrait, 1000, 1000, true))
        assertEquals(MapPaddingPx(0, 0, 0, 0), NavLayout.mapPadding(portrait, 0, 0, true))
    }

    @Test
    fun settingsColumnsFollowTheLayoutMode() {
        assertEquals(2, NavLayout.settingsColumns(LayoutMode.WIDE_LANDSCAPE))
        assertEquals(1, NavLayout.settingsColumns(LayoutMode.PORTRAIT))
        assertEquals(2, NavLayout.settingsColumns(NavLayout.layoutMode(1273f, 674f)))
        assertEquals(1, NavLayout.settingsColumns(NavLayout.layoutMode(411f, 891f)))
    }

    @Test
    fun mapButtonsKeepOneFixedOrder() {
        assertEquals(
            listOf(NavLayout.MapButton.RECENTER, NavLayout.MapButton.ZOOM_IN, NavLayout.MapButton.ZOOM_OUT),
            NavLayout.mapButtons(showRecenter = true),
        )
        assertEquals(
            listOf(NavLayout.MapButton.ZOOM_IN, NavLayout.MapButton.ZOOM_OUT),
            NavLayout.mapButtons(showRecenter = false),
        )
        // with room for two only: the recenter button stays while navigating, the zoom pair on the idle map
        assertEquals(
            listOf(NavLayout.MapButton.RECENTER, NavLayout.MapButton.ZOOM_IN),
            NavLayout.mapButtons(showRecenter = true, maxCount = 2),
        )
        assertEquals(
            listOf(NavLayout.MapButton.ZOOM_IN, NavLayout.MapButton.ZOOM_OUT),
            NavLayout.mapButtons(showRecenter = true, maxCount = 2, navigating = false),
        )
        assertEquals(3, NavLayout.mapButtons(showRecenter = true, maxCount = 3, navigating = false).size)
        assertEquals(emptyList<NavLayout.MapButton>(), NavLayout.mapButtons(showRecenter = true, maxCount = 0))
    }

    @Test
    fun menusCloseByThemselves() {
        assertTrue(NavLayout.MENU_AUTO_CLOSE_MS in 7_000L..9_000L)
    }

    @Test
    fun navigationKeepsTheButtonColumnOfTheIdleMap() {
        // the owner's rule: the icons at the right stay at the same place all the time, also while navigating
        for (size in wideScreens) for (font in fontScales) for (top in listOf(0f, 24f)) for (ui in listOf(0.85f, 1f, 1.25f, 1.5f)) {
            val s = screen(size, font, top = top, ui = ui)
            val where = "$size font $font inset $top interface $ui"
            val m = NavLayout.metrics(wide, s)
            val idle = NavLayout.idleSlots(wide, s, IdleWants())
            for (wants in listOf(NavWants(), everything)) {
                val nav = NavLayout.navSlots(wide, s, wants)
                // settings, player, minimise: the same three places; recenter, zoom in, zoom out: the same three below
                assertEquals(where, idle.buttons, nav.buttons)
                assertEquals(where, 3, nav.buttonCount)
                assertEquals(where, idle.mapControls, nav.mapControls)
                assertEquals(where, 3, nav.mapControlCount)
                assertEquals(where, 3, idle.mapControlCount)
                assertEquals(where, idle.buttonDp, nav.buttonDp, 0.001f)
                assertEquals(where, idle.columnGapDp, nav.columnGapDp, 0.001f)
                assertEquals(where, nav.buttonDp, nav.buttons.width, 0.01f)
                assertTrue(where, nav.buttonDp >= NavLayout.MAP_MIN_TOUCH_DP && nav.buttonDp <= m.buttonDp + 0.001f)
                // the bar ends left of the column: the column has the full height, down to the bottom edge
                assertTrue(where, nav.mapControls.bottom <= s.heightDp - s.insetBottomDp + 0.01f)
                assertTrue(where, nav.buttons.top >= s.insetTopDp)
                assertFalse(where, nav.eta.intersects(nav.mapControls))
                assertEquals(where, nav.buttons.left - m.gapDp, nav.eta.right, 0.01f)
            }
        }
        // the car box in numbers: six 60 dp buttons with 8 dp between them (12 dp between the groups) from 12 dp below
        // the top to 20 dp above the bottom
        val car = NavLayout.navSlots(wide, ScreenDp(910f, 448f), everything)
        assertEquals(RectDp(838f, 12f, 898f, 208f), car.buttons)
        assertEquals(RectDp(838f, 220f, 898f, 416f), car.mapControls)
        assertEquals(60f, car.buttonDp, 0.01f)
        assertEquals(
            listOf(NavLayout.MapButton.RECENTER, NavLayout.MapButton.ZOOM_IN, NavLayout.MapButton.ZOOM_OUT),
            NavLayout.mapButtons(showRecenter = true, maxCount = car.mapControlCount),
        )
    }

    @Test
    fun allSixButtonsFitOnTheCarBoxWithEveryStatusBarAndInterfaceSize() {
        for (insets in carInsets) for (ui in interfaceScales) for (font in fontScales) {
            val s = screen(carBox, font, top = insets.first, bottom = insets.second, ui = ui)
            val where = "insets $insets interface $ui font $font"
            val m = NavLayout.metrics(wide, s)
            val slots = NavLayout.navSlots(wide, s, everything)
            assertEquals(where, 3, slots.buttonCount)
            assertEquals(where, 3, slots.mapControlCount)
            assertTrue("button ${slots.buttonDp} at $where", slots.buttonDp >= NavLayout.MAP_MIN_TOUCH_DP)
            assertTrue(where, slots.columnGapDp >= minOf(m.gapDp, NavLayout.COLUMN_MIN_GAP_DP) - 0.001f)
            assertEquals(where, 3 * slots.buttonDp + 2 * slots.columnGapDp, slots.buttons.height, 0.01f)
            assertEquals(where, slots.buttons.height, slots.mapControls.height, 0.01f)
            assertTrue(where, slots.mapControls.top > slots.buttons.bottom)
            assertInside(column(slots), s, where)
        }
        // no status bar: the full 60 dp. A 24 dp status bar: still 60 dp, only the gaps shrink a little
        assertEquals(60f, NavLayout.navSlots(wide, ScreenDp(910f, 448f), everything).buttonDp, 0.01f)
        val bar = NavLayout.navSlots(wide, ScreenDp(910f, 448f, insetTopDp = 24f), everything)
        assertEquals(60f, bar.buttonDp, 0.01f)
        assertTrue(bar.columnGapDp in 7f..8f)
        // the emulator of the car box (79 dp status bar, 24 dp gesture bar): six buttons of about 50 dp
        val emulator = NavLayout.navSlots(wide, ScreenDp(910f, 448f, insetTopDp = 79f, insetBottomDp = 24f), everything)
        assertTrue("${emulator.buttonDp}", emulator.buttonDp in 48f..52f)
        assertEquals(4f, emulator.columnGapDp, 0.01f)
        assertEquals(91f, emulator.buttons.top, 0.01f)
        assertTrue(emulator.mapControls.bottom <= 448f - 24f - 12f + 0.01f)
    }

    @Test
    fun buttonColumnDropsZoomOutThenZoomInThenRecenterWithoutRoom() {
        val m = NavLayout.metrics(wide, ScreenDp(910f, 448f))
        // 60 dp buttons, 8 dp gaps, 12 dp between the two groups
        assertEquals(NavLayout.ColumnFit(3, 3), NavLayout.columnFit(404f, m))
        assertEquals(NavLayout.ColumnFit(3, 2), NavLayout.columnFit(403f, m))
        assertEquals(NavLayout.ColumnFit(3, 2), NavLayout.columnFit(336f, m))
        assertEquals(NavLayout.ColumnFit(3, 1), NavLayout.columnFit(335f, m))
        assertEquals(NavLayout.ColumnFit(3, 1), NavLayout.columnFit(268f, m))
        assertEquals(NavLayout.ColumnFit(3, 0), NavLayout.columnFit(267f, m))
        assertEquals(NavLayout.ColumnFit(3, 0), NavLayout.columnFit(196f, m))
        // settings, player and minimise go only after every map control
        assertEquals(NavLayout.ColumnFit(2, 0), NavLayout.columnFit(195f, m))
        assertEquals(NavLayout.ColumnFit(1, 0), NavLayout.columnFit(60f, m))
        assertEquals(NavLayout.ColumnFit(0, 0), NavLayout.columnFit(59f, m))
        val recenter = NavLayout.MapButton.RECENTER
        val zoomIn = NavLayout.MapButton.ZOOM_IN
        assertEquals(listOf(recenter, zoomIn), NavLayout.mapButtons(showRecenter = true, maxCount = 2))
        assertEquals(listOf(recenter), NavLayout.mapButtons(showRecenter = true, maxCount = 1))

        // a lower and lower car screen, with and without a status bar: first the gaps and the buttons shrink (to 4 and
        // 48 dp), then the counts go down one by one, in that order, and the column never leaves the safe area
        for (top in listOf(0f, 24f, 79f)) {
            val seen = mutableListOf<NavLayout.ColumnFit>()
            var lastButton = Float.MAX_VALUE
            var h = 448f + top
            while (h >= 200f + top) {
                val s = ScreenDp(910f, h, insetTopDp = top)
                val where = "height $h inset $top"
                val slots = NavLayout.navSlots(wide, s, everything)
                val fit = NavLayout.ColumnFit(slots.buttonCount, slots.mapControlCount)
                if (seen.lastOrNull() != fit) seen += fit
                if (fit.mapControls > 0) assertEquals(where, 3, fit.buttons)
                assertTrue(where, slots.buttonDp >= NavLayout.MAP_MIN_TOUCH_DP)
                assertTrue("the buttons only shrink at $where", slots.buttonDp <= lastButton + 0.001f)
                lastButton = slots.buttonDp
                // buttons are dropped only once they are down to 48 dp
                if (fit != NavLayout.ColumnFit(3, 3)) assertEquals(where, NavLayout.MAP_MIN_TOUCH_DP, slots.buttonDp, 0.01f)
                for ((_, r) in column(slots)) {
                    assertTrue(where, r.top >= s.insetTopDp + minOf(NavLayout.COLUMN_MIN_GAP_DP, NavLayout.metrics(wide, s).edgeDp) - 0.01f)
                    assertTrue(where, r.bottom <= s.heightDp - 0.01f)
                }
                assertNoOverlap(named(slots) + column(slots), where)
                // the same column as on the idle map, whatever is left of it
                val idle = NavLayout.idleSlots(wide, s, IdleWants())
                assertEquals(where, idle.buttons.top, slots.buttons.top, 0.01f)
                assertEquals(where, idle.mapControls.top, slots.mapControls.top, 0.01f)
                assertEquals(where, idle.mapControlCount, slots.mapControlCount)
                h -= 2f
            }
            assertEquals("inset $top", NavLayout.ColumnFit(3, 3), seen.first())
            for (i in 1 until seen.size) {
                val (a, b) = seen[i - 1] to seen[i]
                assertTrue("inset $top: $a then $b", b.buttons + b.mapControls == a.buttons + a.mapControls - 1)
            }
            assertTrue("inset $top: $seen", seen.containsAll(listOf(NavLayout.ColumnFit(3, 2), NavLayout.ColumnFit(3, 1), NavLayout.ColumnFit(3, 0))))
        }
    }

    @Test
    fun theMenuOpensAboveTheBarAndCoversNothingThatStays() {
        for (size in wideScreens) for (font in fontScales) for (top in listOf(0f, 24f)) for (ui in listOf(0.85f, 1f, 1.25f, 1.5f)) {
            val s = screen(size, font, top = top, ui = ui)
            val where = "$size font $font inset $top interface $ui"
            val m = NavLayout.metrics(wide, s)
            val slots = NavLayout.navSlots(wide, s, everything)
            for ((name, r) in column(slots)) assertFalse("menu covers $name at $where", slots.panel.intersects(r))
            // it grows from the bar upwards, right of the turn card and left of the button column
            assertEquals(where, slots.turnCard.right + m.gapDp, slots.panel.left, 0.01f)
            assertEquals(where, slots.eta.top - m.gapDp, slots.panel.bottom, 0.01f)
            assertTrue(where, slots.panel.right <= slots.buttons.left - m.gapDp + 0.01f)
            assertFalse("menu covers the turn card at $where", slots.panel.intersects(slots.turnCard))
            assertFalse("menu covers the speed at $where", slots.panel.intersects(slots.speed))
            assertFalse("menu covers the bar at $where", slots.panel.intersects(slots.eta))
            assertTrue("menu width ${slots.panel.width} at $where", slots.panel.width >= 280f)
            assertTrue("menu height ${slots.panel.height} at $where", slots.panel.height >= 200f)
        }
        // the car box: 440 dp wide, so a tile of a third holds "Road events" at 18 sp
        val car = NavLayout.navSlots(wide, ScreenDp(910f, 448f), everything)
        assertEquals(384f, car.panel.left, 0.01f)
        assertEquals(440f, car.panel.width, 0.01f)
        assertEquals(360f, car.panel.bottom, 0.01f)
        // no column on a screen too low for a single button: the menu and the bar may go to the edge
        val low = ScreenDp(900f, 50f)
        val slots = NavLayout.navSlots(wide, low, NavWants())
        assertEquals(0, slots.buttonCount + slots.mapControlCount)
        assertTrue(slots.buttonColumn().isEmpty())
        assertTrue(slots.panel.right <= 900f && slots.eta.right <= 900f)
    }

    @Test
    fun scaleComesFromTheScreenHeight() {
        // the car box is the reference; taller screens scale up, clamped
        assertEquals(1.0f, NavLayout.scale(wide, 910f, 448f), 0.001f)
        assertEquals(1.071f, NavLayout.scale(wide, 907f, 480f), 0.001f)
        assertEquals(1.205f, NavLayout.scale(wide, 960f, 540f), 0.001f)
        assertEquals(NavLayout.SCALE_MAX, NavLayout.scale(wide, 1273f, 674f), 0.001f)
        assertEquals(NavLayout.SCALE_MIN, NavLayout.scale(wide, 800f, 360f), 0.001f)
        // phone layout: from the short side
        assertEquals(1.0f, NavLayout.scale(portrait, 411f, 891f), 0.001f)
        assertEquals(NavLayout.SCALE_MIN, NavLayout.scale(portrait, 320f, 640f), 0.001f)
        assertEquals(NavLayout.SCALE_MAX_PORTRAIT, NavLayout.scale(portrait, 800f, 1280f), 0.001f)
        // with the default interface size the scale of the screens above is the screen scale
        for (size in wideScreens) {
            assertEquals(NavLayout.scale(wide, size.first, size.second), NavLayout.metrics(wide, screen(size)).scale, 0.001f)
        }
        // the phone layout keeps its smaller sizes: 80 % of the car sizes
        assertEquals(0.8f, NavLayout.metrics(portrait, screen(phone)).scale, 0.001f)
        assertEquals(32f, NavLayout.metrics(portrait, screen(phone)).turnDistanceTextDp, 0.01f)
        assertEquals(48f, NavLayout.metrics(portrait, screen(phone)).buttonDp, 0.01f)
    }

    @Test
    fun interfaceSizeMultipliesTheScale() {
        // the setting: 85 to 150 % in steps of 5, anything else is snapped
        assertEquals(100, NavLayout.INTERFACE_PERCENT_DEFAULT)
        assertEquals(85, NavLayout.interfacePercent(10))
        assertEquals(150, NavLayout.interfacePercent(400))
        assertEquals(115, NavLayout.interfacePercent(113))
        assertEquals(110, NavLayout.interfacePercent(112))
        assertEquals(1.25f, NavLayout.interfaceScale(125), 0.0001f)
        assertEquals(14, interfaceScales.size)
        // on the car box every step is a different size, from 85 to 150 %
        var last = 0f
        for (ui in interfaceScales) {
            val m = NavLayout.metrics(wide, screen(carBox, ui = ui))
            assertEquals(ui, m.scale, 0.001f)
            assertTrue(m.scale > last)
            last = m.scale
            assertEquals(NavLayout.TURN_DISTANCE_SP * ui, m.turnDistanceTextDp, 0.01f)
            assertEquals(NavLayout.SPEED_BUBBLE_DP * ui, m.speedBubbleDp, 0.01f)
        }
        // a value outside the limits counts as the limit
        assertEquals(1.5f, NavLayout.scale(wide, screen(carBox, ui = 3f)), 0.001f)
        assertEquals(0.85f, NavLayout.scale(wide, screen(carBox, ui = 0.1f)), 0.001f)
        // the screen scale and the interface size multiply
        assertEquals(1.205f * 1.2f, NavLayout.scale(wide, screen(960f to 540f, ui = 1.2f)), 0.002f)
    }

    @Test
    fun aLargeInterfaceSizeShrinksBackToWhatFits() {
        // the emulator of the car box leaves 345 dp of height: turn card, speed and ETA bar need 276 dp at 100 %
        val emulator = ScreenDp(910f, 448f, insetTopDp = 79f, insetBottomDp = 24f)
        assertEquals(1.2321f, NavLayout.fitScale(wide, emulator), 0.001f)
        assertEquals(1.0f, NavLayout.scale(wide, emulator), 0.001f)
        assertEquals(1.2321f, NavLayout.scale(wide, emulator.copy(interfaceScale = 1.5f)), 0.001f)
        assertEquals(1.2f, NavLayout.scale(wide, emulator.copy(interfaceScale = 1.2f)), 0.001f)
        // the car box itself has room for 150 %
        assertTrue(NavLayout.fitScale(wide, ScreenDp(910f, 448f)) >= 1.5f)
        assertTrue(NavLayout.fitScale(wide, ScreenDp(910f, 448f, insetTopDp = 24f)) >= 1.5f)
        // the fixed elements fit one above the other at every scale that comes out
        for (size in wideScreens + listOf(910f to 300f, 700f to 250f)) for (font in fontScales) for (insets in carInsets) for (ui in interfaceScales) {
            val s = screen(size, font, top = insets.first, bottom = insets.second, ui = ui)
            val where = "$size font $font insets $insets interface $ui"
            val m = NavLayout.metrics(wide, s)
            if (m.scale <= NavLayout.SCALE_FLOOR) continue
            val slots = NavLayout.navSlots(wide, s, NavWants())
            assertTrue(where, slots.turnCard.bottom + m.gapDp <= slots.speed.top + 0.01f)
            assertTrue(where, slots.speed.bottom <= slots.eta.top)
            assertInside(named(slots), s, where)
            assertTrue("card text at $where", m.turnArrowDp + 34f * m.scale + m.turnDistanceTextDp * 0.62f * 7 <= m.turnCardWidthDp + 0.01f)
            assertTrue("card width at $where", m.turnCardWidthDp <= size.first * NavLayout.TURN_CARD_MAX_FRACTION + 0.01f)
        }
        // never below the floor
        assertEquals(NavLayout.SCALE_FLOOR, NavLayout.scale(wide, ScreenDp(900f, 50f)), 0.001f)
        // portrait: the turn card across a narrow phone limits the scale
        assertTrue(NavLayout.scale(portrait, screen(320f to 640f, font = 1.3f, ui = 1.5f)) < 0.9f * 0.8f * 1.5f)
        assertTrue(NavLayout.turnCardTextFits(NavLayout.metrics(portrait, screen(320f to 640f, font = 1.3f, ui = 1.5f))))
    }

    @Test
    fun mapLabelsAreBiggerOnTheCarScreen() {
        assertEquals(1.3f, NavLayout.mapLabelScale(wide, 1f), 0.001f)
        assertEquals(1.0f, NavLayout.mapLabelScale(portrait, 1f), 0.001f)
        // the interface size multiplies it, inside its limits
        assertEquals(1.3f * 1.5f, NavLayout.mapLabelScale(wide, 1.5f), 0.001f)
        assertEquals(1.3f * 0.85f, NavLayout.mapLabelScale(wide, 0.85f), 0.001f)
        assertEquals(1.3f * 1.5f, NavLayout.mapLabelScale(wide, 9f), 0.001f)
        assertEquals(0.85f, NavLayout.mapLabelScale(portrait, 0.2f), 0.001f)
    }

    @Test
    fun theLimitSignIsLargerEverywhereAndReachesNoFurtherIntoTheSpeedThanBefore() {
        for (size in wideScreens) for (font in fontScales) for (ui in interfaceScales) {
            val screen = ScreenDp(size.first, size.second, fontScale = font, interfaceScale = ui)
            val m = NavLayout.metrics(wide, screen)
            val what = "$screen"
            // Never out of the bubble at the top
            assertTrue(what, m.limitSignDp <= m.speedBubbleDp * NavLayout.LIMIT_SIGN_MAX_OF_BUBBLE + 0.001f)
            // Smaller than the speed bubble (the bubble limits it to
            // nine tenths of it), still clearly larger than the old 46 dp sign
            assertTrue(what, m.limitSignDp < m.speedBubbleDp) // a little smaller than the speed bubble
            assertTrue(what, m.limitSignDp > 46f * m.scale * 1.25f)
            // The part of the sign that lies over the bubble (the speed number is centred there) is not wider than it
            // was with the 46 dp sign, which overlapped by a quarter of itself
            val overlap = m.limitSignDp - m.limitOverhangDp
            assertTrue(what, overlap <= 46f * m.scale * 0.25f)
            assertEquals(what, m.speedBubbleDp + m.limitOverhangDp, m.speedClusterDp, 0.001f)
        }
    }

    @Test
    fun sizesOnTheCarBoxReadFromTheDriversSeat() {
        val m = NavLayout.metrics(wide, ScreenDp(910f, 448f))
        // turn card: 96 dp high and 40 % of the width, with a 72 dp arrow
        assertEquals(96f, m.turnCardHeightDp, 0.01f)
        assertEquals(364f, m.turnCardWidthDp, 0.01f)
        assertEquals(72f, m.turnArrowDp, 0.01f)
        assertTrue(m.turnCardHeightDp <= 448f * 0.22f)
        assertEquals(68f, m.etaHeightDp, 0.01f)
        assertEquals(76f, m.speedBubbleDp, 0.01f)
        assertEquals(60f, m.limitSignDp, 0.01f)
        assertEquals(60f, m.buttonDp, 0.01f)
        assertEquals(48f, m.pillHeightDp, 0.01f)
        assertEquals(40f, m.thenHeightDp, 0.01f)
        assertEquals(48f, m.informerHeightDp, 0.01f)
        assertEquals(455f, m.informerMaxWidthDp, 0.01f)
        assertEquals(44f, NavLayout.eventMarkerDp(m), 0.01f)
        // type sizes at scale 1.0
        assertEquals(40f, m.turnDistanceTextDp, 0.01f)
        assertEquals(26f, m.turnStreetTextDp, 0.01f)
        assertEquals(20f, m.thenTextDp, 0.01f)
        assertEquals(36f, m.etaPrimaryTextDp, 0.01f)
        assertEquals(22f, m.etaSecondaryTextDp, 0.01f)
        assertEquals(20f, m.pillTextDp, 0.01f)
        assertEquals(26f, m.informerTextDp, 0.01f)
        assertEquals(30f, m.speedTextDp, 0.01f)
        assertEquals(20f, m.panelTextDp, 0.01f)
        // no text over the map below 18 sp
        val texts = listOf(
            m.turnDistanceTextDp, m.turnStreetTextDp, m.shieldTextDp, m.thenTextDp, m.pillTextDp, m.speedTextDp,
            m.speedUnitTextDp, m.etaPrimaryTextDp, m.etaSecondaryTextDp, m.informerTextDp, m.panelTextDp,
        )
        assertTrue(texts.all { it >= NavLayout.MAP_MIN_TEXT_SP })
        assertEquals(18, NavLayout.MAP_MIN_TEXT_SP)
        // the limit sign overlaps the right edge of the bubble and does not stick out at the top
        assertTrue(m.limitSignDp <= m.speedBubbleDp * NavLayout.LIMIT_SIGN_MAX_OF_BUBBLE)
        assertTrue(m.speedClusterDp < m.speedBubbleDp + m.limitSignDp)
        // the sign is about 1.5 times the 46 dp it had, and its overlap stays clear of a three-digit speed (30 sp
        // bold digits are about 17 dp wide, centred in the bubble)
        assertTrue(m.limitSignDp >= 46f * 1.25f && m.limitSignDp < m.speedBubbleDp * 0.85f)
        assertTrue(m.speedClusterDp - m.limitSignDp >= m.speedBubbleDp / 2f + 1.5f * 17f)
        val slots = NavLayout.navSlots(wide, ScreenDp(910f, 448f), NavWants())
        assertEquals(m.speedBubbleDp, slots.speed.height, 0.01f)
        assertEquals(m.speedClusterDp, slots.speed.width, 0.01f)
        // clearly larger than the layout before (32 / 19 sp card, 48 dp buttons, 56 dp speed, 34 dp sign, 30 dp markers)
        assertTrue(m.turnDistanceTextDp >= 32f * 1.2f && m.turnStreetTextDp >= 19f * 1.2f)
        assertTrue(m.buttonDp >= 48f * 1.2f && m.speedBubbleDp >= 56f * 1.3f && m.limitSignDp >= 34f * 1.3f)
    }

    @Test
    fun turnCardStaysInsideItsLimitsOnEveryScreenAndFontScale() {
        for (size in wideScreens) for (font in fontScales) for (ui in listOf(0.85f, 1f, 1.25f, 1.5f)) {
            val s = screen(size, font, ui = ui)
            val m = NavLayout.metrics(wide, s)
            val where = "$size font $font interface $ui"
            // about 21 % of the height at font scale 1.0 and the default interface size, at most 24 % with the biggest font
            val share = m.turnCardHeightDp / size.second
            if (ui == 1f) assertTrue("height share at $where: $share", share <= (if (font == 1f) 0.22f else 0.24f))
            assertTrue("height share at $where: $share", share <= 0.36f)
            assertTrue("width share at $where", m.turnCardWidthDp <= size.first * NavLayout.TURN_CARD_MAX_FRACTION + 0.5f)
            if (ui == 1f) assertTrue("width share at $where", m.turnCardWidthDp <= size.first * 0.42f)
            // the distance line and the street line fit into it
            assertTrue("text at $where", NavLayout.turnCardTextFits(m))
            // arrow, gap and a distance like "12.5 km" in bold fit into the width
            assertTrue(where, m.turnArrowDp + 34f * m.scale + m.turnDistanceTextDp * 0.62f * 7 <= m.turnCardWidthDp + 0.01f)
            // the arrow fits into the height
            assertTrue(where, m.turnArrowDp + 2 * NavLayout.turnCardPaddingDp(m) <= m.turnCardHeightDp)
            // speed: number and unit fit into the bubble
            assertTrue(where, NavLayout.lineHeightDp(m.speedTextDp) + NavLayout.lineHeightDp(m.speedUnitTextDp) <= m.speedBubbleDp * 0.8f)
            // the two small values of the ETA bar fit in two lines beside the big one
            assertTrue(where, 2 * NavLayout.lineHeightDp(m.etaSecondaryTextDp) <= m.etaHeightDp * 0.82f)
            // touch targets
            assertTrue(where, m.buttonDp >= 48f && m.etaHeightDp >= 48f && m.panelTileDp >= 48f)
        }
        val p = NavLayout.metrics(portrait, screen(phone))
        assertTrue(NavLayout.turnCardTextFits(p))
        assertTrue(p.turnCardHeightDp <= 891f * 0.1f)
    }

    @Test
    fun theSameLookOnEveryDensity() {
        // the shares of the screen height stay close to the car box on 480, 540 and 674 dp high screens
        val ref = NavLayout.metrics(wide, ScreenDp(910f, 448f))
        for (size in wideScreens) {
            val m = NavLayout.metrics(wide, screen(size))
            assertTrue(m.turnCardHeightDp / size.second in 0.19f..0.22f)
            assertTrue(m.speedBubbleDp / size.second in 0.15f..0.18f)
            assertTrue(m.buttonDp / size.second in 0.115f..0.14f)
            assertEquals(ref.turnDistanceTextDp / ref.turnCardHeightDp, m.turnDistanceTextDp / m.turnCardHeightDp, 0.001f)
        }
    }

    @Test
    fun wideNavigationHasNoOverlapsAndLeavesTheMapFree() {
        for (size in wideScreens) for (font in fontScales) for (top in listOf(0f, 24f)) {
            val s = screen(size, font, top = top)
            val where = "$size font $font inset $top"
            val m = NavLayout.metrics(wide, s)
            val slots = NavLayout.navSlots(wide, s, everything)
            val rects = named(slots)
            assertNoOverlap(rects, where)
            assertInside(rects, s, where)
            // the turn card, the speed and the bar are always there; on these screens everything else fits too
            assertNotNull("then at $where", slots.thenRow)
            assertEquals("street lines at $where", 2, slots.streetLines)
            assertNotNull("notice at $where", slots.noticePill)
            assertNotNull("informer at $where", slots.informer)
            assertNotNull("road pill at $where", slots.roadPill)
            // Waze-like places: the turn card top left with the "then" row as its bottom part, the notice pill under
            // it, one bar along the bottom from the left edge to the button column, the speed directly above the bar
            // at the left, the song title in the right part of the bar
            assertEquals(where, s.insetTopDp + m.edgeDp, slots.turnCard.top, 0.01f)
            assertEquals(where, NavLayout.turnCardHeightDp(m, 2, true), slots.turnCard.height, 0.01f)
            val then = slots.thenRow!!
            assertEquals(where, slots.turnCard.bottom, then.bottom, 0.01f)
            assertEquals(where, slots.turnCard.left, then.left, 0.01f)
            assertEquals(where, slots.turnCard.right, then.right, 0.01f)
            assertEquals(where, m.thenHeightDp, then.height, 0.01f)
            assertEquals(where, slots.turnCard.left, slots.eta.left, 0.01f)
            assertEquals(where, slots.buttons.left - m.gapDp, slots.eta.right, 0.01f)
            assertEquals(where, s.heightDp - m.edgeDp, slots.eta.bottom, 0.01f)
            assertEquals(where, slots.eta.top - m.gapDp, slots.speed.bottom, 0.01f)
            assertEquals(where, slots.eta.left, slots.speed.left, 0.01f)
            // (with a bigger font the pill may have moved up beside the card)
            if (font == 1f) {
                assertTrue(where, slots.noticePill!!.top > slots.turnCard.bottom && slots.noticePill!!.right <= slots.turnCard.right + 0.01f)
                assertTrue(where, slots.noticePill!!.bottom + m.gapDp <= slots.speed.top + 0.01f)
            }
            val song = slots.informer!!
            assertTrue(where, song.left > slots.eta.left + NavLayout.etaStackedWidthDp(m) - 0.01f && song.right <= slots.eta.right)
            assertTrue(where, song.top >= slots.eta.top && song.bottom <= slots.eta.bottom)
            assertTrue(where, song.width >= m.informerMinWidthDp)
            // the road pill: in the middle of the width, under the car and above the bar
            val pill = slots.roadPill!!
            assertEquals(where, s.widthDp / 2f, (pill.left + pill.right) / 2f, 0.01f)
            assertTrue(where, pill.top > NavLayout.carCentreYDp(wide, s, slots.eta.top) && pill.bottom < slots.eta.top)
            // the map dominates (the button column at the right edge is counted)
            val free = NavLayout.mapFreeFraction(slots, s)
            assertTrue("map free $free at $where", free >= 0.50f)
            // the button column and the menu overlap nothing that stays visible next to them
            assertEquals(3, slots.buttonCount)
            assertEquals(3, slots.mapControlCount)
            assertNoOverlap(rects + column(slots), where)
            assertInside(column(slots), s, where)
            assertFalse("menu covers the turn card at $where", slots.panel.intersects(slots.turnCard))
            assertFalse(slots.panel.intersects(slots.speed))
            assertTrue(slots.panel.width >= 280f)
        }
    }

    @Test
    fun carBoxHasNoOverlapsAtEveryInterfaceSize() {
        val bare = NavWants()
        val oneLine = NavWants(then = true, notice = true, informer = true, roadName = true)
        for (insets in carInsets) for (ui in interfaceScales) for (font in fontScales) for (wants in listOf(bare, oneLine, everything)) {
            val s = screen(carBox, font, top = insets.first, bottom = insets.second, ui = ui)
            val where = "insets $insets interface $ui font $font $wants"
            val m = NavLayout.metrics(wide, s)
            val slots = NavLayout.navSlots(wide, s, wants)
            val rects = named(slots) + column(slots)
            assertNoOverlap(rects, where)
            assertInside(rects, s, where)
            for ((name, r) in rects) {
                assertTrue("$name leaves the safe area at $where", r.bottom <= s.heightDp - s.insetBottomDp + 0.01f && r.right <= s.widthDp)
            }
            // the turn card always ends above the speed, whatever it holds
            assertTrue(where, slots.turnCard.bottom + m.gapDp <= slots.speed.top + 0.01f)
            assertTrue(where, slots.turnCard.height >= m.turnCardHeightDp - 0.01f)
            assertEquals(where, NavLayout.turnCardHeightDp(m, slots.streetLines, slots.thenRow != null), slots.turnCard.height, 0.01f)
            // the second line of the street name goes before the "then" row
            if (wants.streetLines == 2 && wants.then && slots.streetLines == 2) assertNotNull(where, slots.thenRow)
            // the notice never goes on this screen (it moves beside the turn card)
            if (wants.notice) assertNotNull("notice at $where", slots.noticePill)
            // the song title has room in the bar up to an interface size of 125 % (with the normal font)
            if (wants.informer && m.scale <= 1.2f && font == 1f) assertNotNull("informer at $where", slots.informer)
            slots.informer?.let { assertTrue(where, it.left >= slots.eta.left + NavLayout.etaStackedWidthDp(m) - 0.01f && it.right <= slots.eta.right) }
            // the menu and the card of a tapped marker
            for (r in listOf(slots.turnCard, slots.speed, slots.eta) + slots.buttonColumn()) {
                assertFalse("menu at $where", slots.panel.intersects(r))
            }
            val card = NavLayout.eventCard(wide, s, slots, m)
            for ((name, r) in rects) if (name != "roadPill") assertFalse("event card covers $name at $where", card.intersects(r))
            assertTrue("event card ${card.width} at $where", card.width >= 250f && card.left >= 0f && card.right <= s.widthDp)
            assertTrue("event card at $where", card.top >= s.insetTopDp && card.bottom <= s.heightDp - s.insetBottomDp)
            // the idle map of the same screen
            val idle = NavLayout.idleSlots(wide, s, IdleWants(informer = true))
            assertNoOverlap(
                listOfNotNull("search" to idle.search, "buttons" to idle.buttons, "controls" to idle.mapControls, idle.informer?.let { "informer" to it }),
                where,
            )
            assertNotNull(where, idle.informer)
        }
        // 100 % without bars and with a 24 dp status bar: two street lines, the "then" row and the pill under the card
        for (insets in listOf(0f to 0f, 24f to 0f)) {
            val slots = NavLayout.navSlots(wide, screen(carBox, top = insets.first, bottom = insets.second), everything)
            assertEquals("lines with $insets", 2, slots.streetLines)
            assertNotNull("then with $insets", slots.thenRow)
            assertTrue("notice with $insets", slots.noticePill!!.top > slots.turnCard.bottom)
            assertNotNull("road pill with $insets", slots.roadPill)
        }
        // 100 % on the emulator (345 dp of height): the "then" row stays, the second street line goes, the pill moves
        // beside the card; the road pill still fits
        val emulator = NavLayout.navSlots(wide, screen(carBox, top = 79f, bottom = 24f), everything)
        assertEquals(1, emulator.streetLines)
        assertNotNull(emulator.thenRow)
        assertEquals(emulator.turnCard.top, emulator.noticePill!!.top, 0.01f)
        assertNotNull(emulator.roadPill)
        // and without a "then" row the pill hangs under the card there
        val emulatorNoThen = NavLayout.navSlots(wide, screen(carBox, top = 79f, bottom = 24f), NavWants(notice = true))
        assertTrue(emulatorNoThen.noticePill!!.top > emulatorNoThen.turnCard.bottom)
    }

    @Test
    fun streetNameGetsASecondLineWhenItIsTooLong() {
        val m = NavLayout.metrics(wide, ScreenDp(910f, 448f))
        // 258 dp beside the arrow, bold 26 sp: about 17 characters in a line
        assertEquals(258f, NavLayout.turnStreetWidthDp(m), 0.01f)
        assertEquals(1, NavLayout.streetLines("Hauptstrasse", m))
        assertEquals(1, NavLayout.streetLines("Don Mills Rd", m))
        assertEquals(2, NavLayout.streetLines("Schwandorf-Frohnberg", m))
        // signs in front of the name take room
        assertEquals(1, NavLayout.streetLines("Regensburg", m))
        assertEquals(2, NavLayout.streetLines("Regensburg", m, signsDp = 120f))
        assertEquals(1, NavLayout.streetLines("", m))
        // the card grows by one line of the name and by the "then" row
        assertEquals(96f, NavLayout.turnCardHeightDp(m, 1, false), 0.01f)
        assertEquals(96f + NavLayout.lineHeightDp(26f), NavLayout.turnCardHeightDp(m, 2, false), 0.01f)
        assertEquals(136f, NavLayout.turnCardHeightDp(m, 1, true), 0.01f)
        assertEquals(NavLayout.turnCardHeightDp(m, 2, true), NavLayout.turnCardHeightDp(m, 7, true), 0.01f)
        // slots: what is wanted is what the card gets on the car box
        val s = ScreenDp(910f, 448f)
        assertEquals(1, NavLayout.navSlots(wide, s, NavWants()).streetLines)
        assertEquals(96f, NavLayout.navSlots(wide, s, NavWants()).turnCard.height, 0.01f)
        assertNull(NavLayout.navSlots(wide, s, NavWants()).thenRow)
        val two = NavLayout.navSlots(wide, s, NavWants(streetLines = 2))
        assertEquals(2, two.streetLines)
        assertEquals(RectDp(12f, 12f, 376f, 108f + NavLayout.lineHeightDp(26f)), two.turnCard)
    }

    @Test
    fun theNoticeMovesBesideTheTurnCardWhenThereIsNoRoomUnderIt() {
        // 150 % on the car box: the turn card, the speed and the bar fill the height of the left column
        val s = screen(carBox, ui = 1.5f)
        val m = NavLayout.metrics(wide, s)
        val slots = NavLayout.navSlots(wide, s, everything)
        assertNull(slots.thenRow)
        assertEquals(1, slots.streetLines)
        val notice = slots.noticePill!!
        assertEquals(slots.turnCard.top, notice.top, 0.01f)
        assertEquals(slots.turnCard.right + m.gapDp, notice.left, 0.01f)
        assertTrue(notice.right <= slots.buttons.left - m.gapDp + 0.01f)
        assertTrue(notice.width >= m.pillMinWidthDp)
        // the card of a tapped marker goes under that pill, between the turn card and the button column
        val card = NavLayout.eventCard(wide, s, slots, m)
        assertEquals(notice.bottom + m.gapDp, card.top, 0.01f)
        assertTrue(card.left > slots.turnCard.right && card.right < slots.buttons.left)
        // 105 %: two street lines, the "then" row and the pill under the turn card
        val smaller = NavLayout.navSlots(wide, screen(carBox, ui = 1.05f), everything)
        assertNotNull(smaller.thenRow)
        assertEquals(2, smaller.streetLines)
        assertTrue(smaller.noticePill!!.top > smaller.turnCard.bottom)
        assertEquals(smaller.turnCard.width, smaller.noticePill!!.width, 0.01f)
        // 135 %: the second line goes first, the "then" row stays, the pill moves up beside the card
        val bigger = NavLayout.navSlots(wide, screen(carBox, ui = 1.35f), everything)
        assertNotNull(bigger.thenRow)
        assertEquals(1, bigger.streetLines)
        assertEquals(bigger.turnCard.top, bigger.noticePill!!.top, 0.01f)
    }

    @Test
    fun carBoxNavigationNumbers() {
        val s = ScreenDp(910f, 448f)
        val slots = NavLayout.navSlots(wide, s, NavWants(then = true, notice = true, informer = true, roadName = true))
        // the turn card with the "then" row as its lower 40 dp, the notice pill under it
        assertEquals(RectDp(12f, 12f, 376f, 148f), slots.turnCard)
        assertEquals(RectDp(12f, 108f, 376f, 148f), slots.thenRow)
        assertEquals(RectDp(12f, 154f, 376f, 202f), slots.noticePill)
        // one bar along the bottom up to the button column; the speed above it at the left; the song title in the
        // right part of the bar
        assertEquals(RectDp(12f, 368f, 830f, 436f), slots.eta)
        assertEquals(RectDp(12f, 284f, 12f + 76f + 60f * 0.85f, 360f), slots.speed)
        assertEquals(RectDp(830f - (818f - 304f), 378f, 830f, 426f), slots.informer)
        // the car sits at 280 dp, the road pill under it
        assertEquals(278.08f, NavLayout.carCentreYDp(wide, s, slots.eta.top), 0.01f)
        assertEquals(RectDp(315f, 312.08f, 595f, 348.08f), slots.roadPill!!.let { it.copy(top = Math.round(it.top * 100) / 100f, bottom = Math.round(it.bottom * 100) / 100f) })
        // The map dominates, here and at 907 x 480 dp (240 dpi). The always visible button column is counted as two
        // full rectangles (six 60 dp buttons with their gaps, about 6 % of the screen) and the bar as a whole (13 %):
        // 56 % of the screen are map with everything shown, 70 % with the fixed elements only (the speed limit sign
        // of 60 dp instead of 46 dp takes 0.3 % of the screen from the map)
        for (screen in listOf(s, ScreenDp(907f, 480f))) {
            val all = NavLayout.navSlots(wide, screen, everything)
            val free = NavLayout.mapFreeFraction(all, screen)
            val column = all.buttonColumn().sumOf { it.area.toDouble() }.toFloat() / (screen.widthDp * screen.heightDp)
            assertEquals(2, all.buttonColumn().size)
            assertTrue("column $column at $screen", column in 0.05f..0.065f)
            assertTrue("map free $free at $screen", free >= 0.555f)
            val fixed = NavLayout.mapFreeFraction(NavLayout.navSlots(wide, screen, NavWants()), screen)
            assertTrue("map free with the fixed elements $fixed at $screen", fixed >= 0.69f)
        }
        // nothing wanted: the three fixed elements and the two groups of the button column
        val bare = NavLayout.navSlots(wide, s, NavWants())
        assertEquals(5, bare.permanent().size)
        assertEquals(bare.buttonColumn(), bare.permanent().takeLast(2))
        assertNull(bare.roadPill)
        assertNull(bare.informer)
    }

    @Test
    fun elementsGiveWayByPriorityOnALowScreen() {
        // plenty of room: all there
        val all = NavLayout.navSlots(wide, ScreenDp(910f, 448f), everything)
        assertNotNull(all.informer); assertNotNull(all.noticePill); assertNotNull(all.thenRow); assertNotNull(all.roadPill)
        assertEquals(2, all.streetLines)
        // a lower and lower screen: the scale shrinks with it, card, speed and bar always stay. In the turn card the
        // second street line goes before the "then" row; the notice pill is under the card or beside it at the top
        var sawLineGoneThenKept = false
        var sawThenGoneNoticeBeside = false
        var h = 448f
        while (h >= 180f) {
            for (font in fontScales) for (ui in listOf(1f, 1.5f)) {
                val s = ScreenDp(900f, h, fontScale = font, interfaceScale = ui)
                val m = NavLayout.metrics(wide, s)
                val slots = NavLayout.navSlots(wide, s, everything)
                val where = "height $h font $font interface $ui"
                assertNoOverlap(named(slots) + column(slots), where)
                assertTrue(where, slots.turnCard.bottom + m.gapDp <= slots.speed.top + 0.01f)
                if (slots.streetLines == 2) assertNotNull("two lines only with the row at $where", slots.thenRow)
                if (slots.streetLines == 1 && slots.thenRow != null) sawLineGoneThenKept = true
                val notice = slots.noticePill
                if (notice != null && notice.left < slots.turnCard.right) {
                    assertTrue("pill under the card at $where", notice.top > slots.turnCard.bottom)
                }
                if (slots.thenRow == null && notice != null) {
                    assertEquals(where, slots.turnCard.top, notice.top, 0.01f)
                    sawThenGoneNoticeBeside = true
                }
            }
            h -= 4f
        }
        assertTrue(sawLineGoneThenKept)
        assertTrue(sawThenGoneNoticeBeside)
        // the song pill goes first in portrait: a bigger interface leaves no room for it between the speed and the
        // button column, everything else stays
        val small = NavLayout.navSlots(portrait, screen(360f to 800f), everything)
        assertNotNull(small.informer)
        val big = NavLayout.navSlots(portrait, screen(360f to 800f, ui = 1.5f), everything)
        assertNull(big.informer)
        assertNotNull(big.noticePill); assertNotNull(big.thenRow)
        assertNoOverlap(named(big) + column(big), "portrait 150 %")
        // wide: the song title takes the room the trip values leave (SongInformerWidth); a bigger interface makes it narrower, so the menu
        // button and the trip values keep their room, and it stays even at 150 %
        for (ui in listOf(0.85f, 1f, 1.1f)) {
            val sc = screen(carBox, ui = ui); val ns = NavLayout.navSlots(wide, sc, everything)
            assertEquals("at $ui", ns.eta.width - NavLayout.etaStackedWidthDp(NavLayout.metrics(wide, sc)), ns.informer!!.width, 0.01f)
        }
        val narrowScreen = screen(carBox, ui = 1.5f)
        val narrow = NavLayout.navSlots(wide, narrowScreen, everything)
        val narrowMetrics = NavLayout.metrics(wide, narrowScreen)
        assertTrue(narrow.informer!!.width < 455f && narrow.informer!!.width >= narrowMetrics.informerMinWidthDp)
        assertTrue(narrow.informer!!.left - narrow.eta.left >= NavLayout.etaStackedWidthDp(narrowMetrics) - 0.01f)
        // the road pill is hidden when the bar comes too close to the car (150 %)
        assertNull(NavLayout.navSlots(wide, screen(carBox, ui = 1.5f), everything).roadPill)
    }

    @Test
    fun portraitNavigationHasNoOverlaps() {
        for (size in listOf(phone, 360f to 800f, 393f to 852f)) for (font in fontScales) for (insets in listOf(0f to 0f, 48f to 24f)) {
            val s = screen(size, font, top = insets.first, bottom = insets.second)
            val where = "$size font $font insets $insets"
            val slots = NavLayout.navSlots(portrait, s, everything)
            val rects = named(slots)
            assertNoOverlap(rects, where)
            assertInside(rects, s, where)
            // the banner goes across the top, the ETA bar across the bottom
            assertEquals(slots.turnCard.width, slots.eta.width, 0.01f)
            assertTrue(slots.turnCard.width >= size.first - 2 * 10f)
            assertNotNull(slots.thenRow); assertNotNull(slots.noticePill); assertNotNull(slots.informer)
            // portrait: the song title is a pill of its own above the bar, and there is no road pill
            assertFalse(slots.informer!!.intersects(slots.eta))
            assertNull(slots.roadPill)
            // the button column stands on the row above the ETA bar, under the turn card and its pills
            assertEquals(3, slots.buttonCount)
            assertEquals(3, slots.mapControlCount)
            assertNoOverlap(rects + column(slots), where)
            assertInside(column(slots), s, where)
            assertTrue(slots.buttons.bottom < slots.mapControls.top && slots.mapControls.bottom < slots.eta.top)
            assertFalse(slots.panel.intersects(slots.turnCard))
            val free = NavLayout.mapFreeFraction(slots, s)
            assertTrue("PFREE $free at $where", free >= 0.62f)
        }
    }

    @Test
    fun idleMapHasNoOverlaps() {
        for (size in wideScreens) for (font in fontScales) for (top in listOf(0f, 24f)) for (ui in listOf(0.85f, 1f, 1.5f)) {
            val s = screen(size, font, top = top, ui = ui)
            val where = "$size font $font inset $top interface $ui"
            val slots = NavLayout.idleSlots(wide, s, IdleWants(informer = true))
            val rects = listOfNotNull(
                "search" to slots.search, "buttons" to slots.buttons, "controls" to slots.mapControls,
                slots.informer?.let { "informer" to it },
            )
            assertNoOverlap(rects, where)
            assertInside(rects, s, where)
            assertNotNull(slots.informer)
            // three round buttons in a column at the top right, recenter and zoom below them
            val m = NavLayout.metrics(wide, s)
            assertEquals(slots.buttonDp, slots.buttons.width, 0.01f)
            assertEquals(3 * slots.buttonDp + 2 * slots.columnGapDp, slots.buttons.height, 0.01f)
            assertEquals(3, slots.mapControlCount)
            assertTrue(slots.mapControls.top > slots.buttons.bottom)
            // the search field is as high as a button and holds "Search" at more than 20 sp
            assertEquals(m.buttonDp, slots.search.height, 0.01f)
            assertTrue(slots.search.width >= 200f * m.scale)
            // the start dialog is centred between the button column and its mirror image
            assertTrue(slots.dialogRightDp + m.gapDp <= slots.buttons.left + 0.01f)
            val dialog = slots.dialogRightDp - slots.dialogLeftDp
            assertTrue(slots.dialogLeftDp >= 0f && dialog <= NavLayout.START_DIALOG_WIDTH_DP * maxOf(1f, m.scale) + 0.01f)
            assertTrue("dialog $dialog at $where", dialog >= 500f)
        }
        // car box: all three map buttons fit under the column, the dialog is 640 dp wide
        val car = NavLayout.idleSlots(wide, ScreenDp(910f, 448f), IdleWants())
        assertEquals(3, car.mapControlCount)
        assertEquals(640f, car.dialogRightDp - car.dialogLeftDp, 0.01f)
        assertEquals(RectDp(12f, 12f, 262f, 72f), car.search)
    }

    @Test
    fun idleInformerHidesWhenItWouldTouchTheStartDialog() {
        val s = ScreenDp(910f, 448f)
        // the dialog starts at 135 dp, the pill would end at 467 dp: hidden
        assertNull(NavLayout.idleSlots(wide, s, IdleWants(informer = true, startDialog = true)).informer)
        assertNotNull(NavLayout.idleSlots(wide, s, IdleWants(informer = true)).informer)
        assertNull(NavLayout.idleSlots(wide, s, IdleWants(informer = false)).informer)
        // the pill sits at the bottom left, 48 dp high and half of the screen wide
        assertEquals(RectDp(12f, 388f, 467f, 436f), NavLayout.idleSlots(wide, s, IdleWants(informer = true)).informer)
        // half of the screen always reaches the centred dialog, on a very wide screen too
        val big = ScreenDp(2000f, 600f)
        assertNull(NavLayout.idleSlots(wide, big, IdleWants(informer = true, startDialog = true)).informer)
        assertEquals(1000f, NavLayout.idleSlots(wide, big, IdleWants(informer = true)).informer!!.width, 0.01f)
    }

    @Test
    fun portraitIdleButtonsMoveDownUnderABanner() {
        val s = screen(phone, top = 48f, bottom = 24f)
        val free = NavLayout.idleSlots(portrait, s, IdleWants(informer = true))
        val banner = NavLayout.idleSlots(portrait, s, IdleWants(informer = true, bannerAtTop = true))
        for (slots in listOf(free, banner)) {
            assertNoOverlap(
                listOfNotNull("buttons" to slots.buttons, "controls" to slots.mapControls, slots.informer?.let { "informer" to it }),
                "portrait idle",
            )
            assertEquals(3, slots.mapControlCount)
            assertNotNull(slots.informer)
        }
        // no banner: top right; with a banner: just above the zoom column at the bottom right
        assertTrue(free.buttons.top < 120f)
        assertTrue(banner.buttons.top > 891f / 2 && banner.buttons.bottom < banner.mapControls.top)
        assertFalse(free.search.intersects(free.buttons))
    }

    @Test
    fun bannerStaysClearOfTheButtonColumn() {
        for (size in wideScreens) {
            val s = screen(size)
            val m = NavLayout.metrics(wide, s)
            val width = NavLayout.bannerMaxWidthDp(wide, s)
            val right = (size.first + width) / 2f
            assertTrue(right + m.gapDp <= NavLayout.idleSlots(wide, s, IdleWants()).buttons.left)
        }
        assertEquals(411f - 2 * 8f * 0.8f, NavLayout.bannerMaxWidthDp(portrait, screen(phone)), 0.01f)
    }

    @Test
    fun oneNoticeUnderTheTurnCardTheMoreUrgentWins() {
        fun kind(road: Double?, atStop: Boolean = false, hasStop: Boolean = false, stopM: Double? = null, replan: Boolean = false) =
            NavLayout.noticeKind(road, atStop, hasStop, stopM, replan)
        assertNull(kind(null))
        assertEquals(NoticeKind.ROAD_EVENT, kind(6_800.0))
        assertEquals(NoticeKind.EV_NEXT_STOP, kind(null, hasStop = true, stopM = 8_200.0))
        // both: the nearer one
        assertEquals(NoticeKind.ROAD_EVENT, kind(6_800.0, hasStop = true, stopM = 8_200.0))
        assertEquals(NoticeKind.EV_NEXT_STOP, kind(6_800.0, hasStop = true, stopM = 2_000.0))
        assertEquals(NoticeKind.ROAD_EVENT, kind(6_800.0, hasStop = true, stopM = null))
        // at a charging stop the EV line with Continue always wins
        assertEquals(NoticeKind.EV_AT_STOP, kind(100.0, atStop = true, hasStop = true, stopM = 0.0))
        // a replan notice shows unless a road event is close
        assertEquals(NoticeKind.EV_REPLAN, kind(null, hasStop = true, stopM = 9_000.0, replan = true))
        assertEquals(NoticeKind.EV_REPLAN, kind(20_000.0, replan = true))
        assertEquals(NoticeKind.ROAD_EVENT, kind(3_000.0, replan = true))
    }

    @Test
    fun carSitsInTheLowerPartClearOfTheBar() {
        // portrait: in the lower part of the screen
        val p = NavLayout.carCentreYDp(portrait, screen(phone), 800f) / phone.second
        assertTrue(p >= 0.6f && p < 0.72f)
        // wide: in the middle between 42 % of the height and the bar, with any status bar and interface size
        for (size in wideScreens) for (insets in carInsets) for (ui in listOf(0.85f, 1f, 1.25f, 1.5f)) {
            val s = screen(size, top = insets.first, bottom = insets.second, ui = ui)
            val where = "$size insets $insets interface $ui"
            val slots = NavLayout.navSlots(wide, s, everything)
            val y = NavLayout.carCentreYDp(wide, s, slots.eta.top)
            assertEquals(where, (size.second * NavLayout.CAR_TOP_FRACTION_WIDE + slots.eta.top) / 2f, y, 0.01f)
            assertTrue("car at ${y / size.second} at $where", y / size.second in 0.52f..0.68f)
            // the car (about 30 dp around its centre, in the middle of the width) is covered by nothing
            val car = RectDp(size.first / 2f - 30f, y - 30f, size.first / 2f + 30f, y + 30f)
            for (r in slots.permanent()) assertFalse("car under $r at $where", car.intersects(r))
            assertTrue(where, car.bottom < slots.eta.top)
            assertTrue(where, car.left > slots.speed.right)
            // the same padding as the map uses: top 42 %, bottom the bar
            val pad = NavLayout.mapPadding(wide, size.first.toInt(), size.second.toInt(), true, (size.second - slots.eta.top).toInt())
            assertEquals(where, y, (pad.top + size.second - pad.bottom) / 2f, 1.5f)
        }
        // the car box: 62 % of the height
        val car = ScreenDp(910f, 448f)
        assertEquals(0.625f, NavLayout.carCentreYDp(wide, car, NavLayout.navSlots(wide, car, NavWants()).eta.top) / 448f, 0.01f)
    }

    @Test
    fun etaValuesNeverCutTheDistance() {
        val texts = listOf("14:35", "1 h 05 min", "123 km")
        for (available in listOf(120f, 150f, 190f, 215f, 265f, 320f, 400f)) {
            val fit = NavLayout.fitInfoBar(texts, available, 30, 20, 8f, minSp = NavLayout.MAP_MIN_TEXT_SP)
            assertEquals(0, fit.visible.first())
            assertEquals(2, fit.visible.last()) // the distance always stays
            assertEquals(fit.visible.size, fit.sizesSp.size)
            assertTrue(fit.sizesSp.all { it >= NavLayout.MAP_MIN_TEXT_SP })
            var width = (fit.visible.size - 1) * 18f
            fit.visible.forEachIndexed { n, i -> width += NavLayout.estimateWidthDp(texts[i], fit.sizesSp[n]) }
            assertTrue("width $width in $available", width <= available || fit.visible.size == 2)
        }
        // little room: the middle value drops out
        assertEquals(listOf(0, 2), NavLayout.fitInfoBar(texts, 200f, 30, 20, 8f, 18).visible)
        assertEquals(listOf(0, 1, 2), NavLayout.fitInfoBar(texts, 400f, 30, 20, 8f, 18).visible)
        // the default minimum (settings screens) is 18 sp
        assertTrue(NavLayout.fitInfoBar(texts, 100f, 28, 20, 10f).sizesSp.all { it >= NavLayout.MIN_TEXT_SP })
    }

    @Test
    fun theEtaBarShowsAllThreeValuesInOneLineOrInTwo() {
        fun fit(vararg texts: String, available: Float) = NavLayout.fitEta(texts.toList(), available, 30, 20, 8f, 18)
        // room for everything: one line at the full size
        assertEquals(NavLayout.EtaFit(false, 30, 20), fit("14:35", "43 min", "53.6 km", available = 292f))
        // a little too wide: one line, a little smaller (not below 90 %)
        val tight = fit("5:48 PM", "43 min", "53.6 km", available = 292f)
        assertFalse(tight.stacked)
        assertTrue(tight.primarySp in 27..30 && tight.secondarySp in 18..20)
        // too wide for one line: the two small values go into two lines, at the full size, and none is dropped
        assertEquals(NavLayout.EtaFit(true, 30, 20), fit("5:48 PM", "1 h 00 min", "79.6 km", available = 292f))
        assertEquals(NavLayout.EtaFit(true, 30, 20), fit("11:59 PM", "12 h 05 min", "1234 km", available = 292f))
        // the swapped order (time left big) fits too
        assertFalse(fit("43 min", "14:35", "53.6 km", available = 292f).stacked)
        // very little room: two lines, smaller, never below the minimum
        val narrow = fit("11:59 PM", "12 h 05 min", "1234 km", available = 150f)
        assertTrue(narrow.stacked)
        assertEquals(18, narrow.primarySp)
        assertEquals(18, narrow.secondarySp)

        // The bar of the car box at every interface size: what is left beside the menu button, the paddings and the
        // song title (the rest of the bar) holds all three values, the longest ones in two lines, never below the
        // smallest text size; the usual values stay in ONE line at the full size at 100 %
        for (ui in interfaceScales) for (insets in carInsets) for (texts in listOf(listOf("14:35", "43 min", "53.6 km"), listOf("11:59 PM", "12 h 05 min", "1234 km"))) {
            val s = screen(carBox, top = insets.first, bottom = insets.second, ui = ui)
            val mm = NavLayout.metrics(wide, s)
            val slots = NavLayout.navSlots(wide, s, everything)
            val k = mm.scale
            val pad = 8f * k
            val gap = 9f * k
            val button = mm.etaHeightDp - 2 * pad
            val song = slots.informer!!.width
            val available = slots.eta.width - song - pad - button - 2 * gap - pad
            val p = Math.round(mm.etaPrimaryTextDp)
            val sec = Math.round(mm.etaSecondaryTextDp)
            val minSp = Math.round(NavLayout.MAP_MIN_TEXT_SP * k)
            val f = NavLayout.fitEta(texts, available, p, sec, gap, minSp)
            val where = "$texts at $ui insets $insets in $available"
            assertTrue(where, f.primarySp >= minOf(minSp, p) && f.secondarySp >= minOf(minSp, sec))
            val charEm = NavLayout.CHAR_EM_ETA
            val divider = 2f + 2 * gap
            val needed = if (f.stacked) {
                NavLayout.estimateWidthDp(texts[0], f.primarySp, charEm) + divider +
                    maxOf(NavLayout.estimateWidthDp(texts[1], f.secondarySp, charEm), NavLayout.estimateWidthDp(texts[2], f.secondarySp, charEm))
            } else {
                texts.withIndex().sumOf { (i, t) -> NavLayout.estimateWidthDp(t, if (i == 0) f.primarySp else f.secondarySp, charEm).toDouble() }.toFloat() + 2 * divider
            }
            assertTrue("$where needs $needed", needed <= available + 0.01f)
            if (ui == 1f && texts[0] == "14:35") assertEquals(where, p, f.primarySp)
        }
        // the room reserved for the values is what they need at most
        val m = NavLayout.metrics(wide, ScreenDp(910f, 448f))
        val em = NavLayout.CHAR_EM_ETA
        val longest = NavLayout.estimateWidthDp("11:59 PM", 30, em) + NavLayout.estimateWidthDp("12 h 05 min", 20, em) +
            NavLayout.estimateWidthDp("1234 km", 20, em) + 2 * (2f + 2 * 9f)
        assertTrue("values $longest", 8f + 48f + 2 * 9f + longest + 8f <= m.etaMaxWidthDp)
        assertEquals(460f, m.etaMaxWidthDp, 0.01f)
    }

    @Test
    fun fontScaleGrowsTheTextByHalf() {
        assertEquals(1f, NavLayout.textFactor(1f), 0.001f)
        assertEquals(1.15f, NavLayout.textFactor(1.3f), 0.001f)
        assertEquals(1.15f, NavLayout.textFactor(2f), 0.001f) // capped at 1.3
        assertEquals(0.925f, NavLayout.textFactor(0.5f), 0.001f)
        assertTrue(NavLayout.heightFactor(1.3f) < NavLayout.textFactor(1.3f))
        val m = NavLayout.metrics(wide, ScreenDp(910f, 448f, fontScale = 1.3f))
        assertEquals(40f * 1.15f, m.turnDistanceTextDp, 0.01f)
        assertTrue(m.turnCardHeightDp in 100f..110f)
    }

    @Test
    fun displayLineForAbout() {
        assertEquals("1354 x 666 px, 238 dpi, 910 x 448 dp, font scale 1.00", NavLayout.displayLine(1354, 666, 238, 1f))
        assertEquals("1360 x 720 px, 171 dpi, 1273 x 674 dp, font scale 1.30", NavLayout.displayLine(1360, 720, 171, 1.3f))
        assertEquals("100 x 50 px, 0 dpi, 100 x 50 dp, font scale 1.00", NavLayout.displayLine(100, 50, 0, 1f))
    }

    @Test
    fun rectangles() {
        val a = RectDp(0f, 0f, 10f, 10f)
        assertTrue(a.intersects(RectDp(5f, 5f, 15f, 15f)))
        assertFalse(a.intersects(RectDp(10f, 0f, 20f, 10f))) // touching edges
        assertFalse(a.intersects(RectDp(0f, 11f, 10f, 20f)))
        assertEquals(100f, a.area, 0.001f)
        assertTrue(a.inflate(1f).intersects(RectDp(10f, 0f, 20f, 10f)))
    }

    @Test
    fun aNoticeIsOnTheScreenOnlyOnce() {
        fun show(kind: NoticeKind?, card: Boolean = false, menu: Boolean = false, onMap: Boolean = true) =
            NavLayout.noticeShow(kind, cardOnNoticeEvent = card, menuOpen = menu, eventOnMap = onMap)
        // Nothing open: the pill, no menu line
        assertEquals(NoticeShow(pill = true, menuEventLine = false), show(NoticeKind.ROAD_EVENT))
        assertEquals(NoticeShow(pill = false, menuEventLine = false), show(null))
        // The card of the event the pill is about replaces the pill; the pill is back when the card closes
        assertFalse(show(NoticeKind.ROAD_EVENT, card = true).pill)
        assertTrue(show(NoticeKind.ROAD_EVENT, card = false).pill)
        // An EV pill says something else than the card: it stays
        for (kind in listOf(NoticeKind.EV_AT_STOP, NoticeKind.EV_REPLAN, NoticeKind.EV_NEXT_STOP)) {
            assertTrue(show(kind, card = true).pill)
        }
        // Menu open: the pill stays and the menu drops its copy of the line
        assertEquals(NoticeShow(pill = true, menuEventLine = false), show(NoticeKind.ROAD_EVENT, menu = true))
        // ... unless the map does not show the event (no room for the pill, or the menu covers it)
        assertEquals(NoticeShow(pill = true, menuEventLine = true), show(NoticeKind.ROAD_EVENT, menu = true, onMap = false))
        // The pill is about the EV trip: the road event is only in the menu
        assertTrue(show(NoticeKind.EV_NEXT_STOP, menu = true).menuEventLine)
        assertTrue(show(null, menu = true).menuEventLine)
        // Card and menu together: the card is the one copy
        assertEquals(NoticeShow(pill = false, menuEventLine = false), show(NoticeKind.ROAD_EVENT, card = true, menu = true))
    }

    @Test
    fun theEventCardMovesUpIntoThePlaceOfTheHiddenPill() {
        val car = ScreenDp(910f, 448f)
        val wide = LayoutMode.WIDE_LANDSCAPE
        val m = NavLayout.metrics(wide, car)
        val withPill = NavLayout.navSlots(wide, car, NavWants(notice = true, informer = true), m)
        val without = NavLayout.navSlots(
            wide, car, NavWants(notice = NavLayout.noticeShow(NoticeKind.ROAD_EVENT, true, false).pill, informer = true), m,
        )
        assertNotNull(withPill.noticePill)
        assertNull(without.noticePill)
        // (the road pill is not in the way of either place)
        val low = NavLayout.eventCard(wide, car, withPill, m)
        val high = NavLayout.eventCard(wide, car, without, m)
        assertEquals(without.turnCard.bottom + m.gapDp, high.top, 0.01f)
        assertTrue(high.top < low.top)
        for (r in without.permanent()) assertFalse("$high vs $r", high.intersects(r))
    }

    @Test
    fun roadEventsPanelClosesItself() {
        assertTrue(NavLayout.EVENTS_PANEL_AUTO_CLOSE_MS in 10_000L..20_000L)
    }
}
