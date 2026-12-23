package com.smsoft.carnavigationhelper.trips

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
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

class TripSyncFixesTest {
    private lateinit var dir: File

    @Before
    fun setUp() {
        dir = Files.createTempDirectory("trip-fixes").toFile()
    }

    @After
    fun tearDown() {
        dir.deleteRecursively()
    }

    private fun trip(estimated: Boolean = false, age: Long? = null, shape: String? = "_p~iF~ps|U") = Trip(
        id = "6f1c2d3e-0000-4000-8000-00000000000a",
        startedAtMs = 1_700_000_000_000L, endedAtMs = 1_700_000_600_000L,
        startLat = 48.0, startLon = 11.0, endLat = 48.1, endLon = 11.1,
        distanceM = 5000.0, durationS = 600, shape = shape,
        endEstimated = estimated, endEstimateAgeS = age,
    )

    @Test
    fun theEndEstimatedFlagAndAgeAreSent() {
        val json: JsonObject = TripSerializer.toJson(trip(estimated = true, age = 420))
        assertTrue(json.getValue("end_estimated").jsonPrimitive.boolean)
        assertEquals(420L, json.getValue("end_age_s").jsonPrimitive.long)
        val live = TripSerializer.toJson(trip())
        assertFalse(live.getValue("end_estimated").jsonPrimitive.boolean)
        assertFalse("end_age_s" in live)
        assertNull(TripSerializer.validate(trip(estimated = true, age = 420)))
        assertNotNull(TripSerializer.validate(trip(estimated = true, age = -1)))
        assertNotNull(TripSerializer.validate(trip(estimated = true, age = 700_000)))
    }

    @Test
    fun theTrackIsInTheUploadByDefaultAndTheQueueKeepsItUntilTheAddOnConfirmed() {
        val store = TripStore(File(dir, "q.jsonl"))
        assertTrue(store.add(trip()))
        val bodies = ArrayList<String>()
        val failing = object : TripApi {
            override fun post(body: String): TripApiResult { bodies += body; return TripApiResult.NetworkError("lan down") }
        }
        // The uploader's default sends the shape; a failed attempt keeps the trip with its shape for the next one
        assertEquals(UploadOutcome.RETRY, TripUploader(store, failing).run().outcome)
        assertTrue(bodies.single().contains("\"shape\""))
        assertEquals(1, store.pending().size)
        assertTrue(store.pending().single().json.containsKey("shape"))
        val ok = object : TripApi {
            override fun post(body: String): TripApiResult { bodies += body; return TripApiResult.Ok(1, 0, 0, emptyList()) }
        }
        assertEquals(UploadOutcome.DONE, TripUploader(store, ok).run().outcome)
        assertTrue(bodies.last().contains("\"shape\""))
        assertTrue(store.pending().isEmpty())
    }
    private class RecordingApi : TripApi {
        val bodies = ArrayList<String>()
        override fun post(body: String): TripApiResult {
            bodies += body
            val n = kotlinx.serialization.json.Json.parseToJsonElement(body).let { it as kotlinx.serialization.json.JsonArray }.size
            return TripApiResult.Ok(0, n, 0, emptyList())
        }
    }

    @Test
    fun aTripSentWithoutItsTrackKeepsTheTrackAndSendsItWhenTheTrackIsSwitchedOn() {
        val store = TripStore(File(dir, "q.jsonl"))
        assertTrue(store.add(trip()))
        val api = RecordingApi()
        // Track off: the add-on gets the trip without the shape, the queue keeps the shape and it no longer counts as pending
        assertEquals(UploadOutcome.DONE, TripUploader(store, api, includeTrack = false).run().outcome)
        assertFalse(api.bodies.single().contains("\"shape\""))
        assertTrue(store.pending().isEmpty())
        assertEquals(0, store.pendingCount.value)
        assertEquals(1, store.owedTracks().size)
        assertTrue(store.owedTracks().single().json.containsKey("shape"))
        // Still off: nothing to send again
        assertEquals(UploadOutcome.NOTHING_TO_DO, TripUploader(store, api, includeTrack = false).run().outcome)
        assertEquals(1, api.bodies.size)
        // A new store object reads the same state from the file
        val reopened = TripStore(File(dir, "q.jsonl"))
        assertEquals(1, reopened.owedTracks().size)
        assertTrue(reopened.pending().isEmpty())
        // Switched on: the same trip goes again, with its track, and leaves the queue
        assertEquals(UploadOutcome.DONE, TripUploader(reopened, api).run().outcome)
        assertTrue(api.bodies.last().contains("\"shape\":\"_p~iF~ps|U\""))
        assertTrue(api.bodies.last().contains("6f1c2d3e-0000-4000-8000-00000000000a"))
        assertTrue(reopened.owedTracks().isEmpty())
        assertTrue(reopened.pending().isEmpty())
    }

    @Test
    fun aTripWithoutAnyTrackIsNotKeptAfterTheUpload() {
        val store = TripStore(File(dir, "q.jsonl"))
        assertTrue(store.add(trip(shape = null)))
        assertEquals(UploadOutcome.DONE, TripUploader(store, RecordingApi(), includeTrack = false).run().outcome)
        assertTrue(store.owedTracks().isEmpty())
        assertTrue(store.pending().isEmpty())
    }

    @Test
    fun atMostMaxOwedTripsWaitForTheirTrackTheOldestGoFirst() {
        val store = TripStore(File(dir, "q.jsonl"))
        val n = TripStore.MAX_OWED + 5
        for (i in 0 until n) {
            assertTrue(store.add(trip().copy(id = "6f1c2d3e-0000-4000-8000-%012d".format(i), startedAtMs = 1_700_000_000_000L + i)))
        }
        assertEquals(UploadOutcome.DONE, TripUploader(store, RecordingApi(), includeTrack = false).run().outcome)
        val owed = store.owedTracks()
        assertEquals(TripStore.MAX_OWED, owed.size)
        assertEquals("6f1c2d3e-0000-4000-8000-%012d".format(5), owed.first().id)
        assertEquals("6f1c2d3e-0000-4000-8000-%012d".format(n - 1), owed.last().id)
    }
}
