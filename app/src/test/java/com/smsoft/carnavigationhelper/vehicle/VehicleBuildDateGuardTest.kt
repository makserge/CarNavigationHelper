package com.smsoft.carnavigationhelper.vehicle

import com.smsoft.carnavigationhelper.vehicle.export.BuildDate
import com.smsoft.carnavigationhelper.vehicle.export.VehicleApi
import com.smsoft.carnavigationhelper.vehicle.export.VehicleApiResult
import com.smsoft.carnavigationhelper.vehicle.export.VehicleSampleQueue
import com.smsoft.carnavigationhelper.vehicle.export.VehicleSampleUploader
import com.smsoft.carnavigationhelper.vehicle.export.VehicleUploadOutcome
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.time.Instant

class VehicleBuildDateGuardTest {
    private lateinit var dir: File
    private val build = Instant.parse("2026-12-18T00:00:00Z").toEpochMilli()
    private var wall = Instant.parse("2001-01-01T10:00:00Z").toEpochMilli()
    private val logs = ArrayList<String>()
    private val posts = ArrayList<String>()
    private val api = object : VehicleApi {
        override fun post(body: String): VehicleApiResult {
            posts += body
            return VehicleApiResult.Ok(0, 0, 0)
        }
    }

    @Before fun setUp() { dir = Files.createTempDirectory("veh-guard").toFile() }
    @After fun tearDown() { dir.deleteRecursively() }

    private fun queue() = VehicleSampleQueue(File(dir, "q"), wall = { wall }, minWallMs = build, log = { logs += it })

    @Test
    fun versionCodeGivesTheBuildDay() {
        assertEquals(build, BuildDate.fromVersionCode(2026121802L))
        assertEquals(0L, BuildDate.fromVersionCode(7L))
    }

    @Test
    fun rowsAreHeldNotSentNotDroppedAndAnnouncedOnce() {
        val q = queue()
        q.append("{\"t\":1}")
        q.flush()
        repeat(3) { assertEquals(VehicleUploadOutcome.NOTHING_TO_DO, VehicleSampleUploader(q, api, log = { logs += it }).run().outcome) }
        assertTrue(posts.isEmpty())
        assertEquals(1, q.queuedRows.value)
        assertEquals(1, logs.count { it.contains("before the build date") })
    }

    @Test
    fun heldRowsSurviveTheAgeDropAndAreSentUnchangedWhenTheClockIsPlausible() {
        val q = queue()
        q.append("{\"t\":1}")
        q.seal()
        val name = q.sealed().single().file.name
        assertTrue(name.startsWith("20010101"))
        assertTrue(q.holding())
        wall = build + 30L * 86_400_000L // plausible, and the segment name is far older than 21 days
        q.seal()
        assertEquals(1, q.sealed().size)
        val r = VehicleSampleUploader(q, api, log = { logs += it }).run()
        assertEquals(VehicleUploadOutcome.DONE, r.outcome)
        assertEquals(1, r.rowsSent)
        assertTrue(posts.single().contains("{\"t\":1}"))
        assertTrue(logs.any { it.contains("plausible again") })
        assertTrue(q.sealed().isEmpty())
    }

    @Test
    fun ageDropStillWorksOnAGoodClock() {
        wall = build + 40L * 86_400_000L
        val q = queue()
        q.append("{\"t\":1}")
        q.seal()
        wall += 30L * 86_400_000L
        q.seal()
        assertTrue(q.sealed().isEmpty())
    }
}
