package com.smsoft.carnavigationhelper.nav

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AnnounceDistancesTest {
    private fun maneuver() = Maneuver(
        type = 1, instruction = "Turn.", verbalPre = "Turn onto Road.", verbalPost = null,
        streetNames = emptyList(), lengthMeters = 1000.0, timeSeconds = 60.0, beginShapeIndex = 0, endShapeIndex = 1,
    )

    private fun route() = Route(emptyList(), listOf(maneuver()), 3000.0, 180.0)

    private fun kmh(v: Int) = v / 3.6f

    // Default phrase lengths: far 4 s, near 4 s, now 2 s.
    // now = v * (5.5 + 2 + 1), near = v * (13 + 4 + 1), far = v * (30 + 4 + 1)
    @Test
    fun speedToDistanceTable() {
        // km/h, now, near, far
        val table = listOf(
            listOf(30, 70.8, 150.0, 291.7),
            listOf(50, 118.1, 250.0, 486.1),
            listOf(100, 236.1, 500.0, 972.2),
            listOf(130, 306.9, 650.0, 1263.9),
        )
        for (row in table) {
            val speed = row[0] as Int
            val t = AnnounceDistances.thresholds(kmh(speed))
            assertEquals("now at $speed km/h", row[1] as Double, t.now, 0.3)
            assertEquals("near at $speed km/h", row[2] as Double, t.near, 0.3)
            assertEquals("far at $speed km/h", row[3] as Double, t.far, 0.3)
        }
    }

    @Test
    fun theDistancesGrowWithTheSpeed() {
        val speeds = listOf(30, 50, 100, 130).map { AnnounceDistances.thresholds(kmh(it)) }
        for (i in 1 until speeds.size) {
            assertTrue(speeds[i].now > speeds[i - 1].now)
            assertTrue(speeds[i].near > speeds[i - 1].near)
            assertTrue(speeds[i].far > speeds[i - 1].far)
        }
    }

    @Test
    fun limitsHoldAtWalkingAndExtremeSpeed() {
        val slow = AnnounceDistances.thresholds(1f)
        assertEquals(AnnounceDistances.NOW_MIN_METERS, slow.now, 1e-9)
        assertEquals(AnnounceDistances.NEAR_MIN_METERS, slow.near, 1e-9)
        assertTrue(slow.far >= slow.near + 100.0)
        val fast = AnnounceDistances.thresholds(80f)
        assertEquals(AnnounceDistances.NOW_MAX_METERS, fast.now, 1e-9)
        assertEquals(AnnounceDistances.NEAR_MAX_METERS, fast.near, 1e-9)
        assertEquals(AnnounceDistances.FAR_MAX_METERS, fast.far, 1e-9)
        // Unknown speed uses the default
        assertEquals(
            AnnounceDistances.thresholds(VoicePrompter.DEFAULT_SPEED_MPS).near,
            AnnounceDistances.thresholds(Float.NaN).near,
            1e-9,
        )
    }

    @Test
    fun aLongerPhraseIsAnnouncedEarlier() {
        val short = AnnounceDistances.thresholds(20f, SpeechSeconds(far = 2.0, near = 2.0, now = 1.0))
        val long = AnnounceDistances.thresholds(20f, SpeechSeconds(far = 8.0, near = 8.0, now = 5.0))
        assertEquals(20.0 * 6, long.near - short.near, 1e-9)
        assertEquals(20.0 * 4, long.now - short.now, 1e-9)
    }

    @Test
    fun speechTimeFollowsTheTextLength() {
        assertEquals(0.4 + 28 / 14.0, SpeechTime.estimate("x".repeat(28)), 1e-9)
        assertTrue(SpeechTime.estimate("In 500 meters. Turn left onto Main Street.") > SpeechTime.estimate("Turn left."))
    }

    @Test
    fun aKnownRenderedLengthIsUsed() {
        // 10 m/s, phrases of 6 s: now at 10 * (5.5 + 6 + 1) = 125 m, near at 200 m
        val inside = VoicePrompter(route(), NavLanguage.ENGLISH) { 6.0 }
        assertEquals("Turn.", inside.next(VoiceInput(0, 124.0, 10f, false, false)))
        val outside = VoicePrompter(route(), NavLanguage.ENGLISH) { 6.0 }
        assertEquals("In 150 meters. Turn onto Road.", outside.next(VoiceInput(0, 126.0, 10f, false, false)))
    }

    @Test
    fun theSpeedIsSmoothed() {
        // A jump of the GPS speed from 10 to 30 m/s moves the thresholds only 30 % of the way: 16 m/s
        val p = VoicePrompter(route(), NavLanguage.ENGLISH) { 2.0 }
        assertNull(p.next(VoiceInput(0, 5000.0, 10f, false, false)))
        // far = 16 * 33 = 528 m (at 30 m/s it would be 990 m)
        assertNull(p.next(VoiceInput(0, 600.0, 30f, false, false)))
        assertEquals("In 500 meters. Turn onto Road.", p.next(VoiceInput(0, 520.0, 16f, false, false)))
    }

    @Test
    fun voiceVolumeIsClamped() {
        assertEquals(1f, VoiceVolume.engineValue(100), 0f)
        assertEquals(0.5f, VoiceVolume.engineValue(50), 0f)
        assertEquals(0f, VoiceVolume.engineValue(-5), 0f)
        assertEquals(1f, VoiceVolume.engineValue(500), 0f)
    }
}
