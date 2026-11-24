package com.smsoft.carnavigationhelper.nav

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class VoicePrompterTest {

    private fun maneuver(i: Int, post: String?) = Maneuver(
        type = 1, instruction = "Turn $i.", verbalPre = "Turn $i onto Road $i.", verbalPost = post,
        streetNames = emptyList(), lengthMeters = 1000.0, timeSeconds = 60.0, beginShapeIndex = i, endShapeIndex = i + 1,
    )

    private fun route(vararg posts: String?) = Route(
        shape = emptyList(),
        maneuvers = posts.mapIndexed { i, p -> maneuver(i, p) },
        distanceMeters = 3000.0, durationSeconds = 180.0,
    )

    private fun input(index: Int, d: Double, speed: Float? = 10f, off: Boolean = false, arrived: Boolean = false) =
        VoiceInput(index, d, speed, off, arrived)

    // A phrase takes 2 s. At 10 m/s: far at 330 m (30 s + 2 s + 1 s), near at 160 m (13 s + 2 s + 1 s), now at 85 m (5.5 s + 2 s + 1 s)
    private fun prompter() = VoicePrompter(route("Stay on Road 0.", null, "  "), NavLanguage.ENGLISH) { 2.0 }

    @Test
    fun eachThresholdFiresOnce() {
        val p = prompter()
        assertNull(p.next(input(0, 1000.0)))
        assertNull(p.next(input(0, 331.0)))
        assertEquals("In 350 meters. Turn 0 onto Road 0.", p.next(input(0, 330.0)))
        assertNull(p.next(input(0, 250.0)))
        assertEquals("In 150 meters. Turn 0 onto Road 0.", p.next(input(0, 160.0)))
        assertNull(p.next(input(0, 100.0)))
        assertEquals("Turn 0.", p.next(input(0, 84.0)))
        assertNull(p.next(input(0, 20.0)))
        assertNull(p.next(input(0, 5.0)))
    }

    @Test
    fun farThresholdFromSpeedAndCap() {
        // 40 m/s: 33 s = 1320 m
        val fast = VoicePrompter(route("a"), NavLanguage.ENGLISH) { 2.0 }
        assertNull(fast.next(input(0, 1350.0, speed = 40f)))
        assertEquals("In 1.5 kilometers. Turn 0 onto Road 0.", fast.next(input(0, 1310.0, speed = 40f)))
        // 80 m/s: capped at 1500 m
        val capped = VoicePrompter(route("a"), NavLanguage.ENGLISH) { 2.0 }
        assertNull(capped.next(input(0, 1600.0, speed = 80f)))
        assertEquals("In 1.5 kilometers. Turn 0 onto Road 0.", capped.next(input(0, 1500.0, speed = 80f)))
    }

    @Test
    fun unknownSpeedUsesDefault() {
        // 13.9 m/s: far at 459 m
        val p = prompter()
        assertNull(p.next(input(0, 465.0, speed = null)))
        assertEquals("In 450 meters. Turn 0 onto Road 0.", p.next(input(0, 455.0, speed = null)))
    }

    @Test
    fun lateUpdateSkipsPassedThresholds() {
        val p = prompter()
        // First update already inside the near zone: only the near announcement, the far one never follows
        assertEquals("In 150 meters. Turn 0 onto Road 0.", p.next(input(0, 150.0)))
        assertNull(p.next(input(0, 290.0)))
        assertNull(p.next(input(0, 120.0)))
        // First update at the maneuver: "now" only
        val q = prompter()
        assertEquals("Turn 0.", q.next(input(0, 10.0)))
        assertNull(q.next(input(0, 150.0)))
    }

    @Test
    fun verbalPostOnce() {
        val p = prompter()
        p.next(input(0, 30.0))
        assertEquals("Stay on Road 0.", p.next(input(1, 900.0)))
        assertNull(p.next(input(1, 890.0)))
        assertNull(p.next(input(1, 880.0)))
    }

    @Test
    fun blankOrMissingVerbalPostIsSilent() {
        val p = prompter()
        p.next(input(0, 30.0))
        p.next(input(1, 900.0)) // post of maneuver 0
        p.next(input(1, 30.0))
        assertNull(p.next(input(2, 900.0))) // post of maneuver 1 is null
        p.next(input(2, 30.0))
        assertNull(p.next(input(2, 5.0)))
    }

    @Test
    fun announcementWaitsForThePostAndThenFires() {
        val p = prompter()
        p.next(input(0, 30.0))
        assertEquals("Stay on Road 0.", p.next(input(1, 250.0)))
        assertEquals("In 250 meters. Turn 1 onto Road 1.", p.next(input(1, 250.0)))
        assertNull(p.next(input(1, 250.0)))
    }

    @Test
    fun threeManeuversInSequence() {
        val p = prompter()
        val spoken = ArrayList<String>()
        for (index in 0..2) {
            var d = 1200.0
            while (d >= 0) {
                p.next(input(index, d))?.let { spoken.add(it) }
                d -= 10.0
            }
        }
        assertEquals(
            listOf(
                "In 350 meters. Turn 0 onto Road 0.", "In 150 meters. Turn 0 onto Road 0.", "Turn 0.",
                "Stay on Road 0.",
                "In 350 meters. Turn 1 onto Road 1.", "In 150 meters. Turn 1 onto Road 1.", "Turn 1.",
                "In 350 meters. Turn 2 onto Road 2.", "In 150 meters. Turn 2 onto Road 2.", "Turn 2.",
            ),
            spoken,
        )
    }

    @Test
    fun arrivalOnce() {
        val p = prompter()
        assertEquals("You have arrived", p.next(input(2, 3.0, arrived = true)))
        assertNull(p.next(input(2, 3.0, arrived = true)))
        assertNull(p.next(input(2, 3.0)))
        val de = VoicePrompter(route("a"), NavLanguage.GERMAN)
        assertEquals("Sie haben Ihr Ziel erreicht", de.next(input(0, 0.0, arrived = true)))
        assertNull(de.next(input(0, 0.0, arrived = true)))
    }

    @Test
    fun offRouteIsSilent() {
        val p = prompter()
        assertNull(p.next(input(0, 100.0, off = true)))
        assertNull(p.next(input(0, 20.0, off = true)))
        // Back on the route: the announcement that was due is spoken now
        assertEquals("Turn 0.", p.next(input(0, 20.0)))
    }

    @Test
    fun replaceRouteResets() {
        val p = prompter()
        assertEquals("Turn 0.", p.next(input(0, 10.0)))
        assertNull(p.next(input(0, 10.0)))
        p.replaceRoute(route("x", "y"))
        assertEquals("Turn 0.", p.next(input(0, 10.0)))
        assertEquals("x", p.next(input(1, 900.0)))
        p.replaceRoute(route("x"))
        assertEquals("You have arrived", p.next(input(0, 0.0, arrived = true)))
        p.replaceRoute(route("x"))
        assertEquals("You have arrived", p.next(input(0, 0.0, arrived = true)))
    }

    @Test
    fun standingStillAtAThresholdDoesNotRepeat() {
        // Speed 0 counts as unknown (13.9 m/s): far at 459 m, near at 222 m, now at 118 m
        val p = prompter()
        assertEquals("In 300 meters. Turn 0 onto Road 0.", p.next(input(0, 300.0, speed = 0f)))
        repeat(20) { assertNull(p.next(input(0, 300.0, speed = 0f))) }
        assertEquals("In 200 meters. Turn 0 onto Road 0.", p.next(input(0, 200.0, speed = 0f)))
        repeat(20) { assertNull(p.next(input(0, 200.0, speed = 0f))) }
        assertEquals("Turn 0.", p.next(input(0, 39.0, speed = 0f)))
        repeat(20) { assertNull(p.next(input(0, 39.0, speed = 0f))) }
    }

    @Test
    fun germanTexts() {
        val p = VoicePrompter(route("Weiter."), NavLanguage.GERMAN)
        assertEquals("In 300 Metern. Turn 0 onto Road 0.", p.next(input(0, 300.0)))
        assertEquals("Turn 0.", p.next(input(0, 10.0)))
    }

    @Test
    fun missingVerbalPreFallsBackToInstruction() {
        val r = Route(emptyList(), listOf(maneuver(0, null).copy(verbalPre = null)), 1.0, 1.0)
        assertEquals("In 300 meters. Turn 0.", VoicePrompter(r, NavLanguage.ENGLISH).next(input(0, 300.0)))
    }

    @Test
    fun indexOutOfRangeIsSilent() {
        val p = prompter()
        assertNull(p.next(input(5, 10.0)))
        assertNull(p.next(input(-1, 10.0)))
    }

    @Test
    fun instancesShareNoState() {
        val a = prompter()
        val b = prompter()
        assertEquals("Turn 0.", a.next(input(0, 10.0)))
        assertEquals("Turn 0.", b.next(input(0, 10.0)))
    }

    @Test
    fun theTextsToRenderAheadAreTheOnesThatAreSpoken() {
        val p = prompter()
        val ahead = p.upcomingTexts(input(0, 1000.0))
        assertEquals(
            listOf("In 350 meters. Turn 0 onto Road 0.", "In 150 meters. Turn 0 onto Road 0.", "Turn 0.", "Stay on Road 0."),
            ahead,
        )
        // Each of them is then spoken exactly as rendered (the update comes about half a second after the threshold)
        assertEquals(ahead[0], p.next(input(0, 325.0)))
        assertEquals(ahead[1], p.next(input(0, 155.0)))
        assertEquals(ahead[2], p.next(input(0, 39.0)))
        assertEquals(ahead[3], p.next(input(1, 900.0)))
    }

    @Test
    fun stagesAlreadySpokenAreNotRenderedAgain() {
        val p = prompter()
        p.next(input(0, 290.0))
        assertEquals(listOf("In 150 meters. Turn 0 onto Road 0.", "Turn 0.", "Stay on Road 0."), p.upcomingTexts(input(0, 290.0)))
        assertEquals(emptyList<String>(), p.upcomingTexts(input(0, 290.0, off = true)))
        assertEquals(emptyList<String>(), p.upcomingTexts(input(7, 290.0)))
    }

    private fun longPrompter() = VoicePrompter(route(null, null, null, null, null, null), NavLanguage.ENGLISH) { 2.0 }

    @Test
    fun routeStartRendersTheFirstThreeManeuversAhead() {
        val p = longPrompter()
        val texts = p.prefetchTexts(input(0, 1000.0))
        // The next maneuver as before, then the stages of the two after it (from far away: all stages are open)
        val next = p.upcomingTexts(input(0, 1000.0))
        assertEquals(next, texts.take(next.size))
        assertTrue(texts.contains("Turn 1."))
        assertTrue(texts.contains("Turn 2."))
        assertFalse(texts.contains("Turn 3."))
        assertEquals(texts.size, texts.distinct().size)
    }

    @Test
    fun prefetchKeepsTwoAheadAndEndsWithTheRoute() {
        val p = longPrompter()
        val later = p.prefetchTexts(input(2, 500.0))
        assertTrue(later.contains("Turn 2."))
        assertTrue(later.contains("Turn 4."))
        assertFalse(later.contains("Turn 5."))
        assertEquals(emptyList<String>(), p.prefetchTexts(input(2, 500.0, off = true)))
        assertEquals(emptyList<String>(), p.prefetchTexts(input(99, 500.0)))
    }
}
