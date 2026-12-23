package com.smsoft.carnavigationhelper.vehicle

import com.smsoft.carnavigationhelper.vehicle.ble.AdapterWire
import com.smsoft.carnavigationhelper.vehicle.ble.LockGateRefusal
import com.smsoft.carnavigationhelper.vehicle.ui.VehicleUiModel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

// The 12 V rule (pure), the charging evidence, the Status LOCK_GATE bit (byte 14 bit 0), the 0x84 handling and the texts (2026-12-14)
class LockGateTest {
    private var now = 1_000_000L
    private val rule = TwelveVoltRule { now }

    private fun sample(mv: Int, charging: Boolean = false, after: Long = 1_000L): Boolean {
        now += after
        return rule.onSample(mv, charging)
    }

    @Test
    fun theConstantsAreTheAgreedOnes() {
        assertEquals(13_700, TwelveVoltRule.LOW_MV)
        assertEquals(14_000, TwelveVoltRule.RESUME_MV)
        assertEquals(1_000, TwelveVoltRule.FALL_MV)
        assertEquals(30_000L, TwelveVoltRule.FALL_WINDOW_MS)
        assertEquals(1.0, TwelveVoltRule.CHARGING_KW, 0.0)
        assertEquals(10_000L, TwelveVoltRule.CHARGING_EVIDENCE_MS)
    }

    @Test
    fun anAwakeCarNeverTrips() {
        repeat(200) { assertFalse(sample(14_600 + it % 250)) }
    }

    @Test
    fun thePlateauAfterTheLockTrips() {
        assertFalse(sample(14_806))
        assertTrue(sample(13_253))
    }

    @Test
    fun exactlyThirteenSevenHundredIsNotLowButOneBelowIs() {
        assertFalse(sample(13_700))
        assertTrue(sample(13_699))
    }

    @Test
    fun theFallNeedsMoreThanOneVoltFromTheLastHighValueWithinThirtySeconds() {
        assertFalse(sample(14_900))
        assertFalse("exactly 1,000 mV is not more than 1,000", sample(13_900, after = 29_000))
        assertTrue("1,001 mV", sample(13_899, after = 1))
        assertFalse(sample(15_000))
        assertTrue("30 s is inside the window", sample(13_950, after = 30_000))
    }

    @Test
    fun aFallAfterTheWindowDoesNotTripAbove13Point7() {
        assertFalse(sample(15_000))
        assertFalse(sample(13_950, after = 30_001))
    }

    @Test
    fun chargingEvidenceSuppressesTheTripButKeepsTrackOfTheHighValue() {
        assertFalse(sample(14_900, charging = true))
        assertFalse(sample(13_200, charging = true))
        assertTrue(sample(13_200, charging = false))
    }

    @Test
    fun invalidReadingsDecideNothing() {
        assertFalse(sample(0))
        assertFalse(sample(0xFFFF))
        assertFalse(TwelveVoltRule.valid(0))
        assertTrue(TwelveVoltRule.valid(13_200))
    }

    @Test
    fun resumeNeedsFourteenVoltOrChargingEvidence() {
        assertFalse(TwelveVoltRule.resumeOk(13_999, false))
        assertTrue(TwelveVoltRule.resumeOk(14_000, false))
        assertTrue(TwelveVoltRule.resumeOk(13_400, true))
        assertFalse(TwelveVoltRule.resumeOk(null, false))
        assertTrue(TwelveVoltRule.resumeOk(null, true))
        assertFalse(TwelveVoltRule.resumeOk(0xFFFF, false))
    }

    // ---- charging evidence from the data store ----

    private fun hv(kw: Double, receivedAt: Long, state: QualityState = QualityState.VALID, lost: Boolean = false) =
        mapOf(SignalIds.HV_POWER to SignalState(SignalIds.HV_POWER, state, QualitySource.UDS, 0, kw, 0L, receivedAt, linkLost = lost))

    @Test
    fun chargingEvidenceNeedsOneKilowattIntoThePackWithinTenSeconds() {
        assertTrue(ChargingEvidence.fresh(hv(-1.0, 1_000), 11_000))
        assertTrue(ChargingEvidence.fresh(hv(-7.2, 1_000), 5_000))
        assertFalse("0.9 kW", ChargingEvidence.fresh(hv(-0.9, 1_000), 2_000))
        assertFalse("out of the pack (driving)", ChargingEvidence.fresh(hv(8.0, 1_000), 2_000))
        assertFalse("11 s old", ChargingEvidence.fresh(hv(-7.2, 1_000), 12_000))
        assertFalse(ChargingEvidence.fresh(hv(-7.2, 1_000, QualityState.STALE), 2_000))
        assertFalse(ChargingEvidence.fresh(hv(-7.2, 1_000, lost = true), 2_000))
        assertFalse(ChargingEvidence.fresh(emptyMap(), 2_000))
    }

    // ---- Status byte 14 bit 0 ----

    private fun statusBytes(b14: Int): ByteArray {
        val b = StatusCodec.build(AdapterStatus(2, 1, 1, 0, 14_000, 100, 0, 1, 0))
        b[14] = b14.toByte()
        return b
    }

    @Test
    fun statusByte14Bit0IsTheLockGate() {
        assertFalse(StatusCodec.parse(statusBytes(0))!!.lockGate)
        assertTrue(StatusCodec.parse(statusBytes(1))!!.lockGate)
        assertFalse("other bits are not the gate", StatusCodec.parse(statusBytes(0xFE))!!.lockGate)
        assertTrue(StatusCodec.parse(statusBytes(0xFF))!!.lockGate)
        assertEquals(1, StatusCodec.parse(statusBytes(1))!!.lockFlags)
    }

    @Test
    fun theStatusKeepsItsOtherFieldsAndRoundTripsTheBit() {
        val s = AdapterStatus(2, 1, 1, 33, 13_253, 3379, 0x0123, 1, 7, lockFlags = 1)
        val back = StatusCodec.parse(StatusCodec.build(s))!!
        assertEquals(s, back)
        assertEquals(16, StatusCodec.build(s).size)
        assertEquals(13_253, back.v12mV)
    }

    // ---- 0x84 handling ----

    @Test
    fun a0x84WithTheGateBitIsTheGateNotBusy() {
        val gated = AdapterStatus(2, 1, 1, 0, 13_253, 1, 0, 0, 0, lockFlags = 1)
        val open = AdapterStatus(2, 1, 1, 0, 14_800, 1, 0, 0, 0)
        assertTrue(LockGateRefusal.isGate(AdapterWire.ERR_NOT_ALLOWED_NOW, gated))
        assertFalse(LockGateRefusal.isGate(AdapterWire.ERR_NOT_ALLOWED_NOW, open))
        assertFalse(LockGateRefusal.isGate(AdapterWire.ERR_NOT_ALLOWED_NOW, null))
        assertFalse("0x83 is the rate limit", LockGateRefusal.isGate(0x83, gated))
    }

    // ---- texts ----

    @Test
    fun lockedOrAsleepComesFromTheBitOrFromALow12VoltAndOnlyWhileSilenced() {
        val bit = AdapterStatus(2, 1, 1, 0, 14_800, 1, 0, 0, 0, lockFlags = 1)
        val low = AdapterStatus(2, 1, 1, 0, 13_253, 1, 0, 0, 0)
        val ok = AdapterStatus(2, 1, 1, 0, 14_800, 1, 0, 0, 0)
        val fault = AdapterStatus(2, 1, 1, 0, 0, 1, 0, 0, 0)
        assertTrue(VehicleUiModel.lockedOrAsleep(bit, true))
        assertTrue(VehicleUiModel.lockedOrAsleep(low, true))
        assertFalse(VehicleUiModel.lockedOrAsleep(ok, true))
        assertFalse(VehicleUiModel.lockedOrAsleep(fault, true))
        assertFalse(VehicleUiModel.lockedOrAsleep(low, false))
        assertFalse(VehicleUiModel.lockedOrAsleep(null, true))
    }

    private fun strings(dir: String): Map<String, String> {
        var d: File? = File("").absoluteFile
        var res: File? = null
        while (d != null && res == null) {
            for (c in listOf("app/src/main/res/$dir", "src/main/res/$dir")) File(d, c).let { if (it.isDirectory) res = it }
            d = d.parentFile
        }
        val map = HashMap<String, String>()
        val re = Regex("<string name=\"([^\"]+)\"[^>]*>(.*?)</string>", RegexOption.DOT_MATCHES_ALL)
        res!!.listFiles { f -> f.name.endsWith(".xml") }!!.forEach { f -> re.findAll(f.readText()).forEach { map[it.groupValues[1]] = it.groupValues[2] } }
        return map
    }

    @Test
    fun theLockedAndRefreshTextsExistInBothLanguages() {
        val en = strings("values")
        val de = strings("values-de")
        assertEquals("Car locked or asleep (12 V low) – tap to retry", en["vehicle_paused_locked"])
        assertEquals("Tap to refresh", en["vehicle_tap_refresh"])
        for (k in listOf("vehicle_paused_locked", "vehicle_tap_refresh", "vehicle_retry", "vehicle_status_short")) {
            assertTrue("de $k", !de[k].isNullOrBlank())
            assertTrue("en $k", !en[k].isNullOrBlank())
        }
    }
}
