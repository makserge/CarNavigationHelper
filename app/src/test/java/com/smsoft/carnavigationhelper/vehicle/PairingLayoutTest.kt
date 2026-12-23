package com.smsoft.carnavigationhelper.vehicle

import com.smsoft.carnavigationhelper.vehicle.ui.PairingLayout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

// The pure layout rules of the pairing step screen (adaptive step header, pane-size layout, ring size)
class PairingLayoutTest {
    // Measured label widths at font scale 1.0 (review 2026-12-10, section 0): German 328, English 284 dp
    private val de10 = 328f
    private val en10 = 284f

    @Test
    fun phoneShowsOnlyTheCurrentLabel() {
        assertFalse(PairingLayout.allLabelsFit(de10, 312f))
        assertFalse(PairingLayout.allLabelsFit(en10, 312f))
        assertFalse(PairingLayout.allLabelsFit(de10, 364f))
    }

    @Test
    fun boxPaneShowsAllLabelsUntilFontScale13() {
        assertTrue(PairingLayout.allLabelsFit(de10, 622f))
        assertTrue(PairingLayout.allLabelsFit(en10, 622f))
        // At 1.3 German needs 328 * 1.3 = 426 plus the fixed 176: still 602 <= 622, with the shortened step labels even less
        assertTrue(PairingLayout.allLabelsFit(de10 * 1.3f, 622f))
        assertFalse(PairingLayout.allLabelsFit(de10 * 1.5f, 622f))
    }

    @Test
    fun theThresholdIsExact() {
        val fixed = PairingLayout.CIRCLES + PairingLayout.LABEL_PADDING + PairingLayout.LINES_MIN
        assertTrue(PairingLayout.allLabelsFit(100f, 100f + fixed))
        assertFalse(PairingLayout.allLabelsFit(100.1f, 100f + fixed))
    }

    @Test
    fun theCompactLabelGetsWhatTheCirclesAndLinesLeave() {
        // 312 - 96 - 8 - 56 = 152 dp: one line of "Neu einstecken" (137 dp), two lines at font scale 1.3
        assertEquals(152f, PairingLayout.compactLabelMaxDp(312f), 0.01f)
        assertEquals(0f, PairingLayout.compactLabelMaxDp(100f), 0.01f)
    }

    @Test
    fun theLayoutFollowsThePaneNotTheScreen() {
        assertTrue(PairingLayout.isWide(622f, 230f))        // the box
        assertFalse(PairingLayout.isWide(312f, 740f))       // a phone
        assertFalse(PairingLayout.isWide(552f, 600f))       // portrait window of 600 dp
        assertFalse(PairingLayout.isWide(700f, 160f))       // landscape phone, too low
        assertTrue(PairingLayout.isWide(560f, 200f))
    }

    @Test
    fun ringSizeFollowsTheRoom() {
        assertEquals(120f, PairingLayout.ringSizeDp(true, 622f, 424f), 0.01f)
        assertEquals(72f, PairingLayout.ringSizeDp(true, 622f, 230f - 196f + 60f), 0.01f)
        assertEquals(96f, PairingLayout.ringSizeDp(false, 360f, 740f), 0.01f)
        assertEquals(120f, PairingLayout.ringSizeDp(false, 411f, 890f), 0.01f)
        assertEquals(72f, PairingLayout.ringSizeDp(false, 360f, 500f), 0.01f)
    }

    @Test
    fun theCountdownAlwaysFitsInsideTheRing() {
        for (ring in listOf(72f, 96f, 120f)) {
            assertTrue("ring $ring", PairingLayout.countdownWidthDp(ring) <= PairingLayout.innerDiameterDp(ring))
        }
    }
}
