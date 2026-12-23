package com.smsoft.carnavigationhelper.nav

/**
 * What the prompter needs from the navigation state, once a second.
 * [maneuverIndex] is the index of the next maneuver in [Route.maneuvers].
 */
data class VoiceInput(
    val maneuverIndex: Int,
    val distanceToManeuverMeters: Double,
    val speedMps: Float?,
    val offRoute: Boolean,
    val arrived: Boolean,
    /** Seconds since the fix this input comes from (the car has driven on meanwhile); 0 = fresh or unknown. */
    val fixAgeSeconds: Double = 0.0,
)

/** The distances (meters to the maneuver) at which the three announcements start. */
data class AnnounceThresholds(val far: Double, val near: Double, val now: Double)

/** How long the spoken phrase of each stage takes, in seconds. */
data class SpeechSeconds(val far: Double, val near: Double, val now: Double) {
    companion object {
        val DEFAULT = SpeechSeconds(far = 4.0, near = 4.0, now = 2.0)
    }
}

/** Estimate of the time a phrase takes to be spoken (pure, unit-tested). */
object SpeechTime {
    const val CHARS_PER_SECOND = 14.0
    /** Start and end of the sound. */
    const val PAD_SECONDS = 0.4

    fun estimate(text: String): Double = PAD_SECONDS + text.trim().length / CHARS_PER_SECOND
}

/**
 * Distance thresholds of the prompts (pure, unit-tested). They follow the speed: each prompt starts a lead time before
 * the maneuver (seconds of travel) plus the time the phrase takes to speak plus a small allowance for the update
 * interval and the start of the sound, converted to meters at the smoothed speed and kept inside sane limits.
 */
object AnnounceDistances {
    const val FAR_LEAD_SECONDS = 30.0
    /** The "prepare" prompt. */
    const val NEAR_LEAD_SECONDS = 13.0
    /** The "now" prompt. */
    const val NOW_LEAD_SECONDS = 5.5
    /** Update interval (1 s, half of it on average) and start of the sound. */
    const val ALLOWANCE_SECONDS = 1.0

    /** 10v lead model: tick (0.5 s) and start of the sound (0.4 s) and the rest of the chain; replaces [ALLOWANCE_SECONDS] when leads by speed are given. */
    const val LATENCY_SECONDS = 1.4

    const val FAR_MAX_METERS = 2000.0
    const val NEAR_MIN_METERS = 120.0
    const val NEAR_MAX_METERS = 1200.0
    const val NOW_MIN_METERS = 60.0
    const val NOW_MAX_METERS = 500.0
    const val MIN_GAP_METERS = 60.0

    /**
     * [extraStartSeconds]: the first word comes this much later than usual after the prompt was handed over (the wake
     * pre-roll of a path that is not proven awake, [PathWake.extraStartDelayMs]): the prompt starts that much earlier.
     */
    fun thresholds(
        speedMps: Float,
        speech: SpeechSeconds = SpeechSeconds.DEFAULT,
        extraStartSeconds: Double = 0.0,
        /** Lead times by speed and maneuver class ([LeadModel]); null = the fixed leads of before. */
        leads: Leads? = null,
    ): AnnounceThresholds {
        val v = if (speedMps.isNaN() || speedMps <= 0f) VoicePrompter.DEFAULT_SPEED_MPS.toDouble() else speedMps.toDouble()
        val lag = AudioLag.seconds() + (if (extraStartSeconds.isNaN()) 0.0 else extraStartSeconds.coerceIn(0.0, PathWake.MAX_MS / 1000.0))
        val lf = leads?.far ?: FAR_LEAD_SECONDS
        val ln = leads?.near ?: NEAR_LEAD_SECONDS
        val lw = leads?.now ?: NOW_LEAD_SECONDS
        val allowance = if (leads != null) LATENCY_SECONDS else ALLOWANCE_SECONDS
        val now = (v * (lw + speech.now + allowance + lag)).coerceIn(NOW_MIN_METERS, NOW_MAX_METERS)
        val near = (v * (ln + speech.near + allowance + lag)).coerceIn(NEAR_MIN_METERS, NEAR_MAX_METERS)
            .coerceAtLeast(now + MIN_GAP_METERS)
        val far = (v * (lf + speech.far + allowance + lag)).coerceAtMost(FAR_MAX_METERS)
            .coerceAtLeast(near + VoicePrompter.FAR_NEAR_GAP_METERS)
        return AnnounceThresholds(far = far, near = near, now = now)
    }
}


/**
 * Maneuvers that follow each other too closely for an announcement of their own (pure, unit-tested; 17a). On a motorway
 * interchange the next maneuver is often a few hundred meters behind the one before: its first prompt could only start when
 * the one before was passed, and at 100-130 km/h it then ended at the point or after it. Such a maneuver is said together
 * with the one before it ("Take exit 12. Then keep left."), early enough for both.
 */
object ChainCue {
    /**
     * The next maneuver is chained when the stretch between the two is shorter than its own "now" distance plus this many
     * seconds of driving: it would be entered inside (or right before) its last stage.
     */
    const val MARGIN_SECONDS = 3.0

    fun word(language: NavLanguage): String = when (language) {
        NavLanguage.ENGLISH -> "Then"
        NavLanguage.GERMAN -> "Dann"
    }

    /** True when a maneuver [gapMeters] behind the one before is chained to it ([nextNowMeters]: its "now" distance at [speedMps]). */
    fun chained(gapMeters: Double, nextNowMeters: Double, speedMps: Float): Boolean =
        gapMeters.isFinite() && gapMeters >= 0.0 && gapMeters <= nextNowMeters + speedMps.coerceAtLeast(0f) * MARGIN_SECONDS

    /** The kinds of maneuver that are worth a cue (a "continue" or a merge needs no action, the destination has its own sentence). */
    fun worthIt(c: ManeuverClass): Boolean = when (c) {
        ManeuverClass.TURN, ManeuverClass.SHARP, ManeuverClass.UTURN, ManeuverClass.SLIGHT, ManeuverClass.EXIT, ManeuverClass.FORK,
        ManeuverClass.ROUNDABOUT_ENTER -> true
        else -> false
    }

    /** "[first] Then [next]" (the first sentence gets its full stop when it has none). */
    fun join(first: String, next: String, language: NavLanguage): String {
        val a = first.trim()
        val stop = if (a.isEmpty() || a.last() in ".!?") "" else "."
        return a + stop + " " + word(language) + " " + next.trim()
    }
}

/**
 * Decides what to say and when. Each maneuver gets at most three announcements: far (about 30 s ahead, at most
 * 1500 m), near (about 13 s ahead) and "now" (about 5 s ahead), each plus the time the phrase takes, see [AnnounceDistances].
 * A threshold already passed when an update arrives is skipped, only the closest one is spoken.
 *
 * Rules against too many prompts (2026-12-10): far and near are spoken only if they end before the next stage of the
 * maneuver ([fits]; the long text first, then the short one, else the stage is skipped silently); a maneuver entered
 * within its near zone ("chained") gets one short near prompt at most; after a multi-cue maneuver no far/near prompt
 * follows; the "now" prompt is the succinct text (the full instruction only when nothing was said before and there is
 * time); the verbalPost is spoken only on a free road; the last maneuver has no "now" prompt (the arrival sentence
 * follows once). Not thread-safe, one instance per navigation session.
 */
class VoicePrompter(
    route: Route,
    private val language: NavLanguage,
    /** Seconds the first word of a prompt started now would come later than usual ([Speaker.extraStartDelaySeconds]). */
    private val extraStartSeconds: () -> Double = { 0.0 },
    /** Predicted seconds the synthesis of a text takes (0 when it is rendered already, see [Speaker.predictedRenderSeconds]); counts in the fit of a prompt. */
    private val renderSeconds: (String) -> Double = { 0.0 },
    /** A line for the diagnostics log: why a prompt was shortened or spoken at once. */
    private val note: (String) -> Unit = {},
    /** The length in seconds of a phrase when it is known (rendered audio), else null: it is estimated from the text. Last: tests pass it as a trailing lambda. */
    private val knownSpeechSeconds: (String) -> Double? = { null },
) {

    companion object {
        const val DEFAULT_SPEED_MPS = 13.9f
        const val MIN_SPEED_MPS = 2f
        internal const val FAR_NEAR_GAP_METERS = 100.0
        private const val SPEED_SMOOTHING = 0.3f
        /** A rising speed is followed faster (an accelerating car gets earlier prompts), a GPS dip only slowly. */
        private const val SPEED_SMOOTHING_RISING = 0.6f
        // The distance used for a maneuver that is not the next one: every stage of it still lies ahead
        internal const val FAR_AWAY_METERS = 100_000.0

        /** Pause kept between the end of a prompt and the start of the next stage of the same maneuver. */
        const val GAP_SECONDS = 1.5
        /** The full instruction of the "now" stage needs this much time on top of its length. */
        const val FULL_NOW_MARGIN_SECONDS = 1.0
        /** A verbalPost or a "now" prompt that waits this long after it was handed over is out of date. */
        const val POST_VALID_MS = 3000L
        const val NOW_VALID_MS = 3000L
        /** Never shorter: the render of a prompt takes some hundred ms. */
        const val MIN_VALID_MS = 1500L
        /** [secondsUntilNextPrompt] when no prompt is due any more. */
        const val NO_PROMPT_SECONDS = 3600.0

        /** Said after the ding, before a new route is calculated (the car is more than [REROUTE_DISTANCE_M] from the route). */
        fun reroutingText(language: NavLanguage): String = when (language) {
            NavLanguage.ENGLISH -> "Rerouting"
            NavLanguage.GERMAN -> "Neue Route wird berechnet"
        }

        /** The sentence at the destination (known from the start of a route, so it is rendered ahead with the first prompts). */
        fun arrivalText(language: NavLanguage): String = when (language) {
            NavLanguage.ENGLISH -> "You have arrived"
            NavLanguage.GERMAN -> "Sie haben Ihr Ziel erreicht"
        }
    }

    private var maneuvers: List<Maneuver> = route.maneuvers

    // Speed smoothed over the last updates (a GPS speed jumps); null until a valid speed was seen
    private var smoothedSpeed: Float? = null

    private fun validSpeed(input: VoiceInput): Float? = input.speedMps?.takeIf { it >= MIN_SPEED_MPS }

    // The speed the thresholds use: the smoothed one including the new value ([update]), or the default
    private fun effectiveSpeed(input: VoiceInput, update: Boolean): Float {
        val raw = validSpeed(input)
        val previous = smoothedSpeed
        val value = when {
            raw == null -> previous ?: DEFAULT_SPEED_MPS
            previous == null -> raw
            else -> previous + (if (raw > previous) SPEED_SMOOTHING_RISING else SPEED_SMOOTHING) * (raw - previous)
        }
        if (update && raw != null) smoothedSpeed = value
        return value
    }

    private fun speechSeconds(text: String): Double = knownSpeechSeconds(text)?.takeIf { it > 0.0 } ?: SpeechTime.estimate(text)

    /** T(text): the time from the hand-over until the last word of [text] is over (speech, start delay, audio lag). */
    fun totalSeconds(text: String): Double {
        val extra = extraStartSeconds().let { if (it.isNaN()) 0.0 else it.coerceIn(0.0, PathWake.MAX_MS / 1000.0) }
        val render = renderSeconds(text).let { if (it.isNaN()) 0.0 else it.coerceIn(0.0, 6.0) }
        return speechSeconds(text) + extra + AudioLag.seconds() + render
    }

    // ---- The texts of a maneuver ----

    private fun preText(m: Maneuver): String = (m.verbalPre?.takeIf { it.isNotBlank() } ?: m.instruction).trim()
    private fun alertText(m: Maneuver): String = (m.verbalAlert?.takeIf { it.isNotBlank() } ?: preText(m)).trim()
    // 10v: the spoken form (verbalPre) before the written instruction ("/" and "2." in it), and the alert ("Take exit 32.") before the long text
    private fun fullNowText(m: Maneuver): String = preText(m).ifBlank { m.instruction }.trim()
    private fun succinctText(m: Maneuver): String =
        (m.verbalSuccinct?.takeIf { it.isNotBlank() } ?: m.verbalAlert?.takeIf { it.isNotBlank() } ?: fullNowText(m)).trim()
    private fun inDistance(d: Double) = DistancePhrases.inDistance(d, language) + ". "

    private fun thresholdsFor(index: Int, speed: Float): AnnounceThresholds {
        val m = maneuvers[index]
        // The distance phrase of the far and near prompts is about "In 500 meters. " long
        val dist = inDistance(500.0)
        val far = speechSeconds(dist + alertText(m))
        val near = speechSeconds(dist + nearLongBody(index, speed))
        // With a chained maneuver the "now" prompt says both: it is longer and starts that much earlier
        val now = speechSeconds(nowText(index, speed))
        return AnnounceDistances.thresholds(speed, SpeechSeconds(far = far, near = near, now = now), extraStartSeconds(), leadsFor(m, speed))
    }

    // ---- Chained maneuvers ([ChainCue]) ----

    /** The "now" distance of maneuver [index] on its own (its succinct text, no cue): what decides whether it is chained to the one before. */
    private fun plainNowMeters(index: Int, speed: Float): Double {
        val m = maneuvers[index]
        return AnnounceDistances.thresholds(
            speed, SpeechSeconds(SpeechSeconds.DEFAULT.far, SpeechSeconds.DEFAULT.near, speechSeconds(succinctText(m))), extraStartSeconds(), leadsFor(m, speed),
        ).now
    }

    /** The succinct text of the maneuver after [index] when it follows too closely for prompts of its own, else null. Never the destination. */
    private fun cueAfter(index: Int, speed: Float): String? {
        val next = index + 1
        if (index < 0 || next >= maneuvers.lastIndex) return null
        val b = maneuvers[next]
        if (!ChainCue.worthIt(ManeuverClass.of(b.type))) return null
        if (!ChainCue.chained(maneuvers[index].lengthMeters, plainNowMeters(next, speed), speed)) return null
        val text = succinctText(b)
        return if (text.isBlank()) null else text
    }

    // The engine's own cue is in the long text already ("..., then turn right")
    private fun engineCue(m: Maneuver): Boolean = m.verbalMultiCue && m.verbalPre?.isNotBlank() == true

    private fun withCue(text: String, cue: String?): String = if (cue == null) text else ChainCue.join(text, cue, language)

    /** The long near text without its distance: the spoken instruction, with the cue unless the engine put its own into it. */
    private fun nearLongBody(index: Int, speed: Float): String {
        val m = maneuvers[index]
        return if (engineCue(m)) preText(m) else withCue(preText(m), cueAfter(index, speed))
    }

    /** The short near text without its distance. */
    private fun nearShortBody(index: Int, speed: Float): String = withCue(succinctText(maneuvers[index]), cueAfter(index, speed))

    /** The "now" text: succinct, with the chained maneuver after it. */
    private fun nowText(index: Int, speed: Float): String = withCue(succinctText(maneuvers[index]), cueAfter(index, speed))

    /** The full "now" text (nothing was said before and there is time). */
    private fun fullNowBody(index: Int, speed: Float): String {
        val m = maneuvers[index]
        return if (engineCue(m)) fullNowText(m) else withCue(fullNowText(m), cueAfter(index, speed))
    }

    private fun leadsFor(m: Maneuver, speed: Float): Leads = LeadModel.leads(speed.toDouble(), ManeuverClass.of(m.type))

    // The cue of the maneuver before ("..., then turn right": the engine's multi-cue or the own [ChainCue]) counts only when the driver heard it
    private fun multiCuePrevious(index: Int): Boolean = index > 0 && cueSpoken[index - 1]

    // Per maneuver: the highest stage spoken or skipped (0 none, 1 far, 2 near, 3 now)
    private var stages = IntArray(route.maneuvers.size)
    private var postDone = BooleanArray(route.maneuvers.size)
    // A far or near prompt was spoken for the maneuver
    private var farNearSpoken = BooleanArray(route.maneuvers.size)
    // The spoken cue of a multi-cue maneuver was heard
    private var cueSpoken = BooleanArray(route.maneuvers.size)
    // The stage logic ran for the maneuver at least once
    private var seen = BooleanArray(route.maneuvers.size)
    // The maneuver that became the next one because the one before was passed (chained when it is near at once)
    private var enteredByPass = -1
    private var lastIndex = -1
    private var arrivedSpoken = false

    fun replaceRoute(route: Route) {
        maneuvers = route.maneuvers
        stages = IntArray(maneuvers.size)
        postDone = BooleanArray(maneuvers.size)
        farNearSpoken = BooleanArray(maneuvers.size)
        cueSpoken = BooleanArray(maneuvers.size)
        seen = BooleanArray(maneuvers.size)
        enteredByPass = -1
        lastIndex = -1
        arrivedSpoken = false
    }

    // Seconds the prompt [text] at distance [d] could still wait: it must end [GAP_SECONDS] before [trigger] (the start of the next stage)
    private fun slackSeconds(text: String, d: Double, speed: Float, trigger: Double): Double =
        (d - speed * totalSeconds(text) - trigger) / speed - GAP_SECONDS

    /** True when [text] spoken at distance [d] ends at least [GAP_SECONDS] before [trigger]. */
    private fun fits(text: String, d: Double, speed: Float, trigger: Double): Boolean = slackSeconds(text, d, speed, trigger) >= 0.0

    /**
     * The texts that will most likely be spoken for the maneuver of [input] and after it (pure, for the prefetch):
     * the stages not spoken yet (far, near in the long and the short form, "now"), with the distance at their threshold
     * at the current speed, and the verbalPost. Far and near are a guess (the distance is rounded when it is said); a
     * miss only costs render time.
     */
    fun upcomingTexts(input: VoiceInput): List<String> {
        if (arrivedSpoken || input.offRoute) return emptyList()
        val index = input.maneuverIndex
        if (index < 0 || index >= maneuvers.size) return emptyList()
        val m = maneuvers[index]
        val speed = effectiveSpeed(input, update = false)
        val t = thresholdsFor(index, speed)
        val d = PositionPrediction.distance(input.distanceToManeuverMeters, speed, input.fixAgeSeconds)
        val done = stages[index]
        val out = ArrayList<String>()
        // The update comes once a second: the stage starts about half a second of driving after its threshold
        fun at(threshold: Double) = minOf(d, threshold - speed * 0.5)
        if (!multiCuePrevious(index)) {
            if (done < 1 && d > t.near) out.add(inDistance(at(t.far)) + alertText(m))
            if (done < 2 && d > t.now) {
                out.add(inDistance(at(t.near)) + nearLongBody(index, speed))
                out.add(inDistance(at(t.near)) + nearShortBody(index, speed))
            }
        }
        if (done < 3 && index != maneuvers.lastIndex) {
            out.add(nowText(index, speed))
            // Heard with the maneuver before: the repeat may be the plain text (see nextPrompt)
            if (multiCuePrevious(index)) out.add(succinctText(m))
            // Nothing said for it yet: the "now" stage may speak the full sentence (it used to be synthesized on demand, up to 3 s late)
            else if (!farNearSpoken[index]) out.add(fullNowBody(index, speed))
        }
        val post = m.verbalPost
        if (post != null && post.isNotBlank() && !postDone[index]) out.add(post.trim())
        return out.distinct()
    }

    /**
     * The texts to render ahead for the next maneuver of [input] and the ones after it ([PromptPrefetch.WINDOW] in all, pure).
     * The next one uses the live distance, the later ones are guessed from far away (all their stages are still open).
     */
    fun prefetchTexts(input: VoiceInput, window: Int = PromptPrefetch.WINDOW): List<String> {
        val out = ArrayList<String>()
        for (i in PromptPrefetch.indices(input.maneuverIndex, maneuvers.size, window)) {
            val at = if (i == input.maneuverIndex) input else input.copy(maneuverIndex = i, distanceToManeuverMeters = FAR_AWAY_METERS)
            out.addAll(upcomingTexts(at))
            if (i > input.maneuverIndex) out.addAll(entryTexts(i, input))
            // 11b: the distance in the far / near text depends on the speed at the moment of the trigger: the neighbours (-20 % / +20 %) are rendered too, so a
            // long near text is not synthesized on demand (a miss cost 3 s on a cold engine)
            if (i == input.maneuverIndex && input.distanceToManeuverMeters < FAR_AWAY_METERS) {
                val v = effectiveSpeed(input, update = false)
                for (f in listOf(0.8f, 1.2f)) out.addAll(upcomingTexts(input.copy(speedMps = v * f)))
            }
        }
        return out.distinct()
    }

    /**
     * The short near text a maneuver gets when it is entered inside its near zone (pure, for the prefetch): the distance it
     * is entered at is known ahead, it is the length of the maneuver before it. So the text of "the next one comes at once"
     * is in the cache when it is due instead of being synthesized behind a prefetch (announce.log 2026-12-16: an urgent
     * prompt dropped as stale after 3.2 s). The distance is spoken in steps of 50 m, the update comes once a second: the
     * texts for the first and the second update after the pass.
     */
    internal fun entryTexts(index: Int, input: VoiceInput): List<String> {
        if (index <= 0 || index >= maneuvers.size) return emptyList()
        val speed = effectiveSpeed(input, update = false)
        val entry = maneuvers[index - 1].lengthMeters
        val t = thresholdsFor(index, speed)
        if (!entry.isFinite() || entry <= 0.0 || entry > t.near) return emptyList()
        val out = ArrayList<String>()
        for (seconds in listOf(0.5, 1.5)) {
            val d = entry - speed * seconds
            if (d > 0.0) out.add(inDistance(d) + nearShortBody(index, speed))
        }
        return out.distinct()
    }

    /**
     * Seconds until the next prompt of the route is due (pure): the next stage not spoken yet of the maneuver of
     * [input] at its threshold; when all stages are done the far stage of the maneuver after it. 0 when it is due
     * already, [NO_PROMPT_SECONDS] when nothing follows.
     */
    fun secondsUntilNextPrompt(input: VoiceInput): Double {
        if (arrivedSpoken || input.offRoute) return NO_PROMPT_SECONDS
        val index = input.maneuverIndex
        if (index < 0 || index >= maneuvers.size) return NO_PROMPT_SECONDS
        val speed = effectiveSpeed(input, update = false)
        val m = maneuvers[index]
        val d = PositionPrediction.distance(input.distanceToManeuverMeters, speed, input.fixAgeSeconds)
        val t = thresholdsFor(index, speed)
        val done = stages[index]
        val last = index == maneuvers.lastIndex
        // The last maneuver has no "now" prompt: nothing but the arrival follows once its near stage is over
        val threshold = when {
            done < 1 -> t.far
            done < 2 -> t.near
            done < 3 && !last -> t.now
            else -> null
        }
        if (threshold != null) return ((d - threshold) / speed).coerceAtLeast(0.0)
        val nextIndex = index + 1
        if (nextIndex >= maneuvers.size) return NO_PROMPT_SECONDS
        val nextFar = thresholdsFor(nextIndex, speed).far
        return ((d + m.lengthMeters - nextFar) / speed).coerceAtLeast(0.0)
    }

    /** The text to speak now, or null. */
    fun next(input: VoiceInput): String? = nextPrompt(input)?.text

    /**
     * The prompt to speak now, or null. The "now" stage of a maneuver is [PromptPriority.URGENT]: it may cut a
     * routine prompt that is still being spoken; everything else is routine and waits for the open prompts.
     */
    fun nextPrompt(input: VoiceInput): Prompt? {
        if (arrivedSpoken) return null
        if (input.arrived) {
            arrivedSpoken = true
            return Prompt(arrivalText(language), key = "arrival")
        }
        if (input.offRoute) return null
        val index = input.maneuverIndex
        if (index < 0 || index >= maneuvers.size) return null
        val speed = effectiveSpeed(input, update = true)
        // The fix is a little old when it is used: the car has driven on (prompt decision only, never the map or the route progress)
        val d = PositionPrediction.distance(input.distanceToManeuverMeters, speed, input.fixAgeSeconds)
        val t = thresholdsFor(index, speed)

        // A maneuver was passed: its verbalPost is said once, and only when the road to the next maneuver is free
        var post: Prompt? = null
        if (lastIndex in 0 until index) {
            val passed = index - 1
            for (i in lastIndex..passed) stages[i] = 3
            lastIndex = index
            enteredByPass = index
            if (!postDone[passed]) {
                postDone[passed] = true
                val text = maneuvers[passed].verbalPost?.trim()
                if (!text.isNullOrBlank() && d - speed * (totalSeconds(text) + GAP_SECONDS) > t.far) {
                    post = Prompt(text, key = "post$passed", validForMs = POST_VALID_MS)
                }
            }
        }
        if (lastIndex < 0 || index < lastIndex) lastIndex = index
        if (post != null) return post

        val stage = when {
            d < t.now -> 3
            d <= t.near -> 2
            d <= t.far -> 1
            else -> 0
        }
        val firstLook = !seen[index]
        seen[index] = true
        val chained = firstLook && enteredByPass == index && stage >= 2
        if (stage <= stages[index]) return null
        stages[index] = stage

        val m = maneuvers[index]
        val key = "m$index"
        val cue = cueAfter(index, speed)
        if (stage == 3) {
            // The arrival sentence says it: no "now" prompt for the last maneuver
            if (index == maneuvers.lastIndex) return null
            // A roundabout exit follows the entry prompt that named it: spoken only when there is time for the whole sentence
            if (m.type == 27 && d / speed < totalSeconds(succinctText(m)) + FULL_NOW_MARGIN_SECONDS) return null
            val short = nowText(index, speed)
            // The driver heard this maneuver with the one before ("..., then take the exit"): it is repeated only when the
            // repeat ends before the point. Said late it would run into the maneuver (or the one after it)
            if (multiCuePrevious(index) && d / speed < totalSeconds(short) + FULL_NOW_MARGIN_SECONDS) {
                // Without the cue of the maneuver after it the repeat is shorter: that one still has its own prompt then
                val plain = succinctText(m)
                if (cue == null || d / speed < totalSeconds(plain) + FULL_NOW_MARGIN_SECONDS) {
                    decision(index, 3, d, speed, t, "skip-heard", null, input)
                    return null
                }
                decision(index, 3, d, speed, t, "now-plain", plain, input)
                return Prompt(plain, PromptPriority.URGENT, key, NOW_VALID_MS)
            }
            val full = fullNowBody(index, speed)
            // The full text needs the lead of its class after the last word, not just a second
            val useFull = !chained && !farNearSpoken[index] && !multiCuePrevious(index) &&
                d / speed >= totalSeconds(full) + leadsFor(m, speed).now
            if (cue != null || (useFull && engineCue(m))) cueSpoken[index] = true
            val text = if (useFull) full else short
            decision(index, 3, d, speed, t, if (useFull) "now-full" else "now", text, input, chained, cueSpoken[index])
            return Prompt(text, PromptPriority.URGENT, key, NOW_VALID_MS)
        }
        // The driver has heard this maneuver already ("..., then turn right"): only the "now" prompt follows
        if (multiCuePrevious(index)) return null
        val dist = inDistance(d)
        val longText = dist + (if (stage == 1) alertText(m) else nearLongBody(index, speed))
        val shortText = dist + (if (stage == 1) succinctText(m) else nearShortBody(index, speed))
        val trigger = if (stage == 1) t.near else t.now
        val candidates = if (chained) listOf(shortText) else listOf(longText, shortText).distinct()
        val pick = candidates.firstOrNull { fits(it, d, speed, trigger) }
        if (pick == shortText && candidates.size > 1) {
            note("prompt shortened: stage=$stage d=${d.toInt()}m v=${"%.1f".format(java.util.Locale.ROOT, speed)}m/s long=${"%.1f".format(java.util.Locale.ROOT, totalSeconds(longText))}s (render ${"%.1f".format(java.util.Locale.ROOT, renderSeconds(longText))}s) did not fit before the next stage")
        }
        if (pick == null) {
            // Nothing fits before the next stage and nothing was said for this maneuver: do not wait silently for the "now" stage, say the short text at once as the last prompt
            if (stage == 2 && !farNearSpoken[index] && d / speed >= totalSeconds(shortText) + FULL_NOW_MARGIN_SECONDS) {
                note("prompt spoken at once as the last one: stage=2 d=${d.toInt()}m v=${"%.1f".format(java.util.Locale.ROOT, speed)}m/s (nothing fits before the final stage)")
                stages[index] = 3
                farNearSpoken[index] = true
                if (cue != null) cueSpoken[index] = true
                decision(index, 2, d, speed, t, "near-last", shortText, input, chained, cueSpoken[index])
                return Prompt(shortText, PromptPriority.URGENT, key, NOW_VALID_MS)
            }
            decision(index, stage, d, speed, t, "skip-nofit", null, input, chained)
            return null
        }
        farNearSpoken[index] = true
        // The cue was heard: the own one is in both near texts, the engine's only in its long text
        if (stage == 2 && (cue != null || (pick == longText && engineCue(m)))) cueSpoken[index] = true
        val validMs = (slackSeconds(pick, d, speed, trigger) * 1000.0).toLong().coerceAtLeast(MIN_VALID_MS)
        decision(index, stage, d, speed, t, if (stage == 1) "far" else if (pick == longText) "near" else "near-short", pick, input, chained, cueSpoken[index])
        return Prompt(pick, PromptPriority.ROUTINE, key, validMs)
    }

    /**
     * One line per prompt decision for announce.log (17a): what the prompter knew when it decided, so a late announcement can
     * be told apart from a late start of the sound (the "prompt ..." line of the speaker has due2start). Numbers only, never
     * the words: [text] gives its length and the predicted time to its last word.
     */
    private fun decision(
        index: Int, stage: Int, d: Double, speed: Float, t: AnnounceThresholds, what: String, text: String?, input: VoiceInput,
        chained: Boolean = false, cue: Boolean = false,
    ) {
        val m = maneuvers[index]
        val leads = leadsFor(m, speed)
        val lead = when (stage) { 1 -> leads.far; 2 -> leads.near; else -> leads.now }
        note(
            AnnounceDecision.line(
                maneuver = index, type = m.type, stage = stage, what = what, distanceM = d, rawDistanceM = input.distanceToManeuverMeters, speedMps = speed,
                gpsSpeedMps = input.speedMps, thresholds = t, leadSeconds = lead, textLength = text?.length,
                totalSeconds = text?.let { totalSeconds(it) }, renderSeconds = text?.let { renderSeconds(it) }, fixAgeSeconds = input.fixAgeSeconds,
                chained = chained, cue = cue, gapToNextM = if (index < maneuvers.lastIndex) m.lengthMeters else null,
            ),
        )
    }
}

/** The line of one prompt decision in announce.log (pure, unit-tested): numbers only, never the spoken words. */
object AnnounceDecision {
    private fun f(v: Double?, digits: Int = 1): String = if (v == null || v.isNaN()) "-" else String.format(java.util.Locale.ROOT, "%.${digits}f", v)

    fun line(
        maneuver: Int, type: Int, stage: Int, what: String, distanceM: Double, rawDistanceM: Double, speedMps: Float, gpsSpeedMps: Float?,
        thresholds: AnnounceThresholds, leadSeconds: Double, textLength: Int?, totalSeconds: Double?, renderSeconds: Double?, fixAgeSeconds: Double,
        chained: Boolean, cue: Boolean, gapToNextM: Double?,
    ): String {
        val v = speedMps.toDouble()
        // Seconds from the predicted last word to the maneuver point (negative: the prompt ends after it)
        val spare = if (totalSeconds == null || v <= 0.0) null else distanceM / v - totalSeconds
        return "decide m=$maneuver type=$type stage=$stage $what d=${f(distanceM, 0)}m raw=${f(rawDistanceM, 0)}m v=${f(v)}m/s gps=${f(gpsSpeedMps?.toDouble())}m/s " +
            "thr=${f(thresholds.far, 0)}/${f(thresholds.near, 0)}/${f(thresholds.now, 0)}m lead=${f(leadSeconds)}s len=${textLength ?: "-"} " +
            "total=${f(totalSeconds)}s render=${f(renderSeconds)}s spare=${f(spare)}s age=${f(fixAgeSeconds)}s chained=${if (chained) "yes" else "no"} " +
            "cue=${if (cue) "yes" else "no"} gapNext=${f(gapToNextM, 0)}m"
    }
}
