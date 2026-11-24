package com.smsoft.carnavigationhelper.vehicle

import com.smsoft.carnavigationhelper.vehicle.ui.VehicleUiModel
import com.smsoft.carnavigationhelper.vehicle.ui.VehicleUiState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

// Regression: opening "Vehicle dashboard" crashed with NoSuchElementException "Key 1 is missing in the map" because the
// first frame draws the empty initial state
class VehicleDashboardStateTest {
    // Every signal the dashboard tiles read
    private val dashboardIds = listOf(
        SignalIds.SOC_DISPLAY, SignalIds.SOC_BMS, SignalIds.HV_POWER, SignalIds.HV_TEMP_MIN, SignalIds.HV_TEMP_MAX,
        SignalIds.CELL_V_MIN, SignalIds.CELL_V_MAX, SignalIds.CELL_V_DELTA, SignalIds.V12_CAR, SignalIds.V12_SOC_EST,
        SignalIds.SPEED, SignalIds.OUTSIDE_TEMP, SignalIds.ODOMETER, SignalIds.RANGE_REMAINING, SignalIds.CHARGE_STATE,
        SignalIds.CHARGE_POWER,
    )

    @Test
    fun theInitialStateHasNoSignalsAndEveryTileStillGetsADisplay() {
        val initial = VehicleUiState()
        assertTrue(initial.signals.isEmpty())
        for (id in dashboardIds) {
            val d = VehicleUiModel.display(initial.signals, id)
            assertEquals(id, d.id)
            assertNull(d.text)
            assertEquals(Freshness.UNAVAILABLE, d.freshness)
        }
    }

    @Test
    fun everyDashboardSignalIsInTheCatalogue() {
        val shown = VehicleUiModel.displays(emptyMap(), null, 0L)
        for (id in dashboardIds) assertTrue("signal $id", id in shown)
    }

    @Test
    fun aKnownSignalIsReturnedAsIs() {
        val shown = VehicleUiModel.displays(emptyMap(), null, 0L)
        assertEquals(shown.getValue(SignalIds.SPEED), VehicleUiModel.display(shown, SignalIds.SPEED))
    }
}
