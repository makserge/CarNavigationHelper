package com.smsoft.carnavigationhelper.nav

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class VoicePrompterTest {

    private fun maneuver(i: Int, post: String?) = Maneuver(
        type = 1, instruction = "Turn $i.", verbalPre = "Turn $i onto Road $i.", verbalPost = post, verbalSuccinct = "Turn $i.",
        streetNames = emptyList(), lengthMeters = 1000.0, timeSeconds = 60.0, beginShapeIndex = i, endShapeIndex = i + 1,
    )

    private fun route(vararg posts: String?) = Route(
        shape = emptyList(),
        maneuvers = posts.mapIndexed { i, p -> maneuver(i, p) },
        distanceMeters = 3000.0, durationSeconds = 180.0,
    )

    private fun input(index: Int, d: Double, speed: Float? = 10f, off: Boolean = false, arrived: Boolean = false) =
        VoiceInput(index, d, speed, off, arrived)

    // A phrase takes 2 s. At 10 m/s (lead model 30 / 12 / 4 s, latency 1.4 s): far at 334 m, near at 154 m, now at 74 m
    private fun prompter() = VoicePrompter(route("Stay on Road 0.", null, "  "), NavLanguage.ENGLISH) { 2.0 }

    @Test
    fun eachThresholdFiresOnce() {
        val p = prompter()
        assertNull(p.next(input(0, 1000.0)))
        assertNull(p.next(input(0, 336.0)))
        assertEquals("In 350 meters. Turn 0 onto Road 0.", p.next(input(0, 333.0)))
        assertNull(p.next(input(0, 250.0)))
        assertEquals("In 150 meters. Turn 0 onto Road 0.", p.next(input(0, 153.0)))
        assertNull(p.next(input(0, 100.0)))
        assertEquals("Turn 0.", p.next(input(0, 73.0)))
        assertNull(p.next(input(0, 20.0)))
        assertNull(p.next(input(0, 5.0)))
    }

    @Test
    fun farThresholdFromSpeedAndCap() {
        // 40 m/s: 33.4 s = 1336 m
        val fast = VoicePrompter(route("a"), NavLanguage.ENGLISH) { 2.0 }
        assertNull(fast.next(input(0, 1350.0, speed = 40f)))
        assertEquals("In 1.5 kilometers. Turn 0 onto Road 0.", fast.next(input(0, 1310.0, speed = 40f)))
        // 80 m/s: capped at 2000 m
        val capped = VoicePrompter(route("a"), NavLanguage.ENGLISH) { 2.0 }
        assertNull(capped.next(input(0, 2100.0, speed = 80f)))
        assertTrue(capped.next(input(0, 2000.0, speed = 80f))!!.startsWith("In 2 kilometers."))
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
    fun thePostIsSkippedOnAShortStretchAndTheAnnouncementFollowsAtOnce() {
        val p = prompter()
        p.next(input(0, 30.0))
        // 250 m to the next maneuver: the post would run into its far prompt (330 m), so it is not said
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
                // The last maneuver has no "now" prompt: the arrival sentence follows
                "In 350 meters. Turn 2 onto Road 2.", "In 150 meters. Turn 2 onto Road 2.",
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
        val p = VoicePrompter(route("Weiter.", null), NavLanguage.GERMAN)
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
            listOf(
                // 17a: the full sentence of the "now" stage too (spoken when nothing was said before; it used to be synthesized on demand)
                "In 350 meters. Turn 0 onto Road 0.", "In 150 meters. Turn 0 onto Road 0.", "In 150 meters. Turn 0.", "Turn 0.", "Turn 0 onto Road 0.", "Stay on Road 0.",
            ),
            ahead,
        )
        // Each of them is then spoken exactly as rendered (the update comes about half a second after the threshold)
        assertEquals(ahead[0], p.next(input(0, 325.0)))
        assertEquals(ahead[1], p.next(input(0, 150.0)))
        assertEquals(ahead[3], p.next(input(0, 39.0)))
        assertEquals(ahead[5], p.next(input(1, 900.0)))
    }

    @Test
    fun stagesAlreadySpokenAreNotRenderedAgain() {
        val p = prompter()
        p.next(input(0, 290.0))
        assertEquals(
            listOf("In 150 meters. Turn 0 onto Road 0.", "In 150 meters. Turn 0.", "Turn 0.", "Stay on Road 0."),
            p.upcomingTexts(input(0, 290.0)),
        )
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

    // ---- 2026-12-10: fewer prompts (fit check, chained maneuvers, multi-cue, post gate, last maneuver) ----

    private fun m(
        pre: String, succinct: String?, post: String? = null, multi: Boolean = false, instruction: String = pre,
        alert: String? = null, length: Double = 1000.0,
    ) = Maneuver(
        type = 1, instruction = instruction, verbalPre = pre, verbalPost = post, streetNames = emptyList(),
        lengthMeters = length, timeSeconds = 60.0, beginShapeIndex = 0, endShapeIndex = 1,
        verbalAlert = alert, verbalSuccinct = succinct, verbalMultiCue = multi,
    )

    private fun routeOf(vararg ms: Maneuver) = Route(emptyList(), ms.toList(), 3000.0, 180.0)

    private val v = 13.9f
    private val turnLeft = "Turn left onto Hauptstrasse."
    private val turnRight = "Turn right onto Nebenstrasse in the village."
    private val arrive = m("You will arrive.", null)

    private fun chainRoute(multi: Boolean = false) = routeOf(
        m(turnLeft, "Turn left.", post = "Continue on Hauptstrasse for a while.", multi = multi),
        m(turnRight, "Turn right."),
        arrive,
    )

    @Test
    fun twoHundredFiftyMetersBetweenTurnsGiveOneShortNearAndOneSuccinctNow() {
        val p = VoicePrompter(chainRoute(), NavLanguage.ENGLISH)
        p.nextPrompt(input(0, 5.0, v))
        // The post would not end before the far prompt of the next maneuver: skipped; one short near prompt follows
        val near = p.nextPrompt(input(1, 250.0, v))!!
        assertEquals("In 250 meters. Turn right.", near.text)
        assertEquals(PromptPriority.ROUTINE, near.priority)
        val now = p.nextPrompt(input(1, 80.0, v))!!
        assertEquals("Turn right.", now.text)
        assertEquals(PromptPriority.URGENT, now.priority)
        assertNull(p.nextPrompt(input(1, 60.0, v)))
        assertTrue(SpeechTime.estimate(near.text) + SpeechTime.estimate(now.text) < 5.0)
    }

    @Test
    fun oneHundredMetersBetweenTurnsGiveExactlyOneSuccinctUrgentPrompt() {
        val p = VoicePrompter(chainRoute(), NavLanguage.ENGLISH)
        p.nextPrompt(input(0, 5.0, v))
        val spoken = ArrayList<Prompt>()
        var d = 100.0
        while (d > 0) { p.nextPrompt(input(1, d, v))?.let { spoken.add(it) }; d -= 10.0 }
        // 10v: a maneuver first seen inside its near zone with nothing said gets its short text at once (not silence until the "now" stage), as the one prompt
        assertEquals(1, spoken.size)
        assertEquals("In 100 meters. Turn right.", spoken[0].text)
        assertEquals(PromptPriority.URGENT, spoken[0].priority)
    }

    @Test
    fun afterAMultiCueManeuverNoFarOrNearPromptFollows() {
        val p = VoicePrompter(chainRoute(multi = true), NavLanguage.ENGLISH)
        // the driver hears the cue of the first maneuver (its long near text with the "then" part)
        var d0 = 1500.0
        val heard = ArrayList<String>()
        while (d0 > 5.0) { p.nextPrompt(input(0, d0, v))?.let { heard.add(it.text) }; d0 -= 10.0 }
        assertTrue(heard.toString(), heard.any { it.startsWith("In ") && it.contains(turnLeft) })
        val aheadAfterCue = p.upcomingTexts(input(1, 1000.0, v))
        val spoken = ArrayList<Prompt>()
        var d = 1000.0
        while (d > 0) { p.nextPrompt(input(1, d, v))?.let { spoken.add(it) }; d -= 10.0 }
        assertEquals(listOf("Turn right."), spoken.map { it.text }.filter { !it.startsWith("Continue") })
        assertTrue(spoken.none { it.text.startsWith("In ") })
        // and the prefetch does not render them either
        assertTrue(aheadAfterCue.none { it.startsWith("In ") })
    }

    // 10v: the cue ("then ...") was never heard when the first maneuver was only passed: the next one gets its prompts as usual
    @Test
    fun aMultiCueThatWasNeverSpokenDoesNotSilenceTheNextManeuver() {
        val p = VoicePrompter(chainRoute(multi = true), NavLanguage.ENGLISH)
        p.nextPrompt(input(0, 5.0, v))
        val spoken = ArrayList<String>()
        var d = 1000.0
        while (d > 0) { p.nextPrompt(input(1, d, v))?.let { spoken.add(it.text) }; d -= 10.0 }
        assertTrue(spoken.toString(), spoken.any { it.startsWith("In ") })
    }

    // The long near text takes 6 s, the short one 1 s; at 10 m/s: near at 194 m, now at 64 m
    private fun fitPrompter() = VoicePrompter(
        routeOf(m("Turn left onto Some Long Street Name Here.", "Turn left."), arrive), NavLanguage.ENGLISH,
        knownSpeechSeconds = { t -> if (t.length > 30) 6.0 else 1.0 },
    )

    @Test
    fun aNearPromptThatDoesNotFitIsSpokenShortOrSkippedAndCountsAsDone() {
        val short = fitPrompter()
        val ahead = short.upcomingTexts(input(0, 130.0, 10f))
        // Long: 130 - 60 = 70 < 75 + 15; short: 130 - 10 = 120 >= 90
        assertEquals("In 150 meters. Turn left.", short.next(input(0, 130.0, 10f)))
        assertTrue(ahead.contains("In 150 meters. Turn left."))
        val none = fitPrompter()
        // neither fits before the "now" stage and nothing was said: the short text comes at once as the last prompt (no silent wait), nothing follows
        assertEquals("In 100 meters. Turn left.", none.next(input(0, 95.0, 10f)))
        assertNull(none.next(input(0, 90.0, 10f)))
        assertNull(none.next(input(0, 70.0, 10f)))
    }

    @Test
    fun thePostIsSpokenOnAThreeKilometerStretchNotOnA300MeterOne() {
        val free = VoicePrompter(chainRoute(), NavLanguage.ENGLISH)
        free.nextPrompt(input(0, 5.0, v))
        assertEquals("Continue on Hauptstrasse for a while.", free.nextPrompt(input(1, 3000.0, v))?.text)
        val busy = VoicePrompter(chainRoute(), NavLanguage.ENGLISH)
        busy.nextPrompt(input(0, 5.0, v))
        val spoken = ArrayList<String>()
        var d = 300.0
        while (d > 0) { busy.nextPrompt(input(1, d, v))?.let { spoken.add(it.text) }; d -= 10.0 }
        assertTrue(spoken.none { it.startsWith("Continue") })
    }

    @Test
    fun theLastManeuverHasNoNowPromptAndTheArrivalIsSaidOnce() {
        val p = VoicePrompter(routeOf(m(turnLeft, "Turn left."), arrive), NavLanguage.ENGLISH)
        p.nextPrompt(input(0, 5.0, v))
        assertNull(p.nextPrompt(input(1, 10.0, v)))
        assertEquals("You have arrived", p.next(input(1, 3.0, v, arrived = true)))
        assertNull(p.next(input(1, 3.0, v, arrived = true)))
    }

    @Test
    fun secondsUntilNextPromptFallsWhileApproachingAndIsLargeAfterNow() {
        val p = VoicePrompter(chainRoute(), NavLanguage.ENGLISH)
        val far = p.secondsUntilNextPrompt(input(0, 1000.0, v))
        val closer = p.secondsUntilNextPrompt(input(0, 600.0, v))
        assertTrue("$far > $closer", far > closer)
        assertTrue(closer > 0.0)
        p.nextPrompt(input(0, 50.0, v))   // "now": every stage of the maneuver is done
        assertTrue(p.secondsUntilNextPrompt(input(0, 50.0, v)) > 20.0)
        // no maneuver after the last one: nothing is due
        assertEquals(VoicePrompter.NO_PROMPT_SECONDS, p.secondsUntilNextPrompt(input(9, 50.0, v)), 0.0)
    }

    @Test
    fun theTextsToRenderAheadContainEveryTextOfTheCases() {
        val p = VoicePrompter(chainRoute(), NavLanguage.ENGLISH)
        p.nextPrompt(input(0, 5.0, v))
        val ahead = p.upcomingTexts(input(1, 250.0, v))
        assertTrue(ahead.toString(), ahead.contains("In 250 meters. Turn right."))
        assertTrue(ahead.contains("Turn right."))
        assertEquals("In 250 meters. Turn right.", p.nextPrompt(input(1, 250.0, v))?.text)
        assertEquals("Turn right.", p.nextPrompt(input(1, 80.0, v))?.text)
    }

    @Test
    fun aRealRenderedLengthChangesTheThresholds() {
        val estimated = VoicePrompter(chainRoute(), NavLanguage.ENGLISH)
        val known = VoicePrompter(chainRoute(), NavLanguage.ENGLISH, knownSpeechSeconds = { 8.0 })
        // 8 s per phrase: far = 13.9 * (30 + 8 + 1) is further out than the estimate (about 3 s)
        assertNull(estimated.next(input(0, 540.0, v)))
        assertTrue(known.next(input(0, 540.0, v))!!.startsWith("In "))
    }
}
