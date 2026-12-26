package com.smsoft.carnavigationhelper.trips

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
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
import java.util.concurrent.atomic.AtomicInteger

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

    private class MemoryPrefs : android.content.SharedPreferences {
        override fun getAll(): MutableMap<String, *> = mutableMapOf<String, Any>()
        override fun getString(key: String?, defValue: String?) = defValue
        override fun getStringSet(key: String?, defValues: MutableSet<String>?) = defValues
        override fun getInt(key: String?, defValue: Int) = defValue
        override fun getLong(key: String?, defValue: Long) = defValue
        override fun getFloat(key: String?, defValue: Float) = defValue
        override fun getBoolean(key: String?, defValue: Boolean) = defValue
        override fun contains(key: String?) = false
        override fun edit(): android.content.SharedPreferences.Editor = Editor()
        override fun registerOnSharedPreferenceChangeListener(l: android.content.SharedPreferences.OnSharedPreferenceChangeListener?) {}
        override fun unregisterOnSharedPreferenceChangeListener(l: android.content.SharedPreferences.OnSharedPreferenceChangeListener?) {}

        private class Editor : android.content.SharedPreferences.Editor {
            override fun putString(key: String?, value: String?) = this
            override fun putStringSet(key: String?, values: MutableSet<String>?) = this
            override fun putInt(key: String?, value: Int) = this
            override fun putLong(key: String?, value: Long) = this
            override fun putFloat(key: String?, value: Float) = this
            override fun putBoolean(key: String?, value: Boolean) = this
            override fun remove(key: String?) = this
            override fun clear() = this
            override fun commit() = true
            override fun apply() {}
        }
    }

    @Test
    fun concurrentUploadsDoNotPostInParallel() {
        val store = TripStore(File(dir, "q.jsonl"))
        assertTrue(store.add(trip()))
        val running = AtomicInteger()
        val most = AtomicInteger()
        val posts = AtomicInteger()
        val api = object : TripApi {
            override fun post(body: String): TripApiResult {
                most.accumulateAndGet(running.incrementAndGet(), ::maxOf)
                Thread.sleep(100)
                running.decrementAndGet()
                posts.incrementAndGet()
                // A failed post keeps the trip queued: every run posts
                return TripApiResult.NetworkError("lan down")
            }
        }
        val service = TripUploadService(store, TripSettings(MemoryPrefs()) {}, flowOf("http://addon"), flowOf("t"), { _, _ -> api }, log = {})
        runBlocking { List(4) { async(Dispatchers.Default) { service.upload() } }.awaitAll() }
        assertEquals(4, posts.get())
        assertEquals(1, most.get())
    }

    @Test
    fun aSettingsChangeTriggersTheUploadOnlyWhenEnabledAndConfigured() {
        val url = MutableStateFlow("http://addon")
        val token = MutableStateFlow("")
        val enabled = MutableStateFlow(true)
        var uploads = 0
        runBlocking {
            val job = launch(Dispatchers.Unconfined) { collectUploadTriggers(url, token, enabled) { uploads++ } }
            assertEquals(0, uploads) // the values found at the start
            token.value = "t"
            assertEquals(1, uploads)
            enabled.value = false
            url.value = "http://other"
            assertEquals(1, uploads)
            enabled.value = true
            assertEquals(2, uploads)
            url.value = " "
            assertEquals(2, uploads)
            job.cancel()
        }
    }

    @Test
    fun noUploadForTheValuesFoundAtTheStart() {
        var uploads = 0
        runBlocking { collectUploadTriggers(flowOf("http://addon"), flowOf("t"), flowOf(true)) { uploads++ } }
        assertEquals(0, uploads)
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
