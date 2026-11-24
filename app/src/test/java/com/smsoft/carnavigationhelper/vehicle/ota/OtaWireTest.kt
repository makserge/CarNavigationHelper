package com.smsoft.carnavigationhelper.vehicle.ota

import com.smsoft.carnavigationhelper.vehicle.AdapterChoice
import com.smsoft.carnavigationhelper.vehicle.CarState
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.zip.CRC32

class OtaWireTest {
    @Test
    fun chunkMaxFollowsTheMtu() {
        assertEquals(234, OtaLimits.chunkMax(247))
        assertEquals(234, OtaLimits.chunkMax(512)) // capped by the 244 byte ATT payload
        assertEquals(183, OtaLimits.chunkMax(196))
    }

    @Test
    fun effectiveChunkIsTheSmallerOfTheDeviceValueAndTheMtu() {
        // the firmware always reports 234 (CN_OTA_CHUNK_MAX)
        assertEquals(234, OtaLimits.effectiveChunk(234, 247))
        assertEquals(187, OtaLimits.effectiveChunk(234, 200))
        assertEquals(183, OtaLimits.effectiveChunk(234, 196))
        assertEquals(100, OtaLimits.effectiveChunk(100, 247))
        assertEquals(234, OtaLimits.effectiveChunk(500, 517))
        assertEquals(0, OtaLimits.effectiveChunk(234, 10))
    }

    @Test
    fun failedMtuExchangeIsUsableOnlyWithAGoodCurrentMtu() {
        assertTrue(OtaLimits.mtuUsableAfterFailedExchange(247, authFailure = false))
        assertTrue(OtaLimits.mtuUsableAfterFailedExchange(196, authFailure = false))
        assertFalse(OtaLimits.mtuUsableAfterFailedExchange(23, authFailure = false))
        assertFalse(OtaLimits.mtuUsableAfterFailedExchange(247, authFailure = true))
    }

    @Test
    fun controlWriteStatusesKeepLocalErrorsApart() {
        for (att in listOf(OtaWrite.OK, OtaWrite.NOT_SECURE, OtaWrite.MALFORMED, OtaWrite.NOT_SUBSCRIBED, OtaWrite.BUSY)) {
            assertEquals(att, OtaWrite.fromAttStatus(att, authFailure = false))
        }
        assertEquals(OtaWrite.LOCAL_ERROR, OtaWrite.fromAttStatus(133, authFailure = false)) // GATT_ERROR of the stack
        assertEquals(OtaWrite.LOCAL_ERROR, OtaWrite.fromAttStatus(0x101, authFailure = false))
        assertEquals(OtaWrite.NOT_SECURE, OtaWrite.fromAttStatus(15, authFailure = true))
        // local values never collide with ATT values
        for (local in listOf(OtaWrite.LINK_LOST, OtaWrite.LOCAL_BUSY, OtaWrite.LOCAL_ERROR)) assertTrue(local < 0)
    }

    @Test
    fun infoCarriesNextSeqOfContractV2() {
        val i = OtaInfo(1, OtaInfo.FLAG_SESSION, 2, 0, 600, 1, 1, 1, 4680, 0xF1, 0, nextSeq = 20)
        val b = OtaInfo.build(i)
        assertEquals(20, b[26].toInt() and 0xFF)
        assertEquals(0, b[27].toInt() and 0xFF)
        val parsed = OtaInfo.parse(b)!!
        assertEquals(20, parsed.nextSeq)
        assertEquals(20, parsed.knownNextSeq)
        // a v1 device: 0 there, unknown unless at offset 0
        assertNull(i.copy(nextSeq = 0).knownNextSeq)
        assertEquals(0, i.copy(nextSeq = 0, nextOffset = 0).knownNextSeq)
        // the same in a STATUS notification
        val st = OtaNotification.parse(OtaNotification.status(i)) as OtaNotification.Status
        assertEquals(20, st.info.nextSeq)
    }

    @Test
    fun chunkLayoutAndCrc() {
        val img = PackageBuilder.image(500)
        val c = OtaCommands.chunk(seq = 0x1234, offset = 100, image = img, len = 50)
        assertEquals(60, c.size)
        assertEquals(0x34, c[0].toInt() and 0xFF)
        assertEquals(0x12, c[1].toInt() and 0xFF)
        assertEquals(100, c[2].toInt() and 0xFF)
        val crc = CRC32().apply { update(img, 100, 50) }.value
        val got = (c[6].toLong() and 0xFF) or ((c[7].toLong() and 0xFF) shl 8) or ((c[8].toLong() and 0xFF) shl 16) or ((c[9].toLong() and 0xFF) shl 24)
        assertEquals(crc, got)
        assertArrayEquals(img.copyOfRange(100, 150), c.copyOfRange(10, 60))
    }

    @Test
    fun crc32MatchesTheKnownCheckValue() {
        // zlib crc32("123456789") = 0xCBF43926
        assertEquals(0xCBF43926L, OtaCommands.crc32("123456789".toByteArray()))
    }

    @Test
    fun contractVectorChunkMatchesTheDocument() {
        val pkg = (OtaPackageParser.parse(PackageBuilder.CONTRACT_VECTOR) as OtaParse.Ok).pkg
        val chunk = OtaCommands.chunk(0, 0, pkg.image, 64)
        assertEquals(74, chunk.size)
        assertEquals(0L, (chunk[0].toLong() and 0xFF) or (chunk[1].toLong() and 0xFF))
    }

    @Test
    fun infoRoundTrip() {
        val i = OtaInfo(1, 0b011011, 2, 0x0103, 600, 1, 7, 5, 4096, 0xF1, 0)
        val parsed = OtaInfo.parse(OtaInfo.build(i))!!
        assertEquals(i, parsed)
        assertTrue(parsed.windowOpen)
        assertTrue(parsed.session)
        assertFalse(parsed.pendingVerify)
        assertTrue(parsed.keys)
        assertTrue(parsed.interlockOk)
        assertFalse(parsed.mock)
        assertEquals(OtaState.RECEIVING, parsed.state)
        assertEquals(7L, parsed.minAcceptable)
        assertEquals(28, OtaInfo.build(i).size)
    }

    @Test
    fun infoRejectsShortAndUnknownVersion() {
        assertNull(OtaInfo.parse(ByteArray(27)))
        assertNull(OtaInfo.parse(ByteArray(28))) // info_version 0
    }

    @Test
    fun notificationsParseLikeTheContract() {
        val resp = OtaNotification.parse(OtaNotification.resp(1, 0, 2, 0, 4096, 18, 234, 8192)) as OtaNotification.Resp
        assertEquals(OtaOp.BEGIN, resp.op)
        assertEquals(4096L, resp.nextOffset)
        assertEquals(18, resp.nextSeq)
        assertEquals(234, resp.chunkMax)
        assertEquals(8192, resp.windowBytes)
        assertEquals(16, OtaNotification.resp(1, 0, 2, 0, 0, 0, 234, 8192).size)

        // The document example: ACK 82 02 40000000 0100
        val ack = OtaNotification.parse(byteArrayOf(0x82.toByte(), 2, 0x40, 0, 0, 0, 1, 0)) as OtaNotification.Ack
        assertEquals(64L, ack.nextOffset)
        assertEquals(1, ack.nextSeq)

        val nak = OtaNotification.parse(OtaNotification.nak(2, OtaErr.CHUNK_GAP, 8192, 40)) as OtaNotification.Nak
        assertEquals(OtaErr.CHUNK_GAP, nak.err)
        assertEquals(8192L, nak.nextOffset)
        assertEquals(10, OtaNotification.nak(2, 0, 0, 0).size)

        val ev = OtaNotification.parse(OtaNotification.event(0, OtaErr.BUS_ACTIVE, 0)) as OtaNotification.Event
        assertEquals(OtaErr.BUS_ACTIVE, ev.err)
        assertEquals(8, OtaNotification.event(0, 0, 0).size)

        val info = OtaInfo(1, 1, 1, 0, 0, 1, 1, 1, 0, 0, 0)
        val st = OtaNotification.parse(OtaNotification.status(info)) as OtaNotification.Status
        assertEquals(info, st.info)
        assertEquals(29, OtaNotification.status(info).size)
    }

    @Test
    fun badNotificationsAreIgnored() {
        assertNull(OtaNotification.parse(ByteArray(0)))
        assertNull(OtaNotification.parse(byteArrayOf(0x42, 1, 2)))
        assertNull(OtaNotification.parse(byteArrayOf(0x81.toByte(), 1)))
        assertNull(OtaNotification.parse(byteArrayOf(0x84.toByte(), 1, 2)))
    }

    @Test
    fun errorCodesMapToProblems() {
        val expected = mapOf(
            OtaErr.WINDOW_CLOSED to OtaProblem.WINDOW_CLOSED,
            OtaErr.LINK_NOT_SECURE to OtaProblem.LINK_NOT_SECURE,
            OtaErr.BUS_ACTIVE to OtaProblem.BUS_ACTIVE,
            OtaErr.V12_RUNNING to OtaProblem.V12_RUNNING,
            OtaErr.V12_LOW to OtaProblem.V12_LOW,
            OtaErr.BUSY to OtaProblem.BUSY,
            OtaErr.NO_KEYS to OtaProblem.NO_KEYS,
            OtaErr.BAD_LENGTH to OtaProblem.MTU_TOO_SMALL,
            OtaErr.HDR_MAGIC to OtaProblem.PACKAGE_REJECTED,
            OtaErr.HDR_FORMAT to OtaProblem.PACKAGE_REJECTED,
            OtaErr.HDR_BOARD to OtaProblem.BOARD_MISMATCH,
            OtaErr.HDR_SIZE to OtaProblem.PACKAGE_REJECTED,
            OtaErr.HDR_FIELDS to OtaProblem.PACKAGE_REJECTED,
            OtaErr.TX_ENABLED to OtaProblem.TX_ENABLED,
            OtaErr.DOWNGRADE to OtaProblem.NOT_NEWER,
            OtaErr.KEY_UNKNOWN to OtaProblem.KEY_UNKNOWN,
            OtaErr.SIGNATURE to OtaProblem.SIGNATURE,
            OtaErr.CHUNK_GAP to OtaProblem.TRANSFER_ERROR,
            OtaErr.CHUNK_CRC to OtaProblem.TRANSFER_ERROR,
            OtaErr.CHUNK_SEQ to OtaProblem.TRANSFER_ERROR,
            OtaErr.CHUNK_OVERSIZE to OtaProblem.TRANSFER_ERROR,
            OtaErr.CHUNK_LEN to OtaProblem.CHUNK_SIZE,
            OtaErr.INCOMPLETE to OtaProblem.TRANSFER_ERROR,
            OtaErr.HASH to OtaProblem.HASH,
            OtaErr.FWINFO to OtaProblem.FWINFO,
            OtaErr.FLASH to OtaProblem.FLASH,
            OtaErr.TIMEOUT_IDLE to OtaProblem.TIMEOUT_IDLE,
            OtaErr.TIMEOUT_TOTAL to OtaProblem.TIMEOUT_TOTAL,
            OtaErr.ABORTED to OtaProblem.DEVICE_ABORTED,
            OtaErr.BAD_STATE to OtaProblem.BAD_STATE,
            OtaErr.BAD_OPCODE to OtaProblem.DEVICE_ERROR,
            0x7777 to OtaProblem.DEVICE_ERROR,
        )
        for ((code, problem) in expected) assertEquals("code 0x" + code.toString(16), problem, OtaProblem.fromCode(code))
    }

    @Test
    fun preflightFollowsTheInfo() {
        val header = (OtaPackageParser.parse(PackageBuilder.CONTRACT_VECTOR) as OtaParse.Ok).pkg.header // board 1, version 2
        val ok = OtaInfo(1, OtaInfo.FLAG_WINDOW_OPEN or OtaInfo.FLAG_KEYS or OtaInfo.FLAG_INTERLOCK_OK, 1, 0, 600, 1, 1, 1, 0, 0xF1, 0)
        assertNull(OtaPreflight.check(ok, header))
        assertEquals(OtaProblem.BOARD_MISMATCH, OtaPreflight.check(ok.copy(boardId = 2), header))
        assertEquals(OtaProblem.WINDOW_CLOSED, OtaPreflight.check(ok.copy(flags = ok.flags and OtaInfo.FLAG_WINDOW_OPEN.inv()), header))
        assertEquals(OtaProblem.WINDOW_CLOSED, OtaPreflight.check(ok.copy(stateRaw = 0), header))
        assertEquals(OtaProblem.NO_KEYS, OtaPreflight.check(ok.copy(flags = ok.flags and OtaInfo.FLAG_KEYS.inv()), header))
        assertEquals(OtaProblem.NOT_NEWER, OtaPreflight.check(ok.copy(runningVersion = 2), header))
        assertEquals(OtaProblem.NOT_NEWER, OtaPreflight.check(ok.copy(minVersion = 5), header)) // anti-rollback floor
        assertEquals(OtaProblem.INTERLOCK, OtaPreflight.check(ok.copy(flags = ok.flags and OtaInfo.FLAG_INTERLOCK_OK.inv()), header))
        assertEquals(OtaProblem.BAD_STATE, OtaPreflight.check(ok.copy(stateRaw = 5), header))
        // a paused session is resumed, not refused
        assertNull(OtaPreflight.check(ok.copy(stateRaw = 3), header))
    }

    @Test
    fun rateMeterAndEta() {
        val m = RateMeter(windowMs = 5_000)
        assertEquals(0, m.bytesPerSec())
        m.add(0, 0)
        m.add(1_000, 4_096)
        m.add(2_000, 8_192)
        assertEquals(4_096, m.bytesPerSec())
        assertEquals(3L, m.etaSec(12_288))
        assertEquals(4L, m.etaSec(12_289))
        m.reset()
        assertNull(m.etaSec(100))
    }

    private fun inputs(
        choice: AdapterChoice = AdapterChoice.REAL, paired: Boolean = true, navigating: Boolean = false, car: CarState? = CarState.ASLEEP,
        info: OtaInfo? = goodInfo(), running: Boolean = false, selected: OtaPackageEntry? = entry(), confirmed: Boolean = true,
    ) = OtaStartInputs(choice, paired, navigating, car, info, running, selected, confirmed)

    private fun goodInfo() = OtaInfo(1, OtaInfo.FLAG_WINDOW_OPEN or OtaInfo.FLAG_KEYS or OtaInfo.FLAG_INTERLOCK_OK, 1, 0, 600, 1, 1, 1, 0, 0xF1, 0)

    private fun entry(problem: OtaPackageProblem? = null, version: Long = 2): OtaPackageEntry {
        val h = (OtaPackageParser.parse(PackageBuilder.CONTRACT_VECTOR) as OtaParse.Ok).pkg.header.copy(fwVersion = version)
        return OtaPackageEntry(java.io.File("a.cnota"), OtaSource.INTERNAL, 256, h, problem)
    }

    @Test
    fun startRulesInOrder() {
        assertNull(OtaStartRules.blocker(inputs()))
        assertEquals(OtaBlocker.MOCK_ADAPTER, OtaStartRules.blocker(inputs(choice = AdapterChoice.MOCK)))
        assertEquals(OtaBlocker.NOT_PAIRED, OtaStartRules.blocker(inputs(paired = false)))
        assertEquals(OtaBlocker.NAVIGATING, OtaStartRules.blocker(inputs(navigating = true)))
        assertEquals(OtaBlocker.CAR_ACTIVE, OtaStartRules.blocker(inputs(car = CarState.READY_DRIVING)))
        assertEquals(OtaBlocker.CAR_ACTIVE, OtaStartRules.blocker(inputs(car = CarState.CHARGING_DC)))
        assertEquals(OtaBlocker.CAR_ACTIVE, OtaStartRules.blocker(inputs(car = CarState.CHARGING_AC)))
        assertEquals(OtaBlocker.NOT_CHECKED, OtaStartRules.blocker(inputs(info = null)))
        assertEquals(OtaBlocker.NO_PACKAGE, OtaStartRules.blocker(inputs(selected = null)))
        assertEquals(OtaBlocker.PACKAGE_INVALID, OtaStartRules.blocker(inputs(selected = entry(OtaPackageProblem.TRUNCATED))))
        assertEquals(OtaBlocker.ADAPTER_REFUSES, OtaStartRules.blocker(inputs(info = goodInfo().copy(runningVersion = 3))))
        assertEquals(OtaBlocker.RUNNING, OtaStartRules.blocker(inputs(running = true)))
        assertEquals(OtaBlocker.NOT_CONFIRMED, OtaStartRules.blocker(inputs(confirmed = false)))
    }

    @Test
    fun noVehicleDataNeedsOnlyTheConfirmation() {
        // no Status from the adapter: the car state is unknown, the checkbox is what counts
        assertNull(OtaStartRules.blocker(inputs(car = null)))
        assertNull(OtaStartRules.blocker(inputs(car = CarState.UNKNOWN)))
        assertEquals(OtaBlocker.NOT_CONFIRMED, OtaStartRules.blocker(inputs(car = null, confirmed = false)))
        assertTrue(OtaStartRules.noVehicleData(null))
        assertTrue(OtaStartRules.noVehicleData(CarState.UNKNOWN))
        assertFalse(OtaStartRules.noVehicleData(CarState.ASLEEP))
        assertFalse(OtaStartRules.carActive(CarState.AWAKE_PARKED))
    }

    @Test
    fun adapterProblemTextSource() {
        assertNull(OtaStartRules.adapterProblem(inputs()))
        assertEquals(OtaProblem.WINDOW_CLOSED, OtaStartRules.adapterProblem(inputs(info = goodInfo().copy(flags = 0))))
        assertNull(OtaStartRules.adapterProblem(inputs(info = null)))
    }

    @Test
    fun workerRefusesWithoutTheRealAdapterOrWhileTheCarIsActive() {
        assertNull(OtaWorkerRules.refusal(AdapterChoice.REAL, "AA", navigating = false, carState = CarState.ASLEEP))
        assertNull(OtaWorkerRules.refusal(AdapterChoice.REAL, "AA", navigating = false, carState = null))
        assertEquals(OtaProblem.NOT_PAIRED, OtaWorkerRules.refusal(AdapterChoice.MOCK, "AA", false, null))
        assertEquals(OtaProblem.NOT_PAIRED, OtaWorkerRules.refusal(AdapterChoice.REAL, null, false, null))
        assertEquals(OtaProblem.NOT_PAIRED, OtaWorkerRules.refusal(null, "AA", false, null))
        assertEquals(OtaProblem.INTERLOCK, OtaWorkerRules.refusal(AdapterChoice.REAL, "AA", true, null))
        for (c in listOf(CarState.READY_DRIVING, CarState.CHARGING_AC, CarState.CHARGING_DC)) {
            assertEquals(OtaProblem.CAR_ACTIVE, OtaWorkerRules.refusal(AdapterChoice.REAL, "AA", false, c))
        }
    }

    private class MemTokens : OtaRunGate.TokenStore {
        var live: String? = null
        override fun arm(token: String) {
            live = token
        }

        override fun take(token: String): Boolean {
            if (live != token) return false
            live = null
            return true
        }
    }

    @Test
    fun runGateAdmitsOnlyTheFirstRunOfTheUsersStart() {
        val store = MemTokens()
        store.arm("t1")
        assertTrue(OtaRunGate.admit(0, "t1", store))
        // the same work started again by WorkManager (after a stop or a killed process)
        assertFalse(OtaRunGate.admit(0, "t1", store))
        assertFalse(OtaRunGate.admit(1, "t1", store))
        // a re-run attempt is refused even with an unused token, and the token is used up by it
        store.arm("t2")
        assertFalse(OtaRunGate.admit(1, "t2", store))
        assertFalse(OtaRunGate.admit(0, "t2", store))
        // no token, or a token of an older start
        store.arm("t3")
        assertFalse(OtaRunGate.admit(0, null, store))
        assertFalse(OtaRunGate.admit(0, "t2", store))
        assertTrue(OtaRunGate.admit(0, "t3", store))
    }

    @Test
    fun mockBuildForARealAdapterIsWarned() {
        val real = goodInfo()
        val mockAdapter = goodInfo().copy(flags = goodInfo().flags or OtaInfo.FLAG_MOCK)
        val plain = entry().header!!
        val mockPkg = plain.copy(flags = OtaFormat.FLAG_MOCK_BUILD)
        assertTrue(OtaMockWarning.applies(mockPkg, real))
        assertFalse(OtaMockWarning.applies(mockPkg, mockAdapter))
        assertFalse(OtaMockWarning.applies(plain, real))
        assertFalse(OtaMockWarning.applies(mockPkg, null))
        assertFalse(OtaMockWarning.applies(null, real))
    }

    @Test
    fun versionTextUsesTheKnownPackageString() {
        assertEquals("0.2.0-test (2)", OtaVersionText.of(2, listOf(entry())))
        assertEquals("9", OtaVersionText.of(9, listOf(entry())))
    }
}
