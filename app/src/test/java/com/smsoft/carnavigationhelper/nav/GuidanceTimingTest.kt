package com.smsoft.carnavigationhelper.nav

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

// Late guidance fixes 2026-12-11 (review 2026-12-14): lead model, predicted position, no silent wait, spoken forms. Simulated drives with fixes once a second.
class GuidanceTimingTest {
    private fun maneuver(type: Int, pre: String, instruction: String, alert: String? = null, succinct: String? = null, multi: Boolean = false) = Maneuver(
        type = type, instruction = instruction, verbalPre = pre, verbalPost = null, streetNames = emptyList(), lengthMeters = 5000.0, timeSeconds = 100.0,
        beginShapeIndex = 0, endShapeIndex = 1, verbalAlert = alert, verbalSuccinct = succinct, verbalMultiCue = multi,
    )

    private fun route(vararg ms: Maneuver) = Route(emptyList(), ms.toList() + maneuver(4, "You will arrive.", "Arrive."), 9000.0, 300.0)

    private class Spoken(val d: Double, val prompt: Prompt)

    // One fix per second at [v] m/s from [from] down to 0; [age] seconds old; returns every prompt with the distance of its decision
    private fun drive(p: VoicePrompter, v: Float, from: Double, age: Double = 0.0, index: Int = 0): List<Spoken> {
        val out = ArrayList<Spoken>()
        var d = from
        while (d > 0.0) {
            p.nextPrompt(VoiceInput(index, d, v, false, false, fixAgeSeconds = age))?.let { out += Spoken(d, it) }
            d -= v
        }
        return out
    }

    /** Distance before the point at which the speech of [s] is over, with the chain latency of the lead model. */
    private fun endsBefore(s: Spoken, v: Float): Double = s.d - v * (SpeechTime.estimate(s.prompt.text) + AnnounceDistances.LATENCY_SECONDS)

    private val exit = maneuver(
        20, "Take the exit on the right onto A 93 toward Schwandorf-Frohnberg, Nuernberg, Amberg.", "Take exit 32 on the right onto A 93 toward Schwandorf/Frohnberg/Nuernberg/Amberg.",
        alert = "Take exit 32.",
    )

    @Test
    fun theExitOnTheMotorwayAt130KmhIsAnnouncedEarlyAndEndsWithTheLeads() {
        val v = 130f / 3.6f
        val p = VoicePrompter(route(exit), NavLanguage.ENGLISH)
        val s = drive(p, v, 3000.0)
        assertEquals(3, s.size)
        val (far, near, now) = s
        assertTrue("far at ${far.d}", far.d >= 1300.0)
        assertTrue("near at ${near.d}", near.d >= 900.0)
        // the final prompt is the short alert, not the 90 character written instruction
        assertEquals("Take exit 32.", now.prompt.text)
        assertEquals(PromptPriority.URGENT, now.prompt.priority)
        // time between the last word and the exit point: far >= 30 s, near >= 15 s, now >= 5 s (one tick of tolerance)
        assertTrue("far ends ${endsBefore(far, v) / v} s before", endsBefore(far, v) / v >= 29.0)
        assertTrue("near ends ${endsBefore(near, v) / v} s before", endsBefore(near, v) / v >= 14.0)
        assertTrue("now ends ${endsBefore(now, v) / v} s before", endsBefore(now, v) / v >= 4.5)
        assertTrue(now.d > 0.0)
    }

    @Test
    fun theSameTurnInTownAt50KmhKeepsTheTownTiming() {
        val v = 50f / 3.6f
        val turn = maneuver(15, "Turn left onto Main Street.", "Turn left onto Main Street.", alert = "Turn left.", succinct = "Turn left.")
        val s = drive(VoicePrompter(route(turn), NavLanguage.ENGLISH), v, 1500.0)
        assertEquals(3, s.size)
        assertTrue("far at ${s[0].d}", s[0].d in 380.0..600.0)
        assertTrue("near at ${s[1].d}", s[1].d in 180.0..330.0)
        assertEquals("Turn left.", s[2].prompt.text)
        assertTrue("now ends ${endsBefore(s[2], v) / v} s before", endsBefore(s[2], v) / v >= 3.0)
    }

    @Test
    fun theLeadsGrowWithTheSpeedAndTheClass() {
        val exit130 = LeadModel.leads(36.1, ManeuverClass.EXIT)
        assertTrue(exit130.far >= 35.0 && exit130.near >= 18.0 && exit130.now >= 6.0)
        val town = LeadModel.leads(13.9, ManeuverClass.TURN)
        assertEquals(30.0, town.far, 0.01)
        assertEquals(12.0, town.near, 0.01)
        assertEquals(4.0, town.now, 0.01)
        assertTrue(LeadModel.leads(27.8, ManeuverClass.UTURN).near > LeadModel.leads(27.8, ManeuverClass.TURN).near)
        assertTrue(LeadModel.leads(27.8, ManeuverClass.TURN).now >= 6.5)
        for (c in ManeuverClass.entries) for (v in listOf(1.0, 10.0, 25.0, 40.0, 60.0)) {
            val l = LeadModel.leads(v, c)
            assertTrue("$c $v", l.near >= l.now + 6.0 - 1e-9 && l.far >= l.near + 12.0 - 1e-9)
            val slow = LeadModel.leads(10.0, c)
            val fast = LeadModel.leads(40.0, c)
            assertTrue("$c monotonic", fast.far >= slow.far && fast.near >= slow.near && fast.now >= slow.now)
        }
        assertEquals(ManeuverClass.EXIT, ManeuverClass.of(20))
        assertEquals(ManeuverClass.FORK, ManeuverClass.of(24))
        assertEquals(ManeuverClass.UTURN, ManeuverClass.of(12))
        assertEquals(ManeuverClass.ROUNDABOUT_ENTER, ManeuverClass.of(26))
        assertEquals(ManeuverClass.ROUNDABOUT_EXIT, ManeuverClass.of(27))
        assertEquals(ManeuverClass.CONTINUE, ManeuverClass.of(8))
    }

    @Test
    fun theTriggerDistancesOfTheLeadModelAreLaterOnlyAboveTownSpeed() {
        // 130 km/h exit, texts far 4 s / near 7.6 s / now 2.9 s: the preparing prompt comes at 975 m or more (before: 784 m)
        val t = AnnounceDistances.thresholds(36.1f, SpeechSeconds(4.0, 7.6, 2.9), 0.0, LeadModel.leads(36.1, ManeuverClass.EXIT))
        assertTrue("near ${t.near}", t.near > 950.0)
        assertTrue("far ${t.far}", t.far > 1400.0)
        assertTrue("now ${t.now}", t.now > 360.0)
        val old = AnnounceDistances.thresholds(36.1f, SpeechSeconds(4.0, 7.6, 2.9))
        assertEquals(784.0, old.near, 5.0)
    }

    @Test
    fun aLateFixAfterAGapSaysOneShortPromptAtOnceAndNothingAfterThePoint() {
        val v = 130f / 3.6f
        val p = VoicePrompter(route(exit), NavLanguage.ENGLISH)
        // the first fix after a gap is already 250 m before the exit: the far and near stages are gone, one final prompt follows
        val s = drive(p, v, 250.0)
        assertEquals(1, s.size)
        assertEquals(PromptPriority.URGENT, s[0].prompt.priority)
        assertTrue(s[0].d > 0.0)
        // nothing at or after the point
        assertTrue(p.nextPrompt(VoiceInput(0, 0.0, v, false, false)) == null)
    }

    @Test
    fun aManeuverFirstSeenInTheNearZoneIsNotLeftInSilenceUntilNow() {
        val v = 36.1f
        val p = VoicePrompter(route(exit), NavLanguage.ENGLISH)
        // 400 m at 130 km/h, nothing said before: the old rules waited 2.6 s in silence for the "now" stage
        val first = p.nextPrompt(VoiceInput(0, 400.0, v, false, false))
        assertTrue(first != null)
        assertEquals(PromptPriority.URGENT, first!!.priority)
        assertTrue(first.text, first.text.startsWith("In 400"))
        // and no further prompt for this maneuver
        var d = 390.0
        while (d > 0) { assertTrue(p.nextPrompt(VoiceInput(0, d, v, false, false)) == null); d -= 30.0 }
    }

    @Test
    fun aFixThatIsOneSecondOldMakesThePromptComeOneTickEarlier() {
        val v = 36.1f
        fun firstAt(age: Double): Double {
            val p = VoicePrompter(route(exit), NavLanguage.ENGLISH)
            var d = 2500.0
            while (d > 0) {
                if (p.nextPrompt(VoiceInput(0, d, v, false, false, fixAgeSeconds = age)) != null) return d
                d -= 1.0
            }
            return -1.0
        }
        assertEquals(v.toDouble(), firstAt(1.0) - firstAt(0.0), 2.0)
        assertEquals(900.0 - 36.1 * 0.8, PositionPrediction.distance(900.0, 36.1f, 0.8), 0.01)
        assertEquals(0.0, PositionPrediction.distance(10.0, 36.1f, 2.0), 0.0)
        assertEquals(1.0, PositionPrediction.ageSeconds(1_000L, 2_000L), 1e-9)
        assertEquals(2.0, PositionPrediction.ageSeconds(1_000L, 4_500L), 1e-9)
        assertEquals("another clock: no age", 0.0, PositionPrediction.ageSeconds(1_000L, 900_000L), 0.0)
        assertEquals("a fix from the future: no age", 0.0, PositionPrediction.ageSeconds(5_000L, 1_000L), 0.0)
    }

    @Test
    fun aLongGermanSentenceStillEndsBeforeThePoint() {
        val v = 130f / 3.6f
        val de = maneuver(
            20, "Nehmen Sie die Ausfahrt rechts auf die A 93 in Richtung Schwandorf-Frohnberg, Nuernberg und Amberg und bleiben Sie auf der rechten Spur.",
            "Auf B 85 Richtung Schwandorf-Frohnberg/Nuernberg/Amberg ueber die Ausfahrt 32 rechts abfahren.", alert = "An der Ausfahrt 32 rechts abfahren.",
        )
        val s = drive(VoicePrompter(route(de), NavLanguage.GERMAN), v, 3000.0)
        assertTrue(s.size >= 2)
        for (x in s) assertTrue("${x.prompt.text} ends ${endsBefore(x, v)} m before", endsBefore(x, v) > 100.0)
        assertEquals("An der Ausfahrt 32 rechts abfahren.", s.last().prompt.text)
    }

    @Test
    fun aRoundaboutExitWithNoTimeForItsSentenceIsNotSpoken() {
        val ex = maneuver(27, "Take the exit.", "Take the exit.", succinct = "Take the exit.")
        val p = VoicePrompter(route(ex), NavLanguage.ENGLISH)
        assertTrue(p.nextPrompt(VoiceInput(0, 10.0, 7f, false, false)) == null)
        val q = VoicePrompter(route(ex), NavLanguage.ENGLISH)
        assertEquals("Take the exit.", q.nextPrompt(VoiceInput(0, 40.0, 7f, false, false))?.text)
    }

    // ---- 11b: render grace, predicted render time, short fallback (car test 11a: a 105 character near text took 3.0 s on a cold engine and was dropped as late) ----

    @Test
    fun aPromptThatOnlyWaitedForItsOwnRenderIsNotLate() {
        // the 11a case: waited 3181 ms, 3017 ms of it for its own synthesis, valid for 2000 ms
        assertFalse(LatePrompt.isLate(2000L, 3181L, 3017L))
        // it waited behind another prompt: still late
        assertTrue(LatePrompt.isLate(2000L, 3181L, 200L))
        assertTrue(LatePrompt.isLate(600L, 700L, 0L))
        // the forgiven render time is capped
        assertTrue(LatePrompt.isLate(2000L, 9000L, 8000L))
        assertFalse(LatePrompt.isLate(null, 60_000L, 0L))
        assertTrue(LatePrompt.isLate(3000L, 3000L))
        assertFalse(LatePrompt.isLate(3000L, 2999L))
    }

    @Test
    fun theRenderEstimateFollowsTheLogMeasurements() {
        assertEquals(0.3 + 0.026 * 105, RenderEstimate.seconds(105, cold = true), 1e-9)
        assertTrue("105 chars cold ${RenderEstimate.seconds(105, true)}", RenderEstimate.seconds(105, true) in 2.8..3.2)
        assertTrue(RenderEstimate.seconds(26, false) < 0.15)
        assertTrue(RenderEstimate.seconds(26, true) in 0.3..1.2)
    }

    private val coldLong = "In 200 meters. " + "Nehmen Sie die Ausfahrt rechts auf die A 6 in Richtung Heilbronn und Mannheim und bleiben Sie anschliessend auf der rechten Spur."

    private fun exitA6() = maneuver(
        20, coldLong.removePrefix("In 200 meters. "), "Ausfahrt 67 rechts abfahren auf die A 6 nach Heilbronn.",
        alert = "Ausfahrt 67.", succinct = "Ausfahrt 67 nehmen.",
    )

    private fun spokenWithColdEngine(v: Float, from: Double, language: NavLanguage = NavLanguage.GERMAN, cold: Boolean = true): List<Spoken> {
        val notes = ArrayList<String>()
        val p = VoicePrompter(
            route(exitA6()), language,
            renderSeconds = { t -> if (cold) RenderEstimate.seconds(t.trim().length, true) else 0.1 },
            note = { notes += it },
        )
        return drive(p, v, from)
    }

    @Test
    fun aColdEngineAt50KmhStillGetsANearPromptShortenedWhenTheLongOneCannotBeReady() {
        val v = 14f
        val s = spokenWithColdEngine(v, 1200.0)
        val near = s.firstOrNull { it.prompt.priority == PromptPriority.ROUTINE && it.d < 500.0 }
        assertTrue("a near prompt is spoken: ${s.map { it.d.toInt().toString() + ":" + it.prompt.text }}", near != null)
        // never after the point, and the final prompt follows
        for (x in s) assertTrue(x.d > 0.0)
        assertTrue(s.last().prompt.priority == PromptPriority.URGENT)
    }

    @Test
    fun aColdEngineAt130KmhGivesFarNearAndFinalAllBeforeThePoint() {
        val v = 130f / 3.6f
        val s = spokenWithColdEngine(v, 3000.0)
        assertTrue(s.size >= 2)
        for (x in s) assertTrue("${x.prompt.text} at ${x.d}", x.d > 0.0)
        // every prompt starts early enough that the render (predicted) and the speech are over before the final stage of the maneuver
        val last = s.last()
        assertEquals(PromptPriority.URGENT, last.prompt.priority)
        val near = s[s.size - 2]
        assertTrue("near ${near.d} m, final ${last.d} m", near.d > last.d + v * 1.5)
    }

    @Test
    fun theLongTextIsReplacedByTheShortOneWhenItsPredictedRenderDoesNotFit() {
        val notes = ArrayList<String>()
        val v = 14f
        // near zone: the long German text (about 130 characters) would take about 3.7 s to synthesize on a cold engine
        val p = VoicePrompter(route(exitA6()), NavLanguage.GERMAN, renderSeconds = { t -> RenderEstimate.seconds(t.trim().length, true) }, note = { notes += it })
        val s = drive(p, v, 800.0)
        val nearIdx = s.indexOfFirst { it.prompt.priority == PromptPriority.ROUTINE && it.d < 450.0 }
        // with a warm engine the same drive speaks the long text
        val warm = drive(VoicePrompter(route(exitA6()), NavLanguage.GERMAN, renderSeconds = { 0.1 }), v, 800.0)
        val warmNear = warm.first { it.prompt.priority == PromptPriority.ROUTINE && it.d < 450.0 }
        assertTrue(warmNear.prompt.text.length > 80)
        if (nearIdx >= 0) assertTrue("cold near text is shorter: ${s[nearIdx].prompt.text}", s[nearIdx].prompt.text.length < warmNear.prompt.text.length)
    }

    @Test
    fun theNearPromptIsNeverSpokenAfterTheManeuverEvenWithAGapInTheFixes() {
        val v = 36f
        val p = VoicePrompter(route(exitA6()), NavLanguage.GERMAN, renderSeconds = { 3.0 })
        // fixes: 1500 m, then a 6 s gap, then 20 m (the point is nearly reached)
        val out = ArrayList<Prompt>()
        for (d in listOf(1500.0, 1280.0, 1000.0, 784.0, 568.0, 352.0, 136.0, 20.0)) p.nextPrompt(VoiceInput(0, d, v, false, false))?.let { out += it }
        assertTrue(p.nextPrompt(VoiceInput(0, 0.0, v, false, false)) == null)
        assertTrue(out.size <= 3)
    }
}
