package com.smsoft.carnavigationhelper.nav

import kotlin.math.cos
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

// 17a: motorway interchanges (maneuvers a few hundred meters apart at 100-130 km/h): chained announcements, the map matching that
// does not jump to a later stretch of the route, the zoom by the clock, the route line in two parts
class Interchange17aTest {
    private val v = 130f / 3.6f

    private fun maneuver(type: Int, pre: String, succinct: String?, alert: String? = null, length: Double = 5000.0, multi: Boolean = false) = Maneuver(
        type = type, instruction = pre, verbalPre = pre, verbalPost = null, streetNames = emptyList(), lengthMeters = length, timeSeconds = length / 30.0,
        beginShapeIndex = 0, endShapeIndex = 1, verbalAlert = alert, verbalSuccinct = succinct, verbalMultiCue = multi,
    )

    private val arrive = maneuver(4, "You will arrive.", null)
    private fun exit(gap: Double) = maneuver(20, "Take exit 32 on the right onto A 93 toward Nuernberg.", null, alert = "Take exit 32.", length = gap)
    private val keepLeft = maneuver(24, "Keep left to take A 93 toward Nuernberg.", "Keep left.")

    private fun prompter(gap: Double, notes: MutableList<String> = ArrayList()) =
        VoicePrompter(Route(emptyList(), listOf(exit(gap), keepLeft, arrive), 9000.0, 300.0), NavLanguage.ENGLISH, note = { notes += it })

    private class Spoken(val index: Int, val d: Double, val prompt: Prompt)

    // One fix per second: 3 km before the exit, through it, and on to the fork [gap] meters behind it
    private fun drive(p: VoicePrompter, gap: Double): List<Spoken> {
        val out = ArrayList<Spoken>()
        var d = 3000.0
        while (d > 0.0) { p.nextPrompt(VoiceInput(0, d, v, false, false))?.let { out += Spoken(0, d, it) }; d -= v }
        var e = gap + d
        while (e > 0.0) { p.nextPrompt(VoiceInput(1, e, v, false, false))?.let { out += Spoken(1, e, it) }; e -= v }
        return out
    }

    private fun endsBefore(s: Spoken): Double = s.d - v * (SpeechTime.estimate(s.prompt.text) + AnnounceDistances.LATENCY_SECONDS)

    @Test
    fun aForkThreeHundredMetersBehindAnExitIsSaidWithTheExit() {
        val s = drive(prompter(300.0), 300.0)
        val forExit = s.filter { it.index == 0 }
        assertEquals(3, forExit.size)
        val (far, near, now) = forExit
        // the far prompt is the alert alone, the near and the last one name the fork too
        assertFalse(far.prompt.text, far.prompt.text.contains("Then"))
        assertTrue(near.prompt.text, near.prompt.text.startsWith("In ") && near.prompt.text.endsWith("Then Keep left."))
        assertEquals("Take exit 32. Then Keep left.", now.prompt.text)
        assertEquals(PromptPriority.URGENT, now.prompt.priority)
        // the last word about the fork is over more than 12 s before the fork (it used to START when the exit was passed: 8 s before it at best)
        assertTrue("now ends ${endsBefore(now) / v} s before the exit", endsBefore(now) / v >= 4.5)
        assertTrue((endsBefore(now) + 300.0) / v >= 12.0)
        // the fork itself: no "In ... meters" prompt any more, one short repeat that ends before the point
        val forFork = s.filter { it.index == 1 }
        assertEquals(1, forFork.size)
        assertEquals("Keep left.", forFork[0].prompt.text)
        assertTrue("repeat ends ${endsBefore(forFork[0]) / v} s before the fork", endsBefore(forFork[0]) > 0.0)
    }

    @Test
    fun aRepeatThatWouldRunIntoThePointIsNotSpoken() {
        val notes = ArrayList<String>()
        val p = prompter(100.0, notes)
        // the exit with its cue, 250 m before it (inside its last stage: the short text of both)
        assertEquals("Take exit 32. Then Keep left.", p.nextPrompt(VoiceInput(0, 250.0, v, false, false))?.text)
        // the fork comes 100 m behind the exit; the first fix after the exit is 60 m before it: 1.7 s, the repeat would end at the point
        assertNull(p.nextPrompt(VoiceInput(1, 60.0, v, false, false)))
        assertNull(p.nextPrompt(VoiceInput(1, 24.0, v, false, false)))
        assertTrue(notes.toString(), notes.any { it.contains("skip-heard") })
    }

    @Test
    fun farApartManeuversAndTheDestinationAreNotChained() {
        // 5 km between them: the texts of before
        val s = drive(prompter(5000.0), 5000.0)
        assertTrue(s.none { it.prompt.text.contains("Then") })
        assertEquals("Take exit 32.", s.filter { it.index == 0 }.last().prompt.text)
        assertTrue(s.filter { it.index == 1 }.any { it.prompt.text.startsWith("In ") })
        // the destination 200 m behind a turn has its own sentence: no cue
        val turn = maneuver(15, "Turn left onto Main Street.", "Turn left.", length = 200.0)
        val p = VoicePrompter(Route(emptyList(), listOf(turn, arrive), 400.0, 40.0), NavLanguage.ENGLISH)
        assertEquals("Turn left.", p.nextPrompt(VoiceInput(0, 30.0, 13.9f, false, false))?.text)
        // a "continue" needs no cue either
        val cont = maneuver(8, "Continue on A 3.", "Continue.")
        val q = VoicePrompter(Route(emptyList(), listOf(exit(200.0), cont, arrive), 9000.0, 300.0), NavLanguage.ENGLISH)
        assertEquals("Take exit 32.", q.nextPrompt(VoiceInput(0, 30.0, v, false, false))?.text)
    }

    @Test
    fun theEnginesOwnCueIsNotDoubled() {
        // Valhalla already says "Then ..." in its long text: the long near text is left as it is, the short one gets the own cue
        val multi = maneuver(20, "Take exit 32 on the right. Then keep left to take A 93.", null, alert = "Take exit 32.", length = 300.0, multi = true)
        val p = VoicePrompter(Route(emptyList(), listOf(multi, keepLeft, arrive), 9000.0, 300.0), NavLanguage.ENGLISH)
        val texts = p.upcomingTexts(VoiceInput(0, 2500.0, v, false, false))
        assertTrue(texts.toString(), texts.any { it.endsWith("Take exit 32 on the right. Then keep left to take A 93.") })
        assertTrue(texts.none { it.contains("A 93. Then Keep left.") })
        assertTrue(texts.contains("Take exit 32. Then Keep left."))
    }

    @Test
    fun theChainedTextsAreRenderedAhead() {
        val p = prompter(300.0)
        val ahead = p.prefetchTexts(VoiceInput(0, 2500.0, v, false, false))
        // the last prompt of the exit with its cue, and what the fork gets when the cue was not heard: its short text at the distance it is entered at
        assertTrue(ahead.toString(), ahead.contains("Take exit 32. Then Keep left."))
        assertTrue(ahead.any { it.startsWith("In ") && it.endsWith("Take exit 32. Then Keep left.") })
        assertTrue(ahead.contains("In 300 meters. Keep left."))
        assertTrue(ahead.contains("In 250 meters. Keep left."))
        // the full "now" sentence of a maneuver nothing was said for yet (it used to be synthesized on demand)
        assertTrue(ahead.contains("Take exit 32 on the right onto A 93 toward Nuernberg. Then Keep left."))
        // every text that is then spoken was in a prefetch
        val seen = HashSet<String>()
        var d = 3000.0
        while (d > 0.0) {
            val input = VoiceInput(0, d, v, false, false)
            seen += p.prefetchTexts(input)
            p.nextPrompt(input)?.let { assertTrue("not rendered ahead: ${it.text}", it.text in seen) }
            d -= v
        }
    }

    @Test
    fun theCueWordAndTheRule() {
        assertEquals("Ausfahrt nehmen. Dann Links halten.", ChainCue.join("Ausfahrt nehmen", "Links halten.", NavLanguage.GERMAN))
        assertEquals("Take exit 32. Then Keep left.", ChainCue.join("Take exit 32. ", " Keep left.", NavLanguage.ENGLISH))
        // 271 m "now" distance at 36 m/s: chained up to 271 + 3 s of driving
        assertTrue(ChainCue.chained(300.0, 271.0, 36.1f))
        assertFalse(ChainCue.chained(400.0, 271.0, 36.1f))
        assertFalse(ChainCue.chained(Double.NaN, 271.0, 36.1f))
        assertTrue(ChainCue.worthIt(ManeuverClass.EXIT) && ChainCue.worthIt(ManeuverClass.FORK) && ChainCue.worthIt(ManeuverClass.TURN))
        assertFalse(ChainCue.worthIt(ManeuverClass.CONTINUE) || ChainCue.worthIt(ManeuverClass.MERGE) || ChainCue.worthIt(ManeuverClass.DESTINATION))
    }

    @Test
    fun everyDecisionWritesOneLineWithoutTheWords() {
        val notes = ArrayList<String>()
        val s = drive(prompter(300.0, notes), 300.0)
        val lines = notes.filter { it.startsWith("decide ") }
        assertTrue(lines.size >= s.size)
        assertTrue(lines.none { it.contains("exit", ignoreCase = true) || it.contains("Keep") })
        val now = lines.first { it.contains(" stage=3 now ") }
        for (part in listOf("m=0", "type=20", "v=36.1m/s", "lead=6.0s", "len=29", "cue=yes", "gapNext=300m", "thr=", "spare=", "age=0.0s")) assertTrue("$part in $now", now.contains(part))
        val line = AnnounceDecision.line(
            maneuver = 3, type = 20, stage = 3, what = "now", distanceM = 312.4, rawDistanceM = 330.0, speedMps = 33.1f, gpsSpeedMps = null,
            thresholds = AnnounceThresholds(1400.0, 800.0, 320.0), leadSeconds = 6.0, textLength = 13, totalSeconds = 1.8, renderSeconds = 0.0, fixAgeSeconds = 0.5,
            chained = true, cue = false, gapToNextM = null,
        )
        assertEquals(
            "decide m=3 type=20 stage=3 now d=312m raw=330m v=33.1m/s gps=-m/s thr=1400/800/320m lead=6.0s len=13 total=1.8s render=0.0s spare=7.6s age=0.5s chained=yes cue=no gapNext=-m",
            line,
        )
    }

    // ---- Map matching ----

    private val lat0 = 50.0
    private val lon0 = 8.0
    private val mPerDeg = 6_371_000.0 * Math.PI / 180.0
    private fun pt(x: Double, y: Double) = RoutePoint(lat0 + y / mPerDeg, lon0 + x / (mPerDeg * cos(Math.toRadians(lat0))))

    private fun line(corners: List<Pair<Double, Double>>): Route {
        val shape = ArrayList<RoutePoint>()
        shape += pt(corners[0].first, corners[0].second)
        for (c in 1 until corners.size) {
            val (x0, y0) = corners[c - 1]
            val (x1, y1) = corners[c]
            val n = Math.max(1, Math.round(Math.hypot(x1 - x0, y1 - y0) / 10.0).toInt())
            for (i in 1..n) shape += pt(x0 + (x1 - x0) * i / n, y0 + (y1 - y0) * i / n)
        }
        var total = 0.0
        for (i in 1 until shape.size) total += shape[i - 1].distanceTo(shape[i])
        val ms = listOf(
            Maneuver(1, "start", null, null, emptyList(), total, total / 30.0, 0, shape.size - 1),
            Maneuver(4, "arrive", null, null, emptyList(), 0.0, 0.0, shape.size - 1, shape.size - 1),
        )
        return Route(shape, ms, total, total / 30.0)
    }

    // East for 600 m, 60 m north, back west: the stretch back passes 60 m beside the stretch out (the ramp of an interchange)
    private fun hairpin() = line(listOf(0.0 to 0.0, 600.0 to 0.0, 600.0 to 60.0, 0.0 to 60.0))

    @Test
    fun aPoorFixBesideALaterStretchDoesNotCarryTheProgressAhead() {
        val s = NavigationSession(hairpin())
        assertEquals(200.0, s.update(pt(200.0, 0.0), 30f, 0L).progressMeters, 1.0)
        // 35 m beside the road the car is on, 25 m from the stretch that comes 800 m later along the route
        val st = s.update(pt(230.0, 35.0), 30f, 1_000L)
        assertEquals(230.0, st.progressMeters, 1.0)
        assertFalse(st.offRoute)
        assertEquals(1, s.refusedJumps)
        // and the trip goes on along the road the car is really on
        assertEquals(260.0, s.update(pt(260.0, 2.0), 30f, 2_000L).progressMeters, 1.0)
        assertEquals(1, s.refusedJumps)
    }

    @Test
    fun aMatchAheadTheCarCanHaveReachedIsStillTaken() {
        // a minute without a match in between (no fix): the car can be on the stretch back by now
        val later = NavigationSession(hairpin())
        later.update(pt(200.0, 0.0), 30f, 0L)
        assertEquals(1030.0, later.update(pt(230.0, 35.0), 30f, 60_000L).progressMeters, 2.0)
        assertEquals(0, later.refusedJumps)
        // the car left the route (more than 100 m) and comes back to it far ahead: taken at once
        val r = line(listOf(0.0 to 0.0, 3000.0 to 0.0))
        val back = NavigationSession(r)
        back.update(pt(500.0, 0.0), 30f, 0L)
        assertTrue(back.update(pt(560.0, 150.0), 30f, 2_000L).offRoute)
        val st = back.update(pt(1500.0, 3.0), 30f, 4_000L)
        assertFalse(st.offRoute)
        assertEquals(1500.0, st.progressMeters, 1.0)
        // after a tunnel (the matching was told to start again from the last place seen) any distance is possible
        val tunnel = NavigationSession(hairpin())
        tunnel.update(pt(200.0, 0.0), 30f, 0L)
        tunnel.rewindTo(200.0)
        assertEquals(1030.0, tunnel.update(pt(230.0, 35.0), 30f, 1_000L).progressMeters, 2.0)
    }

    // ---- Zoom ----

    @Test
    fun theZoomMovesByTheClockNotByTheNumberOfCameraMoves() {
        // one update a second: as before
        assertEquals(16.5, AutoZoom.smooth(16.0, 17.5, 1.0), 1e-9)
        assertEquals(AutoZoom.smooth(16.0, 16.2), AutoZoom.smooth(16.0, 16.2, 1.0), 0.0)
        // five updates a second (the dead reckoning): together not more than half a level in that second
        var z = 16.0
        repeat(5) { z = AutoZoom.smooth(z, 20.0, 0.2) }
        assertEquals(16.5, z, 1e-6)
        var down = 18.0
        repeat(5) { down = AutoZoom.smooth(down, 14.0, 0.2) }
        assertEquals(17.5, down, 1e-6)
        // small differences still glide and end inside the dead band
        var near = 16.0
        repeat(50) { near = AutoZoom.smooth(near, 16.3, 0.2) }
        assertTrue(Math.abs(near - 16.3) <= AutoZoom.DEADBAND + 1e-9)
        assertEquals(16.0, AutoZoom.smooth(16.0, 17.0, 0.0), 0.0)
    }

    @Test
    fun atMotorwaySpeedTheJunctionViewShowsEightSecondsOfRoad() {
        // 130 km/h: 289 m, not the 120 m of the town junction view (more than a zoom level less to make tiles for)
        assertEquals(130 / 3.6 * AutoZoom.JUNCTION_MIN_SECONDS, AutoZoom.wantedAheadM(130, 20.0), 1e-9)
        assertEquals(100 / 3.6 * AutoZoom.JUNCTION_MIN_SECONDS, AutoZoom.wantedAheadM(100, 0.0), 1e-9)
        // the maneuver still frames the view while it is farther away than that, and the town view is unchanged
        assertEquals(920.0, AutoZoom.wantedAheadM(130, 800.0), 1e-9)
        assertEquals(120.0, AutoZoom.wantedAheadM(50, 20.0), 1e-9)
        assertEquals(120.0, AutoZoom.wantedAheadM(null, 20.0), 1e-9)
        val car = ZoomView()
        val z130 = AutoZoom.target(130, 0.0, AutoZoomConfig(), car)
        assertTrue("zoom $z130", z130 < AutoZoom.target(40, 0.0, AutoZoomConfig(), car) - 1.0)
    }

    // ---- Route line ----

    @Test
    fun theLongRestOfTheRouteLineIsSetOnlyEveryFewKilometers() {
        val total = 300_000.0
        val split = RouteLineSplit()
        val first = split.reset(0.0, total)
        assertEquals(0.0, first.nearFrom, 0.0)
        assertEquals(RouteLineSplit.CHUNK_M, first.farFrom!!, 0.0)
        var farOnMap = first.farFrom!!
        var farUpdates = 0
        var p = 0.0
        while (p < total) {
            p = minOf(total, p + 72.0) // 2 s at 130 km/h
            val u = split.advance(p, total)
            assertEquals(p, u.nearFrom, 0.0)
            // no gap: the near part reaches the far part as it is on the map (the far part of this update may still be on its way)
            assertTrue("gap at $p: near to ${u.nearTo}, far from $farOnMap", u.nearTo >= minOf(total, farOnMap))
            assertTrue(u.nearTo - p <= RouteLineSplit.CHUNK_M + RouteLineSplit.OVERLAP_M + 1e-6)
            u.farFrom?.let {
                // the new far part starts where the near part of the update BEFORE ended: far ahead of the car
                assertTrue(it >= p + RouteLineSplit.MIN_AHEAD_M - 1e-6 || it >= total)
                assertTrue(it >= farOnMap)
                farOnMap = it
                farUpdates++
            }
            // and the near part always shows the road ahead of the car
            assertTrue(u.nearTo >= minOf(total, p + RouteLineSplit.MIN_AHEAD_M - 72.0))
        }
        // 300 km: about every 3 km instead of every 72 m
        assertTrue("far updates $farUpdates", farUpdates in 80..110)
    }

    @Test
    fun aShortRouteAndAJumpOfTheProgress() {
        val short = RouteLineSplit()
        val u = short.reset(100.0, 1_000.0)
        assertEquals(100.0, u.nearFrom, 0.0)
        assertEquals(1_000.0, u.nearTo, 0.0)
        assertEquals(1_000.0, u.farFrom!!, 0.0) // nothing: the near part is the whole line
        assertNull(short.advance(500.0, 1_000.0).farFrom)
        assertEquals(1_000.0, short.advance(990.0, 1_000.0).nearTo, 0.0)
        // the progress jumps past the start of the far part (a gap in the fixes): the near part is never a line backwards
        val jump = RouteLineSplit()
        jump.reset(0.0, 100_000.0)
        val a = jump.advance(9_000.0, 100_000.0)
        assertTrue(a.nearTo >= a.nearFrom)
        assertNull(a.farFrom)
        val b = jump.advance(9_072.0, 100_000.0)
        assertEquals(9_000.0 + RouteLineSplit.CHUNK_M, b.farFrom!!, 0.0)
        // without a route nothing is kept
        jump.clear()
        assertTrue(jump.farStart.isNaN())
        assertEquals(0.0, jump.advance(0.0, 500.0).nearFrom, 0.0)
    }
}
