package com.smsoft.carnavigationhelper.trips

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.nio.file.Files

class TripUploaderTest {
    private lateinit var dir: File
    private lateinit var file: File

    @Before
    fun setUp() {
        dir = Files.createTempDirectory("trips-test").toFile()
        file = File(dir, "queue.jsonl")
    }

    @After
    fun tearDown() {
        dir.deleteRecursively()
    }

    private fun id(n: Int) = "00000000-0000-4000-8000-%012d".format(n)

    private fun trip(n: Int, shape: String? = null) = Trip(
        id = id(n),
        startedAtMs = 1_700_000_000_000L + n * 1000L,
        endedAtMs = 1_700_000_600_000L + n * 1000L,
        startLat = 48.0, startLon = 11.0, endLat = 48.1, endLon = 11.1,
        distanceM = 5000.0, durationS = 600, shape = shape,
    )

    // A failed add (the queue file could not be written) must fail the test at that trip, not show up later as a batch
    // that is one trip short (that was the flaky run: [100, 100, 49])
    private fun store(count: Int, cap: Int = 500) =
        TripStore(file, cap).also { s -> for (i in 1..count) assertTrue("add of trip $i of $count failed", s.add(trip(i))) }

    private class FakeApi(private val answer: (String) -> TripApiResult) : TripApi {
        val bodies = ArrayList<String>()
        override fun post(body: String): TripApiResult {
            bodies += body
            return answer(body)
        }
        fun sizes() = bodies.map { Json.parseToJsonElement(it).jsonArray.size }
        fun ids(call: Int) = Json.parseToJsonElement(bodies[call]).jsonArray.map { it.jsonObject.getValue("id").jsonPrimitive.content }
    }

    private fun items(body: String) = Json.parseToJsonElement(body).jsonArray.size

    @Test
    fun allAcceptedLeavesTheQueue() {
        val s = store(3)
        val api = FakeApi { TripApiResult.Ok(it.let(::items), 0, 0, emptyList()) }
        val report = TripUploader(s, api).run()
        assertEquals(UploadOutcome.DONE, report.outcome)
        assertEquals(3, report.uploaded)
        assertEquals(0, s.pending().size)
        assertEquals(0, s.pendingCount.value)
    }

    @Test
    fun nothingPendingMakesNoRequest() {
        val api = FakeApi { error("no request expected") }
        assertEquals(UploadOutcome.NOTHING_TO_DO, TripUploader(store(0), api).run().outcome)
        assertTrue(api.bodies.isEmpty())
    }

    @Test
    fun batchesHaveAtMost100Trips() {
        val s = store(250)
        val api = FakeApi { TripApiResult.Ok(items(it), 0, 0, emptyList()) }
        TripUploader(s, api).run()
        assertEquals(listOf(100, 100, 50), api.sizes())
        assertEquals(0, s.pending().size)
    }

    @Test
    fun bodyLimitSplitsBatches() {
        val s = store(10)
        val one = s.pending()[0].json.toString().toByteArray().size
        val api = FakeApi { TripApiResult.Ok(items(it), 0, 0, emptyList()) }
        TripUploader(s, api, maxBytes = one * 4 + 10).run()
        assertTrue(api.sizes().all { it <= 4 })
        assertEquals(10, api.sizes().sum())
        assertTrue(api.bodies.all { it.toByteArray().size <= one * 4 + 10 })
    }

    @Test
    fun partialRejectionKeepsTheRejectedOne() {
        val s = store(3)
        val api = FakeApi { TripApiResult.Ok(1, 1, 1, listOf(ItemError(1, id(2), "start_lat out of range (-90..90)"))) }
        val logs = ArrayList<String>()
        val report = TripUploader(s, api, log = { logs += it }).run()
        assertEquals(UploadOutcome.DONE, report.outcome)
        assertEquals(2, report.uploaded)
        assertEquals(1, report.rejected)
        val left = s.pending()
        assertEquals(listOf(id(2)), left.map { it.id })
        assertEquals(1, left[0].rejections)
        assertTrue(logs.any { "start_lat out of range" in it })
    }

    @Test
    fun repeatedlyRejectedTripIsDropped() {
        val s = store(2)
        val api = FakeApi { b ->
            // always rejects the first item
            TripApiResult.Ok(0, items(b) - 1, 1, listOf(ItemError(0, null, "bad")))
        }
        // trip 1 is always first while it exists; after it is dropped, trip 2 is first and rejected too
        var dropped = 0
        repeat(TripStore.MAX_REJECTIONS) { dropped += TripUploader(s, api).run().dropped }
        assertEquals(1, dropped)
        assertFalse(s.pending().any { it.id == id(1) })
    }

    @Test
    fun wrongTokenStopsAndKeepsEverything() {
        val s = store(150)
        val api = FakeApi { TripApiResult.Unauthorized }
        val report = TripUploader(s, api).run()
        assertEquals(UploadOutcome.UNAUTHORIZED, report.outcome)
        assertEquals(1, api.bodies.size)
        assertEquals(150, s.pending().size)
    }

    @Test
    fun networkErrorKeepsEverythingAndRetryIsIdempotent() {
        val s = store(3)
        val failing = FakeApi { TripApiResult.NetworkError("timeout") }
        assertEquals(UploadOutcome.RETRY, TripUploader(s, failing).run().outcome)
        assertEquals(3, s.pending().size)
        // the first attempt reached the server but the answer got lost: the retry sends the same ids, "updated"
        val ok = FakeApi { TripApiResult.Ok(0, items(it), 0, emptyList()) }
        assertEquals(UploadOutcome.DONE, TripUploader(s, ok).run().outcome)
        assertEquals(failing.ids(0), ok.ids(0))
        assertEquals(0, s.pending().size)
    }

    @Test
    fun serverErrorMeansRetry() {
        val s = store(2)
        assertEquals(UploadOutcome.RETRY, TripUploader(s, FakeApi { TripApiResult.ServerError(503) }).run().outcome)
        assertEquals(2, s.pending().size)
    }

    @Test
    fun tooLargeSplitsTheBatch() {
        val s = store(5)
        val api = FakeApi { if (items(it) > 2) TripApiResult.TooLarge else TripApiResult.Ok(items(it), 0, 0, emptyList()) }
        val report = TripUploader(s, api).run()
        assertEquals(UploadOutcome.DONE, report.outcome)
        assertEquals(5, report.uploaded)
        assertEquals(0, s.pending().size)
        assertEquals(5, api.sizes().filter { it <= 2 }.sum())
    }

    @Test
    fun singleTripThatIsTooLargeIsDropped() {
        val s = store(2)
        val api = FakeApi { b -> if (b.contains(id(1))) TripApiResult.TooLarge else TripApiResult.Ok(items(b), 0, 0, emptyList()) }
        val report = TripUploader(s, api).run()
        assertEquals(UploadOutcome.DONE, report.outcome)
        assertEquals(1, report.dropped)
        assertEquals(1, report.uploaded)
        assertEquals(0, s.pending().size)
    }

    @Test
    fun inconsistentAnswerKeepsTripsPending() {
        val s = store(3)
        val api = FakeApi { TripApiResult.Ok(1, 0, 0, emptyList()) }
        assertEquals(UploadOutcome.RETRY, TripUploader(s, api).run().outcome)
        assertEquals(3, s.pending().size)
    }

    @Test
    fun storeIsCappedAndKeepsTheNewest() {
        val s = store(8, cap = 5)
        assertEquals((4..8).map { id(it) }, s.pending().map { it.id })
    }

    @Test
    fun storeSurvivesReopenAndIgnoresDamagedLines() {
        store(2)
        file.appendText("{\"s\":\"pending\",\"trip\":{\"id\"")
        val again = TripStore(file).also { it.refresh() }
        assertEquals(2, again.pendingCount.value)
        assertEquals(2, again.pending().size)
        // same id twice is stored once
        again.add(trip(1))
        assertEquals(2, again.pending().size)
    }

    @Test
    fun invalidTripIsNotQueued() {
        val s = TripStore(file)
        assertFalse(s.add(trip(1).copy(startLat = 100.0)))
        assertEquals(0, s.pending().size)
    }
}
