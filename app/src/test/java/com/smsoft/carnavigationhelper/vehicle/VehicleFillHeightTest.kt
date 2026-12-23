package com.smsoft.carnavigationhelper.vehicle

import com.smsoft.carnavigationhelper.vehicle.ui.FitTab
import com.smsoft.carnavigationhelper.vehicle.ui.TileDensity
import com.smsoft.carnavigationhelper.vehicle.ui.VehicleFit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

// 2026-12-16: the cards fill the viewport height (no empty strip under the last row) on the box (1354x666 px at 238 dpi)
class VehicleFillHeightTest {
    private val px = VehicleFit.BOX_PX_PER_DP
    // free height of the tab body on the box: usable height minus the content padding
    private val avail = VehicleFit.BOX_USABLE_PX - 2 * VehicleFit.px(VehicleFit.CONTENT_PAD, px)

    @Test
    fun everyWideTabEndsAtMostOneRowShareFromTheBottomAndNeverOverflows() {
        for (tab in listOf(FitTab.CAR, FitTab.CHARGE, FitTab.BATTERY)) {
            val fit = VehicleFit.pick(tab, true, avail, px)
            assertTrue("$tab fits on the box", !fit.scrolls)
            val extra = VehicleFit.extraPerRowPx(tab, true, fit.density, avail, px)
            val rows = VehicleFit.stretchRows(tab, true)
            val used = VehicleFit.bodyPx(tab, true, fit.density, px) + rows * extra
            assertTrue("$tab does not overflow", used <= avail)
            assertTrue("$tab gap at the bottom under $rows px", avail - used < rows)
        }
    }

    @Test
    fun theCarTabGainsRealHeightOnTheBox() {
        val extra = VehicleFit.extraPerRowPx(FitTab.CAR, true, TileDensity.NORMAL, avail, px)
        assertTrue("extra px per row $extra", extra >= 10)
    }

    @Test
    fun aTabThatDoesNotFitGetsNoExtraAndScrolls() {
        assertEquals(0, VehicleFit.extraPerRowPx(FitTab.CAR, true, TileDensity.NORMAL, 100, px))
    }

    @Test
    fun cellsAndPhoneAreNotStretched() {
        assertEquals(0, VehicleFit.extraPerRowPx(FitTab.CELLS, true, TileDensity.NORMAL, avail, px))
        assertEquals(0, VehicleFit.extraPerRowPx(FitTab.CAR, false, TileDensity.NORMAL, avail * 3, px))
    }

    @Test
    fun theExtraIsSharedEvenlyAndFloored() {
        // 4 car rows: 10 free px -> 2 per row (8 used), never more than the free height
        val body = VehicleFit.bodyPx(FitTab.CAR, true, TileDensity.NORMAL, px)
        assertEquals(2, VehicleFit.extraPerRowPx(FitTab.CAR, true, TileDensity.NORMAL, body + 10, px))
    }
}
