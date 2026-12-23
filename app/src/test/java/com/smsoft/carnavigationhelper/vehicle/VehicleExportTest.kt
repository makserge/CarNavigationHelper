package com.smsoft.carnavigationhelper.vehicle

import com.smsoft.carnavigationhelper.data.wifi.WifiGate
import com.smsoft.carnavigationhelper.vehicle.export.HomeWifiRules
import com.smsoft.carnavigationhelper.vehicle.export.HttpVehicleApi
import com.smsoft.carnavigationhelper.vehicle.export.VehicleApi
import com.smsoft.carnavigationhelper.vehicle.export.VehicleApiResult
import com.smsoft.carnavigationhelper.vehicle.export.VehicleExportKeys
import com.smsoft.carnavigationhelper.vehicle.export.VehicleSampleQueue
import com.smsoft.carnavigationhelper.vehicle.export.VehicleSampleUploader
import com.smsoft.carnavigationhelper.vehicle.export.VehicleSampler
import com.smsoft.carnavigationhelper.vehicle.export.VehicleUploadOutcome
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.time.Instant

class VehicleExportTest {
    private lateinit var dir: File
    private var wall = Instant.parse("2026-12-16T08:00:00Z").toEpochMilli()
    private val dropped = ArrayList<String>()

    @Before
    fun setUp() {
        dir = Files.createTempDirectory("veh-export").toFile()
    }

    @After
    fun tearDown() {
        dir.deleteRecursively()
    }

    private fun queue(maxBytes: Long = VehicleSampleQueue.MAX_BYTES, maxRows: Int = 2000) =
        VehicleSampleQueue(File(dir, "q"), maxBytes = maxBytes, maxRowsPerSegment = maxRows, wall = { wall }, log = { dropped += it })

    private fun sig(id: Int, v: Double?, recv: Long, state: QualityState = QualityState.VALID, mock: Boolean = false, lost: Boolean = false) =
        SignalState(id, state, if (mock) QualitySource.MOCK else QualitySource.UDS, 0, v, 0L, recv, linkLost = lost)

    private fun signals(now: Long, vararg pairs: Pair<Int, Double>) =
        pairs.associate { (id, v) -> id to sig(id, v, now) }

    // ---- keys and filtering ----

    @Test
    fun onlyFreshValidNonMockSignalsAreExportedAndNothingIsZeroFilled() {
        val now = 100_000L
        val s = mapOf(
            SignalIds.SOC_DISPLAY to sig(SignalIds.SOC_DISPLAY, 63.4, now),
            SignalIds.HV_POWER to sig(SignalIds.HV_POWER, -6.83, now - 60_000L), // stale
            SignalIds.V12_CAR to sig(SignalIds.V12_CAR, 14.012, now, state = QualityState.INVALID),
            SignalIds.SPEED to sig(SignalIds.SPEED, 80.0, now, mock = true),
            SignalIds.OUTSIDE_TEMP to sig(SignalIds.OUTSIDE_TEMP, 3.5, now, lost = true),
            SignalIds.RANGE_REMAINING to sig(SignalIds.RANGE_REMAINING, 238.0, now),
        )
        val row = VehicleSampler().sample(now, wall, s, dataIsMock = false)!!
        assertEquals(setOf("soc", "range"), row.values.keys)
        val json = Json.parseToJsonElement(row.toJson()).jsonObject
        assertEquals("2026-12-16T08:00:00Z", json.getValue("t").jsonPrimitive.content)
        assertEquals(63.4, json.getValue("soc").jsonPrimitive.content.toDouble(), 1e-9)
    }

    @Test
    fun aMockLinkWritesNoRowAndANoSignalLinkNeither() {
        val now = 100_000L
        assertNull(VehicleSampler().sample(now, wall, signals(now, SignalIds.SOC_DISPLAY to 50.0), dataIsMock = true))
        assertNull(VehicleSampler().sample(now, wall, emptyMap(), dataIsMock = false))
    }

    @Test
    fun valuesAreRoundedToThreeDecimalsAndOutOfRangeIsLeftOut() {
        val k = VehicleExportKeys.all.first { it.key == "v12" }
        assertEquals(14.012, VehicleExportKeys.exportable(k, sig(SignalIds.V12_CAR, 14.0121234, 0L), 0L)!!, 1e-12)
        assertNull(VehicleExportKeys.exportable(k, sig(SignalIds.V12_CAR, 25.0, 0L), 0L))
        val soc = VehicleExportKeys.all.first { it.key == "soc" }
        assertNull(VehicleExportKeys.exportable(soc, sig(SignalIds.SOC_DISPLAY, 101.0, 0L), 0L))
    }

    // ---- rate ----

    @Test
    fun everyTenSecondsWhileDrivingEverySixtyStationary() {
        val sampler = VehicleSampler()
        fun at(t: Long, speed: Double) = sampler.sample(t, wall + t, signals(t, SignalIds.SPEED to speed, SignalIds.SOC_DISPLAY to 50.0), false)
        assertNotNull(at(0, 60.0))
        assertNull(at(9_000, 60.0))
        assertNotNull(at(10_000, 60.0))
        // now stationary: the next row only 60 s after the last
        assertNull(at(20_000, 0.0))
        assertNull(at(69_000, 0.0))
        assertNotNull(at(70_000, 0.0))
        assertNull(at(100_000, 0.0))
        assertNotNull(at(130_000, 0.0))
    }

    // ---- queue ----

    private fun row(i: Int) = "{\"t\":\"2026-12-16T08:%02d:%02dZ\",\"soc\":$i.0}".format(i / 60 % 60, i % 60)

    @Test
    fun rowsAreFlushedToSegmentsRotatedAtTheRowLimitAndCounted() {
        val q = queue(maxRows = 3)
        for (i in 1..7) q.append(row(i))
        assertEquals(7, q.queuedRows.value)
        q.flush()
        assertEquals(7, q.queuedRows.value)
        // 3 + 3 closed, 1 in the active segment; seal closes it too
        assertEquals(2, q.sealed().size)
        q.seal()
        val segs = q.sealed()
        assertEquals(listOf(3, 3, 1), segs.map { it.rows })
        assertEquals(listOf("20261216-0001.jsonl", "20261216-0002.jsonl", "20261216-0003.jsonl"), segs.map { it.file.name })
        assertEquals((1..3).map(::row), q.readRows(segs[0]))
    }

    @Test
    fun aNewDayStartsANewSegmentAndAReopenedQueueSeesTheOldOnes() {
        val q = queue()
        q.append(row(1)); q.flush()
        wall += 86_400_000L
        q.append(row(2)); q.flush(); q.seal()
        assertEquals(listOf("20261216-0001.jsonl", "20261217-0001.jsonl"), q.sealed().map { it.file.name })
        val again = queue()
        again.refresh()
        assertEquals(2, again.queuedRows.value)
        again.append(row(3)); again.flush(); again.seal()
        assertEquals(listOf("20261216-0001.jsonl", "20261217-0001.jsonl", "20261217-0002.jsonl"), again.sealed().map { it.file.name })
    }

    @Test
    fun theSizeCapDropsTheOldestSegmentsAndSaysSo() {
        val q = queue(maxBytes = 250, maxRows = 2)
        for (i in 1..12) q.append(row(i))
        q.flush(); q.seal()
        assertTrue("bytes ${q.bytes()}", q.bytes() <= 250)
        assertTrue(dropped.any { it.contains("dropped segment 20261216-0001.jsonl") && it.contains("size cap") })
        // the newest rows survive
        val all = q.sealed().flatMap { q.readRows(it) }
        assertTrue(row(12) in all)
        assertFalse(row(1) in all)
    }

    @Test
    fun segmentsOlderThanTwentyOneDaysAreDropped() {
        val q = queue()
        q.append(row(1)); q.flush(); q.seal()
        wall += 22 * 86_400_000L
        q.append(row(2)); q.flush(); q.seal()
        assertEquals(1, q.sealed().size)
        assertEquals(listOf(row(2)), q.readRows(q.sealed()[0]))
        assertTrue(dropped.any { it.contains("older than 21 days") })
        // 20 days old is kept
        val q2 = VehicleSampleQueue(File(dir, "q2"), wall = { wall }, log = { dropped += it })
        q2.append(row(3)); q2.flush(); q2.seal()
        wall += 20 * 86_400_000L
        q2.append(row(4)); q2.flush(); q2.seal()
        assertEquals(2, q2.sealed().size)
    }

    // ---- uploader ----

    private class FakeApi(val answer: (rows: Int, body: String) -> VehicleApiResult) : VehicleApi {
        val bodies = ArrayList<String>()
        override fun post(body: String): VehicleApiResult {
            bodies += body
            return answer(Json.parseToJsonElement(body).jsonObject.getValue("rows").jsonArray.size, body)
        }
        fun sizes() = bodies.map { Json.parseToJsonElement(it).jsonObject.getValue("rows").jsonArray.size }
    }

    private fun filled(rows: Int, perSegment: Int): VehicleSampleQueue {
        val q = queue(maxRows = perSegment)
        for (i in 1..rows) q.append(row(i))
        q.flush()
        return q
    }

    private val ok = VehicleApiResult.Ok(0, 0, 0)

    @Test
    fun aBatchHoldsWholeSegmentsUpToTheRowLimitAndSegmentsAreDeletedAfterTheAck() {
        val q = filled(rows = 12, perSegment = 2) // 6 segments of 2 rows
        val api = FakeApi { _, _ -> ok }
        val report = VehicleSampleUploader(q, api, maxRows = 5, newBatchId = { "b" }).run()
        assertEquals(VehicleUploadOutcome.DONE, report.outcome)
        assertEquals(listOf(4, 4, 4), api.sizes()) // 2 segments (4 rows) fit under 5, a third would not
        assertEquals(12, report.rowsSent)
        assertTrue(q.sealed().isEmpty())
        assertEquals(0, q.queuedRows.value)
        val body = Json.parseToJsonElement(api.bodies[0]).jsonObject
        assertEquals("ID.3", body.getValue("vehicle").jsonPrimitive.content)
        assertEquals(1, body.getValue("v").jsonPrimitive.content.toInt())
        assertEquals("b", body.getValue("batch").jsonPrimitive.content)
    }

    @Test
    fun theByteLimitSplitsBatchesToo() {
        val q = filled(rows = 6, perSegment = 2)
        val api = FakeApi { _, _ -> ok }
        VehicleSampleUploader(q, api, maxBytes = 130).run()
        assertTrue(api.sizes().all { it <= 4 })
        assertEquals(6, api.sizes().sum())
        assertTrue(q.sealed().isEmpty())
    }

    @Test
    fun a413HalvesTheBatchDownToTheSizeTheAddOnTakes() {
        val q = filled(rows = 8, perSegment = 8)
        val api = FakeApi { rows, _ -> if (rows > 2) VehicleApiResult.TooLarge else ok }
        val report = VehicleSampleUploader(q, api).run()
        assertEquals(VehicleUploadOutcome.DONE, report.outcome)
        assertEquals(listOf(8, 4, 2, 2, 4, 2, 2), api.sizes())
        assertEquals(8, report.rowsSent)
        assertTrue(q.sealed().isEmpty())
    }

    @Test
    fun aSingleRowThatIsRefusedIsDroppedAndTheRestGoesOn() {
        val q = filled(rows = 3, perSegment = 3)
        val bad = row(2)
        val api = FakeApi { _, body -> if (body.contains(bad)) VehicleApiResult.TooLarge else ok }
        val report = VehicleSampleUploader(q, api).run()
        assertEquals(VehicleUploadOutcome.DONE, report.outcome)
        assertEquals(2, report.rowsSent)
        assertEquals(1, report.rowsRejected)
        assertTrue(q.sealed().isEmpty())
    }

    @Test
    fun aFailureKeepsEverythingAndSendingAgainIsTheSameData() {
        val q = filled(rows = 4, perSegment = 2)
        val fail = FakeApi { _, _ -> VehicleApiResult.NetworkError("down") }
        assertEquals(VehicleUploadOutcome.RETRY, VehicleSampleUploader(q, fail).run().outcome)
        assertEquals(2, q.sealed().size)
        assertEquals(4, q.queuedRows.value)
        val serverError = FakeApi { _, _ -> VehicleApiResult.ServerError(503) }
        assertEquals(VehicleUploadOutcome.RETRY, VehicleSampleUploader(q, serverError).run().outcome)
        assertEquals(2, q.sealed().size)
        val good = FakeApi { _, _ -> ok }
        assertEquals(VehicleUploadOutcome.DONE, VehicleSampleUploader(q, good).run().outcome)
        assertTrue(q.sealed().isEmpty())
        // the rows of the first attempt were the same as the last one
        assertEquals(
            Json.parseToJsonElement(fail.bodies[0]).jsonObject.getValue("rows"),
            Json.parseToJsonElement(good.bodies[0]).jsonObject.getValue("rows"),
        )
    }

    @Test
    fun aFailureInTheSecondBatchDeletesOnlyTheFirstBatchSegments() {
        val q = filled(rows = 4, perSegment = 2)
        var calls = 0
        val api = FakeApi { _, _ -> if (++calls == 1) ok else VehicleApiResult.ServerError(500) }
        val report = VehicleSampleUploader(q, api, maxRows = 2).run()
        assertEquals(VehicleUploadOutcome.RETRY, report.outcome)
        assertEquals(listOf("20261216-0002.jsonl"), q.sealed().map { it.file.name })
    }

    @Test
    fun aWrongTokenOrAnOldAddOnStopsWithoutDeleting() {
        val q = filled(rows = 2, perSegment = 2)
        assertEquals(VehicleUploadOutcome.UNAUTHORIZED, VehicleSampleUploader(q, FakeApi { _, _ -> VehicleApiResult.Unauthorized }).run().outcome)
        assertEquals(VehicleUploadOutcome.NOT_SUPPORTED, VehicleSampleUploader(q, FakeApi { _, _ -> VehicleApiResult.NotSupported }).run().outcome)
        assertEquals(1, q.sealed().size)
    }

    @Test
    fun aDamagedLineIsDroppedInsteadOfBlockingTheQueueForEver() {
        val q = queue()
        q.append(row(1)); q.append("{\"t\":\"2026-12-16T08:0"); q.append(row(2))
        q.flush()
        val api = FakeApi { _, _ -> ok }
        val report = VehicleSampleUploader(q, api).run()
        assertEquals(listOf(2), api.sizes())
        assertEquals(1, report.rowsRejected)
        assertTrue(q.sealed().isEmpty())
    }

    @Test
    fun theRowsTheAddOnRejectedAreCountedNotRetried() {
        val q = filled(rows = 3, perSegment = 3)
        val report = VehicleSampleUploader(q, FakeApi { _, _ -> VehicleApiResult.Ok(1, 1, 1) }).run()
        assertEquals(VehicleUploadOutcome.DONE, report.outcome)
        assertEquals(2, report.rowsSent)
        assertEquals(1, report.rowsRejected)
        assertTrue(q.sealed().isEmpty())
    }

    @Test
    fun nothingQueuedIsNothingToDo() {
        val api = FakeApi { _, _ -> ok }
        assertEquals(VehicleUploadOutcome.NOTHING_TO_DO, VehicleSampleUploader(queue(), api).run().outcome)
        assertTrue(api.bodies.isEmpty())
    }

    @Test
    fun anAddressWithoutHttpIsAServerErrorNotACrash() {
        assertEquals(VehicleApiResult.ServerError(0), HttpVehicleApi("ftp://x", "t").post("{}"))
    }

    // ---- home Wi-Fi trigger rule ----

    @Test
    fun theHomeWifiTriggerFiresOnceOnJoiningTheChosenNetwork() {
        assertTrue(HomeWifiRules.shouldFire(false, true, WifiGate.SYNC, 1_000_000, 0))
        assertFalse(HomeWifiRules.shouldFire(true, true, WifiGate.SYNC, 1_000_000, 0)) // was already there
        assertFalse(HomeWifiRules.shouldFire(false, false, WifiGate.SYNC, 1_000_000, 0))
        assertFalse(HomeWifiRules.shouldFire(false, true, WifiGate.SKIP, 1_000_000, 0)) // another Wi-Fi
        assertFalse(HomeWifiRules.shouldFire(false, true, WifiGate.UNKNOWN, 1_000_000, 0))
        assertFalse(HomeWifiRules.shouldFire(false, true, WifiGate.SYNC, 1_030_000, 1_000_000)) // flapping within a minute
        assertTrue(HomeWifiRules.shouldFire(false, true, WifiGate.SYNC, 1_061_000, 1_000_000))
    }
}
