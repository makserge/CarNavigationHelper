package com.smsoft.carnavigationhelper.vehicle

import com.smsoft.carnavigationhelper.vehicle.ui.DtcSession
import com.smsoft.carnavigationhelper.vehicle.ui.VehicleUiModel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

// 10q: the header never says "listening, car asleep" next to "car: awake", and the Check button follows the data, not the lagging Status
class VehicleHeaderConsistencyTest {
    private fun status(adapter: AdapterState, car: CarState) =
        AdapterStatus(adapter.value, 1, car.value, 0, 12_000, 100, 0, 0, 0)

    private fun sig(receivedAt: Long, state: QualityState = QualityState.VALID, lost: Boolean = false) =
        SignalState(SignalIds.SOC_DISPLAY, state, QualitySource.UDS, 0, 80.0, 0L, receivedAt, linkLost = lost)

    @Test
    fun aCarThatAnswersIsAwakeWhateverTheStatusSays() {
        val s = status(AdapterState.LISTEN_ONLY_ASLEEP, CarState.ASLEEP)
        assertEquals(CarState.AWAKE_PARKED.value, VehicleUiModel.shownCarState(s, true))
        assertEquals(AdapterState.CAR_AWAKE_PASSIVE.value, VehicleUiModel.shownAdapterState(s, true))
        // without data the status is shown as it is
        assertEquals(CarState.ASLEEP.value, VehicleUiModel.shownCarState(s, false))
        assertEquals(AdapterState.LISTEN_ONLY_ASLEEP.value, VehicleUiModel.shownAdapterState(s, false))
    }

    @Test
    fun anAwakeCarStateNeverShowsListeningCarAsleep() {
        val s = status(AdapterState.LISTEN_ONLY_ASLEEP, CarState.AWAKE_PARKED)
        assertEquals(AdapterState.CAR_AWAKE_PASSIVE.value, VehicleUiModel.shownAdapterState(s, false))
        assertEquals(CarState.AWAKE_PARKED.value, VehicleUiModel.shownCarState(s, false))
        // real states are kept
        val driving = status(AdapterState.ACTIVE_POLLING, CarState.READY_DRIVING)
        assertEquals(AdapterState.ACTIVE_POLLING.value, VehicleUiModel.shownAdapterState(driving, true))
        assertEquals(CarState.READY_DRIVING.value, VehicleUiModel.shownCarState(driving, true))
    }

    @Test
    fun dataFreshnessDecidesAwakeByData() {
        val now = 100_000L
        assertTrue(VehicleUiModel.carAwakeByData(mapOf(1 to sig(now - 5_000)), now))
        assertFalse(VehicleUiModel.carAwakeByData(mapOf(1 to sig(now - VehicleUiModel.DATA_FRESH_MS - 1)), now))
        assertFalse(VehicleUiModel.carAwakeByData(mapOf(1 to sig(now - 1_000, QualityState.STALE)), now))
        assertFalse(VehicleUiModel.carAwakeByData(mapOf(1 to sig(now - 1_000, lost = true)), now))
        assertFalse(VehicleUiModel.carAwakeByData(emptyMap(), now))
    }

    @Test
    fun theCheckButtonFollowsTheDataNotTheLaggingStatus() {
        val info = DeviceInfo(1, 0, 0, 1, 0, 0, 1, "A1B2C3D4E5F6", 1, false, VehicleProtocol.CAP_CELL_BLOCK)
        val asleep = status(AdapterState.LISTEN_ONLY_ASLEEP, CarState.ASLEEP)
        assertFalse(VehicleUiModel.canCheck(LinkState.CONNECTED, info, asleep, CellCheckState.Idle, false))
        assertTrue(VehicleUiModel.canCheck(LinkState.CONNECTED, info, asleep, CellCheckState.Idle, true))
    }

    @Test
    fun aSwitchThatEndedWithoutAnswerIsShownAsBusy() {
        // the screen shows the "adapter busy or car asleep, try again" text for noAnswer too (same branch as busy)
        val session = DtcSession { }
        val id = session.request(0)!!
        session.onTimeout(id)
        assertTrue(session.ui.noAnswer)
        assertFalse(session.ui.waiting)
    }
}
