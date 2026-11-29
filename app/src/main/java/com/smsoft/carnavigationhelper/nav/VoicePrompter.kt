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

    const val FAR_MAX_METERS = 1500.0
    const val NEAR_MIN_METERS = 120.0
    const val NEAR_MAX_METERS = 900.0
    const val NOW_MIN_METERS = 60.0
    const val NOW_MAX_METERS = 350.0
    const val MIN_GAP_METERS = 60.0

    /**
     * [extraStartSeconds]: the first word comes this much later than usual after the prompt was handed over (the wake
     * pre-roll of a path that is not proven awake, [PathWake.extraStartDelayMs]): the prompt starts that much earlier.
     */
    fun thresholds(
        speedMps: Float,
        speech: SpeechSeconds = SpeechSeconds.DEFAULT,
        extraStartSeconds: Double = 0.0,
    ): AnnounceThresholds {
        val v = if (speedMps.isNaN() || speedMps <= 0f) VoicePrompter.DEFAULT_SPEED_MPS.toDouble() else speedMps.toDouble()
        val lag = AudioLag.seconds() + (if (extraStartSeconds.isNaN()) 0.0 else extraStartSeconds.coerceIn(0.0, PathWake.MAX_MS / 1000.0))
        val now = (v * (NOW_LEAD_SECONDS + speech.now + ALLOWANCE_SECONDS + lag)).coerceIn(NOW_MIN_METERS, NOW_MAX_METERS)
        val near = (v * (NEAR_LEAD_SECONDS + speech.near + ALLOWANCE_SECONDS + lag)).coerceIn(NEAR_MIN_METERS, NEAR_MAX_METERS)
            .coerceAtLeast(now + MIN_GAP_METERS)
        val far = (v * (FAR_LEAD_SECONDS + speech.far + ALLOWANCE_SECONDS + lag)).coerceAtMost(FAR_MAX_METERS)
            .coerceAtLeast(near + VoicePrompter.FAR_NEAR_GAP_METERS)
        return AnnounceThresholds(far = far, near = near, now = now)
    }
}

/**
 * Decides what to say and when. Each maneuver gets at most three announcements: far (about 30 s ahead, at most
 * 1500 m), near (about 13 s ahead) and "now" (about 5 s ahead), each plus the time the phrase takes, see [AnnounceDistances]. A threshold already passed when an update
 * arrives is skipped, only the closest one is spoken. After a maneuver its verbalPost is said once; the arrival once.
 * Not thread-safe, one instance per navigation session.
 */
class VoicePrompter(
    route: Route,
    private val language: NavLanguage,
    /** Seconds the first word of a prompt started now would come later than usual ([Speaker.extraStartDelaySeconds]). */
    private val extraStartSeconds: () -> Double = { 0.0 },
    /** The length in seconds of a phrase when it is known (rendered audio), else null: it is estimated from the text. */
    private val knownSpeechSeconds: (String) -> Double? = { null },
) {

    companion object {
        const val DEFAULT_SPEED_MPS = 13.9f
        const val MIN_SPEED_MPS = 2f
        internal const val FAR_NEAR_GAP_METERS = 100.0
        private const val SPEED_SMOOTHING = 0.3f
        // The distance used for a maneuver that is not the next one: every stage of it still lies ahead
        internal const val FAR_AWAY_METERS = 100_000.0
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
            else -> previous + SPEED_SMOOTHING * (raw - previous)
        }
        if (update && raw != null) smoothedSpeed = value
        return value
    }

    private fun speechSeconds(text: String): Double = knownSpeechSeconds(text)?.takeIf { it > 0.0 } ?: SpeechTime.estimate(text)

    private fun thresholdsFor(m: Maneuver, speed: Float): AnnounceThresholds {
        val long = (m.verbalPre?.takeIf { it.isNotBlank() } ?: m.instruction).trim()
        val nowText = m.instruction.ifBlank { long }.trim()
        // The distance phrase of the far and near prompts is about "In 500 meters. " long
        val far = speechSeconds(DistancePhrases.inDistance(500.0, language) + ". " + long)
        return AnnounceDistances.thresholds(speed, SpeechSeconds(far = far, near = far, now = speechSeconds(nowText)), extraStartSeconds())
    }

    // Per maneuver: the highest stage spoken or skipped (0 none, 1 far, 2 near, 3 now)
    private var stages = IntArray(route.maneuvers.size)
    private var postDone = BooleanArray(route.maneuvers.size)
    private var lastIndex = -1
    private var arrivedSpoken = false

    fun replaceRoute(route: Route) {
        maneuvers = route.maneuvers
        stages = IntArray(maneuvers.size)
        postDone = BooleanArray(maneuvers.size)
        lastIndex = -1
        arrivedSpoken = false
    }

    /**
     * The texts that will most likely be spoken for the maneuver of [input] and after it (pure, for the prefetch):
     * the stages not spoken yet, with the distance at their threshold at the current speed, the "now" prompt and its
     * verbalPost. Far and near are a guess (the distance is rounded when it is said); a miss only costs render time.
     */
    fun upcomingTexts(input: VoiceInput): List<String> {
        if (arrivedSpoken || input.offRoute) return emptyList()
        val index = input.maneuverIndex
        if (index < 0 || index >= maneuvers.size) return emptyList()
        val m = maneuvers[index]
        val long = m.verbalPre?.takeIf { it.isNotBlank() } ?: m.instruction
        val speed = effectiveSpeed(input, update = false)
        val t = thresholdsFor(m, speed)
        val d = input.distanceToManeuverMeters
        val done = stages[index]
        val out = ArrayList<String>()
        // The update comes once a second: the stage starts about half a second of driving after its threshold
        fun at(threshold: Double) = minOf(d, threshold - speed * 0.5)
        if (done < 1 && d > t.near) out.add(DistancePhrases.inDistance(at(t.far), language) + ". " + long.trim())
        if (done < 2 && d > t.now) out.add(DistancePhrases.inDistance(at(t.near), language) + ". " + long.trim())
        if (done < 3) out.add(m.instruction.ifBlank { long }.trim())
        m.verbalPost?.takeIf { it.isNotBlank() && !postDone[index] }?.let { out.add(it.trim()) }
        return out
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
        }
        return out.distinct()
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
            return Prompt(
                when (language) {
                    NavLanguage.ENGLISH -> "You have arrived"
                    NavLanguage.GERMAN -> "Sie haben Ihr Ziel erreicht"
                }
            )
        }
        if (input.offRoute) return null
        val index = input.maneuverIndex
        if (index < 0 || index >= maneuvers.size) return null

        // A maneuver was passed: say its verbalPost once, the announcement of the next one waits for the next update
        if (lastIndex in 0 until index) {
            val passed = index - 1
            for (i in lastIndex..passed) stages[i] = 3
            lastIndex = index
            if (!postDone[passed]) {
                postDone[passed] = true
                val post = maneuvers[passed].verbalPost
                if (!post.isNullOrBlank()) return Prompt(post.trim())
            }
        }
        if (lastIndex < 0 || index < lastIndex) lastIndex = index

        val d = input.distanceToManeuverMeters
        val speed = effectiveSpeed(input, update = true)
        val t = thresholdsFor(maneuvers[index], speed)
        val stage = when {
            d < t.now -> 3
            d <= t.near -> 2
            d <= t.far -> 1
            else -> 0
        }
        if (stage <= stages[index]) return null
        stages[index] = stage

        val m = maneuvers[index]
        val long = m.verbalPre?.takeIf { it.isNotBlank() } ?: m.instruction
        return when (stage) {
            3 -> Prompt(m.instruction.ifBlank { long }.trim(), PromptPriority.URGENT)
            else -> Prompt(DistancePhrases.inDistance(d, language) + ". " + long.trim())
        }
    }
}
