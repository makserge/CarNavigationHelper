package com.smsoft.carnavigationhelper.trips

import com.smsoft.carnavigationhelper.nav.LocationFix
import com.smsoft.carnavigationhelper.nav.RoutePoint
import com.smsoft.carnavigationhelper.vehicle.AdapterChoice
import com.smsoft.carnavigationhelper.vehicle.AdapterStatus
import com.smsoft.carnavigationhelper.vehicle.CarState
import com.smsoft.carnavigationhelper.vehicle.CellBlockState
import com.smsoft.carnavigationhelper.vehicle.ControlCommand
import com.smsoft.carnavigationhelper.vehicle.DeviceInfo
import com.smsoft.carnavigationhelper.vehicle.LinkIssue
import com.smsoft.carnavigationhelper.vehicle.LinkState
import com.smsoft.carnavigationhelper.vehicle.MockControl
import com.smsoft.carnavigationhelper.vehicle.QualitySource
import com.smsoft.carnavigationhelper.vehicle.QualityState
import com.smsoft.carnavigationhelper.vehicle.SignalIds
import com.smsoft.carnavigationhelper.vehicle.SignalState
import com.smsoft.carnavigationhelper.vehicle.VehicleClock
import com.smsoft.carnavigationhelper.vehicle.VehicleLink
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import kotlinx.coroutines.cancel
import org.junit.Test

class VehicleTripEnergySourceTest {
    private class FakeLink : VehicleLink {
        override val source = MutableStateFlow(AdapterChoice.REAL)
        override val dataIsMock = MutableStateFlow(false)
        override val connectionState = MutableStateFlow(LinkState.CONNECTED)
        override val issue = MutableStateFlow<LinkIssue?>(null)
        override val status = MutableStateFlow<AdapterStatus?>(null)
        override val deviceInfo = MutableStateFlow<DeviceInfo?>(null)
        override val signals = MutableStateFlow<Map<Int, SignalState>>(emptyMap())
        override val cellBlock: StateFlow<CellBlockState> = MutableStateFlow(CellBlockState.Idle)
        override val mock: MockControl? = null
        override fun connect() {}
        override fun disconnect() {}
        override fun requestCellBlock() {}
        override fun send(command: ControlCommand) {}
    }

    private val link = FakeLink()
    private var now = 1_000_000L
    private val clock = VehicleClock { now }
    private val source = VehicleTripEnergySource(link, clock)

    private fun sig(
        id: Int,
        value: Double?,
        src: QualitySource = QualitySource.UDS,
        state: QualityState = QualityState.VALID,
        mockFrame: Boolean = false,
    ) = SignalState(id, state, src, 0, value, 0L, now, mockFrame)

    private fun put(vararg s: SignalState) {
        link.signals.value = link.signals.value + s.associateBy { it.id }
    }

    private fun putAll(soc: Double = 80.0, outWh: Double = 10_000.0, inWh: Double = 2_000.0) = put(
        sig(SignalIds.SOC_DISPLAY, soc),
        sig(SignalIds.ODOMETER, 1000.0),
        sig(SignalIds.OUTSIDE_TEMP, 12.0),
        sig(SignalIds.ENERGY_OUT_TOTAL, outWh),
        sig(SignalIds.ENERGY_IN_TOTAL, inWh),
    )

    @Test
    fun liveRealDataGivesFields() {
        putAll()
        val s = source.snapshot()!!
        assertEquals(80.0, s.socPercent!!, 1e-9)
        assertEquals(1000.0, s.odometerKm!!, 1e-9)
        assertEquals(12.0, s.outsideTempC!!, 1e-9)
        assertEquals(8.0, s.energyCounterKwh!!, 1e-9)
        assertEquals(58.0, s.batteryKwh!!, 1e-9)
    }

    @Test
    fun staleDataGivesNull() {
        putAll()
        now += 600_000
        assertNull(source.snapshot())
    }

    @Test
    fun staleQualityAndLinkLostAreLeftOut() {
        putAll()
        put(sig(SignalIds.SOC_DISPLAY, 80.0, state = QualityState.STALE))
        link.signals.value = link.signals.value +
            (SignalIds.ODOMETER to link.signals.value[SignalIds.ODOMETER]!!.copy(linkLost = true))
        val s = source.snapshot()!!
        assertNull(s.socPercent)
        assertNull(s.odometerKm)
        assertNotNull(s.outsideTempC)
    }

    @Test
    fun missingDataGivesNull() {
        assertNull(source.snapshot())
    }

    @Test
    fun mockGivesNull() {
        putAll()
        link.dataIsMock.value = true
        assertNull(source.snapshot())
        link.dataIsMock.value = false
        link.source.value = AdapterChoice.MOCK
        assertNull(source.snapshot())
    }

    @Test
    fun mockRecordOrFrameIsDropped() {
        putAll()
        put(sig(SignalIds.SOC_DISPLAY, 80.0, src = QualitySource.MOCK), sig(SignalIds.ODOMETER, 5.0, mockFrame = true))
        val s = source.snapshot()!!
        assertNull(s.socPercent)
        assertNull(s.odometerKm)
    }

    @Test
    fun outOfRangeValuesAreDropped() {
        put(sig(SignalIds.SOC_DISPLAY, 130.0), sig(SignalIds.ODOMETER, -3.0), sig(SignalIds.OUTSIDE_TEMP, 200.0))
        assertNull(source.snapshot())
        put(sig(SignalIds.OUTSIDE_TEMP, 5.0))
        val s = source.snapshot()!!
        assertNull(s.socPercent)
        assertNull(s.odometerKm)
        assertEquals(5.0, s.outsideTempC!!, 1e-9)
    }

    @Test
    fun counterNeedsBothDirections() {
        put(sig(SignalIds.SOC_DISPLAY, 50.0), sig(SignalIds.ENERGY_OUT_TOTAL, 9000.0))
        assertNull(source.snapshot()!!.energyCounterKwh)
    }

    private fun fix(sec: Int, meters: Double) =
        LocationFix(RoutePoint(48.0 + meters / 111_195.0, 10.0), 20f, 1_700_000_000_000L + sec * 1000L, 5f)

    private fun drive(r: TripRecorder, from: Int, to: Int) {
        for (s in from..to) r.onFix(fix(s, s * 25.0))
    }

    @Test
    fun energyFromCounterDifference() {
        putAll(soc = 80.0, outWh = 10_000.0, inWh = 2_000.0)
        val r = TripRecorder(energy = source)
        r.begin()
        drive(r, 0, 200)
        putAll(soc = 70.0, outWh = 11_500.0, inWh = 2_300.0) // net 1500 - 300 Wh
        val trip = r.finish()!!
        assertEquals(1.2, trip.energyKwh!!, 1e-9)
        assertEquals(80.0, trip.socStart!!, 1e-9)
        assertEquals(70.0, trip.socEnd!!, 1e-9)
    }

    @Test
    fun energyFromSocWhenNoCounter() {
        put(sig(SignalIds.SOC_DISPLAY, 80.0))
        val r = TripRecorder(energy = source)
        r.begin()
        drive(r, 0, 200)
        put(sig(SignalIds.SOC_DISPLAY, 70.0))
        assertEquals(5.8, r.finish()!!.energyKwh!!, 1e-9) // 10 % of 58 kWh
        val small = VehicleTripEnergySource(link, clock) { 77.0 }
        val r2 = TripRecorder(energy = small)
        put(sig(SignalIds.SOC_DISPLAY, 80.0))
        r2.begin()
        drive(r2, 0, 200)
        put(sig(SignalIds.SOC_DISPLAY, 70.0))
        assertEquals(7.7, r2.finish()!!.energyKwh!!, 1e-9)
    }

    @Test
    fun mockTripCarriesNoEnergyFields() {
        putAll()
        link.dataIsMock.value = true
        val r = TripRecorder(energy = source)
        r.begin()
        drive(r, 0, 200)
        val trip = r.finish()!!
        assertNull(trip.socStart)
        assertNull(trip.socEnd)
        assertNull(trip.energyKwh)
        assertNull(trip.avgConsumptionKwhPer100Km)
        assertNull(trip.extTempC)
    }

    @Test
    fun startSnapshotRetriedWithinThirtySeconds() {
        val r = TripRecorder(energy = source)
        r.begin() // link has no data yet
        drive(r, 0, 10)
        put(sig(SignalIds.SOC_DISPLAY, 80.0))
        drive(r, 11, 200)
        put(sig(SignalIds.SOC_DISPLAY, 70.0))
        val trip = r.finish()!!
        assertEquals(80.0, trip.socStart!!, 1e-9)
        assertEquals(5.8, trip.energyKwh!!, 1e-9)
    }

    @Test
    fun startSnapshotNotRetriedAfterThirtySeconds() {
        val r = TripRecorder(energy = source)
        r.begin()
        drive(r, 0, 40)
        put(sig(SignalIds.SOC_DISPLAY, 80.0))
        drive(r, 41, 200)
        val trip = r.finish()!!
        assertNull(trip.socStart)
        assertEquals(80.0, trip.socEnd!!, 1e-9)
        assertNull(trip.energyKwh)
    }

    @Test
    fun odometerOnlyWhenBothEndsExist() {
        val r = TripRecorder(energy = source)
        r.begin()
        drive(r, 0, 200) // no start data, and none during the first 30 s
        put(sig(SignalIds.ODOMETER, 1010.0))
        val trip = r.finish()!!
        assertEquals(5000.0, trip.distanceM, 100.0) // GPS distance, not 10 km from the odometer
    }

    // ---- end of a trip while unfocused (2026-12-14): the last known SOC / odometer fill in, flagged with their age ----

    @Test
    fun endSnapshotWithLiveDataIsLiveAndNotFlagged() {
        putAll()
        val s = source.endSnapshot()!!
        assertEquals(80.0, s.socPercent!!, 1e-9)
        assertNull(s.estimatedAgeMs)
    }

    @Test
    fun endSnapshotWithoutLiveDataUsesTheLastKnownSocAndOdometerWithTheirAge() {
        putAll(soc = 64.0)
        assertNotNull(source.snapshot())                               // a live read keeps the values
        now += 5 * 60_000L                                             // CAN is silent now: everything is stale
        assertNull(source.snapshot())
        val s = source.endSnapshot()!!
        assertEquals(64.0, s.socPercent!!, 1e-9)
        assertEquals(1000.0, s.odometerKm!!, 1e-9)
        assertEquals(5 * 60_000L, s.estimatedAgeMs)
        assertNull(s.energyCounterKwh)                                  // the counter is never guessed
        assertEquals(58.0, s.batteryKwh!!, 1e-9)
    }

    @Test
    fun valuesCollectedFromTheLinkAreKeptWithoutAnySnapshot() {
        val scope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.Unconfined)
        try {
            val src = VehicleTripEnergySource(link, clock, scope)
            putAll(soc = 55.0)                                         // nobody asks for a snapshot here
            now += 3 * 60_000L
            val s = src.endSnapshot()!!
            assertEquals(55.0, s.socPercent!!, 1e-9)
            assertEquals(3 * 60_000L, s.estimatedAgeMs)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun endSnapshotNeverUsesMockAndNeverKeepsMockValues() {
        link.dataIsMock.value = true
        putAll()
        assertNull(source.endSnapshot())
        link.dataIsMock.value = false
        now += 1_000_000
        assertNull(source.endSnapshot())                                // nothing real was ever seen
    }

    @Test
    fun aVeryOldKeptValueIsNotUsed() {
        putAll()
        source.snapshot()
        now += VehicleTripEnergySource.MAX_ESTIMATE_AGE_MS + 1
        assertNull(source.endSnapshot())
    }

    private fun carState(state: CarState, flags: Int = 0) {
        link.status.value = AdapterStatus(0, 0, state.value, flags, 12_000, 0, 0, 0, 0)
    }

    @Test
    fun chargingFromTheChargeStateSignal() {
        putAll()
        assertFalse(source.snapshot()!!.charging)
        for (state in listOf(2.0, 3.0)) {
            put(sig(SignalIds.CHARGE_STATE, state))
            assertTrue(source.snapshot()!!.charging)
        }
        put(sig(SignalIds.CHARGE_STATE, 1.0))
        assertFalse(source.snapshot()!!.charging)
        put(sig(SignalIds.CHARGE_STATE, 2.0, mockFrame = true))
        assertFalse(source.snapshot()!!.charging)
        put(sig(SignalIds.CHARGE_STATE, 2.0))
        now += 600_000
        assertNull(source.snapshot())
    }

    @Test
    fun chargingFromTheCarStateOfALiveRealLink() {
        carState(CarState.CHARGING_DC)
        assertTrue(source.snapshot()!!.charging)
        carState(CarState.CHARGING_AC)
        assertTrue(source.endSnapshot()!!.charging)
        carState(CarState.CHARGING_AC, flags = AdapterStatus.FLAG_MOCK)
        assertNull(source.snapshot())
        carState(CarState.CHARGING_AC)
        link.connectionState.value = LinkState.DISCONNECTED
        assertNull(source.snapshot())
    }

    @Test
    fun aTripWithChargingHasNoEnergy() {
        putAll(soc = 40.0, outWh = 10_000.0, inWh = 2_000.0)
        val r = TripRecorder(energy = source)
        r.begin()
        drive(r, 0, 100)
        carState(CarState.CHARGING_DC)
        drive(r, 101, 120)
        carState(CarState.READY_DRIVING)
        drive(r, 121, 200)
        putAll(soc = 70.0, outWh = 11_000.0, inWh = 22_000.0)
        val trip = r.finish()!!
        assertNull(trip.energyKwh)
        assertNull(trip.avgConsumptionKwhPer100Km)
        assertEquals(40.0, trip.socStart!!, 1e-9)
        assertEquals(70.0, trip.socEnd!!, 1e-9)
    }

    @Test
    fun theStartSnapshotStaysLiveOnly() {
        putAll()
        source.snapshot()
        now += 600_000
        assertNull(source.snapshot())
    }
}
