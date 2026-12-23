package com.smsoft.carnavigationhelper.vehicle

import com.smsoft.carnavigationhelper.vehicle.ui.VehicleUiModel
import com.smsoft.carnavigationhelper.vehicle.ui.VehicleUiState
import org.junit.Assert.assertEquals
import org.junit.Test

// The "Last error" line (e.g. BLE authentication failed after a pairing) goes away once the link is up and data flows
class VehicleLastErrorTest {
    private val none = mapOf(1 to VehicleUiModel.display(emptyMap(), 1))
    private val flowing = mapOf(1 to VehicleUiModel.display(emptyMap(), 1).copy(received = true))
    private val auth = ErrorCodes.BLE_AUTH_FAILURE

    @Test
    fun theErrorStaysWhileNotConnectedOrWithoutData() {
        assertEquals(auth, VehicleUiModel.shownLastError(LinkState.DISCONNECTED, auth, flowing))
        assertEquals(auth, VehicleUiModel.shownLastError(LinkState.CONNECTED, auth, none))
        assertEquals(auth, VehicleUiModel.shownLastError(LinkState.CONNECTED, auth, emptyMap()))
    }

    @Test
    fun theErrorIsClearedOnceConnectedAndDataFlows() {
        assertEquals(0, VehicleUiModel.shownLastError(LinkState.CONNECTED, auth, flowing))
        assertEquals(0, VehicleUiModel.shownLastError(LinkState.CONNECTED, 0, flowing))
    }

    @Test
    fun theUiStateUsesIt() {
        // no status at all: nothing to show
        assertEquals(0, VehicleUiState().shownLastError)
    }
}
