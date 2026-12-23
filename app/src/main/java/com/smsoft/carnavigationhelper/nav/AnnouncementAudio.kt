package com.smsoft.carnavigationhelper.nav

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * How urgent a prompt is. Only a more urgent prompt may cut one that is being spoken. [INFO] (road events, EV sentences)
 * is the lowest: it is spoken only into a free window ([InfoGate]) and any turn prompt cuts it.
 */
enum class PromptPriority { INFO, ROUTINE, URGENT }

/**
 * A prompt to speak with its [priority]. [key] names what it is about (a maneuver, a road event, "ev"): a queued
 * prompt with the same key is replaced by a newer one ([PromptQueue]). [validForMs]: the prompt is dropped when it
 * still waits this long after it was handed over (it would be wrong by then); null = the default of its priority.
 */
data class Prompt(
    val text: String,
    val priority: PromptPriority = PromptPriority.ROUTINE,
    val key: String? = null,
    val validForMs: Long? = null,
)

/** Whether a new prompt is queued behind the open ones or replaces them (pure, unit-tested). */
object InterruptRule {
    enum class Decision { QUEUE, INTERRUPT }

    /**
     * [open] are the priorities of the prompts being spoken or waiting. A routine follow-up is always queued, so a
     * prompt that has just started is never cut by it. Only a prompt more urgent than every open one interrupts.
     */
    fun decide(open: Collection<PromptPriority>, incoming: PromptPriority): Decision {
        val highest = open.maxOrNull() ?: return Decision.QUEUE
        return if (incoming > highest) Decision.INTERRUPT else Decision.QUEUE
    }
}

/**
 * Delay between the app handing sound over and the driver hearing it (Android Auto buffers audio 1-2 s over USB, a
 * slow head unit adds 0.2-0.5 s). Prompts are spoken this much earlier. 0 = no compensation (pure, unit-tested).
 */
object AudioLag {
    const val MIN_MS = 0
    const val MAX_MS = 3000
    const val STEP_MS = 100
    const val DEFAULT_MS = 0

    @Volatile
    var currentMs: Int = DEFAULT_MS

    fun clamp(ms: Int): Int = (Math.round(ms / STEP_MS.toFloat()) * STEP_MS).coerceIn(MIN_MS, MAX_MS)

    fun seconds(): Double = currentMs / 1000.0
}

/** How much the music is lowered while a prompt is spoken (pure, unit-tested). */
object MusicDuck {
    const val MIN_PERCENT = 0
    const val MAX_PERCENT = 100

    /**
     * The music plays at this percentage of its current level while a prompt is spoken (used until the owner moves the
     * slider). 2026-12-21: 30 (was 20): with the quieter prompts the music no longer has to drop as far.
     */
    const val DEFAULT_PERCENT = 30
    const val STEP_PERCENT = 5

    /** Ramp down when a prompt starts and back up when the last one is done. */
    const val DOWN_MS = 150
    const val UP_MS = 300

    /**
     * The music has to be down for this long before the first word: a sound that was loud a moment ago still masks a
     * soft first consonant.
     */
    const val SETTLE_MS = 120

    /** The pause before the first word of a prompt next to the own music: the ramp down and [SETTLE_MS]. */
    const val PAD_MS = DOWN_MS + SETTLE_MS

    fun clamp(percent: Int): Int = percent.coerceIn(MIN_PERCENT, MAX_PERCENT)

    /** The factor the music volume is multiplied with while ducked: a level of 20 % gives 0.2. */
    fun factor(levelPercent: Int): Float = clamp(levelPercent) / 100f

    /** The music is lowered for an own announcement or for another app's duck; one ending must not undo the other. */
    fun isDucked(ownAnnouncement: Boolean, focusDuck: Boolean): Boolean = ownAnnouncement || focusDuck
}

/** Whether a burst of prompts takes the audio focus (pure, unit-tested). */
object AnnouncementFocus {
    /**
     * For the system voice (the fallback when a prompt could not be mixed): next to the app's own music nothing is requested (the app lowers its music itself, and a
     * focus request would only make the box and the car apply their own ducking). Otherwise the focus is requested.
     */
    fun needsFocus(ownMusicPlaying: Boolean): Boolean = !ownMusicPlaying
}

/**
 * The in-process signal "an announcement of this app is being spoken" (like [VoiceMute], it lives as long as the
 * process). The music player of the app reads it so that a focus change caused by its own announcement only lowers
 * the music instead of pausing it.
 */
object OwnAnnouncement {
    private val mutableActive = MutableStateFlow(false)
    val active: StateFlow<Boolean> = mutableActive.asStateFlow()

    // When the last own prompt started or ended (SystemClock.elapsedRealtime), 0 = never. A focus loss shortly after
    // that edge is taken for a reaction of the box or the car to the prompt (see PlaybackRules.focusLossDucksOnly)
    @Volatile
    var lastEdgeMs: Long = 0L
        private set

    /**
     * Called at once, on the thread of [set] (the main thread), when the state changes: the music player lowers the
     * music with it in the same moment the prompt stream starts. A collector of [active] runs only when the main
     * thread gets to it, and by then a part of the pause before the first word is gone.
     */
    @Volatile
    var onChange: ((Boolean) -> Unit)? = null

    fun set(active: Boolean) {
        val changed = mutableActive.value != active
        mutableActive.value = active
        if (changed) onChange?.invoke(active)
    }

    /** A prompt starts or ends now ([nowMs] = SystemClock.elapsedRealtime()). */
    fun edge(nowMs: Long) {
        lastEdgeMs = nowMs
    }

    /** Ms since the last prompt edge, or Long.MAX_VALUE when there was none. */
    fun msSinceEdge(nowMs: Long): Long = if (lastEdgeMs == 0L) Long.MAX_VALUE else nowMs - lastEdgeMs
}

/** The in-process signal "the app's own music player is playing" (set by the player, read by the speaker). */
object OwnMusic {
    private val mutablePlaying = MutableStateFlow(false)
    val playing: StateFlow<Boolean> = mutablePlaying.asStateFlow()

    // The music volume (BASS_ATTRIB_VOL) at full level and while ducked, for the AnnounceAudio log line only
    @Volatile
    var fullVolume: Float = 1f
        private set
    @Volatile
    var duckedVolume: Float = 1f
        private set

    fun set(playing: Boolean) {
        mutablePlaying.value = playing
    }

    /** The current BASS_ATTRIB_VOL of the music stream (set by the player; null = no stream), read by the diagnostics only. */
    @Volatile
    var liveVolume: (() -> Float?)? = null

    fun levels(full: Float, ducked: Float) {
        fullVolume = full
        duckedVolume = ducked
    }

    /**
     * The player measured the level of the music as it leaves the stream ([peak] linear, volume and ducking applied)
     * at [nowMs] (SystemClock.elapsedRealtime). Only music with a real level counts as sound of the output: a song that
     * plays silence, or at volume 0, does not keep the audio path awake ([PathWake]).
     */
    fun level(nowMs: Long, peak: Float) {
        if (PathWake.isAudible(peak)) OutputSound.activity.heard(nowMs)
    }
}

/** When sound last really left the app's output: the music and the prompts (in-process, like [OwnMusic]). */
object OutputSound {
    val activity = OutputActivity()

    /** [PathWake.extraStartDelayMs] for a prompt that would start at [nowMs] (SystemClock.elapsedRealtime). */
    fun extraStartDelayMs(nowMs: Long): Int =
        PathWake.extraStartDelayMs(activity.silentMs(nowMs), activity.runMs(), AudioLag.currentMs, OwnMusic.playing.value)
}

/**
 * Whether a burst of prompts asks for the transient MAY_DUCK guidance focus (setting, pure, unit-tested). Since
 * 2026-12-08 the focus was requested for every burst; the box or the head unit may then duck the channel that carries
 * the prompt together with the music (quiet prompts over music). The default is the rule of [AnnouncementPlanner]: no
 * focus request next to the app's own music.
 */
enum class FocusMode(val key: String) {
    /** Every burst requests the guidance focus (the behaviour of 2026-12-08). */
    ALWAYS("always"),
    /** The plan decides ([AnnouncementPlan.requestFocus]): none next to the own music. */
    PLAN("plan"),
    /** Never. */
    NEVER("never");

    /** True when the burst requests the focus; [planRequestFocus] is the decision of the [AnnouncementPlanner]. */
    fun requests(planRequestFocus: Boolean): Boolean = when (this) {
        ALWAYS -> true
        PLAN -> planRequestFocus
        NEVER -> false
    }

    companion object {
        val DEFAULT = PLAN

        fun fromKey(key: String?): FocusMode = entries.firstOrNull { it.key == key } ?: DEFAULT

        /** A refused request drops the prompt only when the plan needed the focus (a call is going on). */
        fun dropsOnRefusal(requested: Boolean, planRequestFocus: Boolean): Boolean = requested && planRequestFocus
    }
}

/**
 * When an [PromptPriority.INFO] prompt (road event, EV sentence) may start (pure, unit-tested): the speaker is idle,
 * the last prompt ended a moment ago, and no turn prompt is due while the text is spoken.
 */
object InfoGate {
    const val QUIET_AFTER_PROMPT_MS = 2_000L
    const val MARGIN_SECONDS = 3.0

    /** A road event closer than this that found no window is marked as spoken without a word (it stays on the map). */
    const val COMMIT_SILENT_METERS = 300.0

    fun open(busy: Boolean, msSinceSpeechEnd: Long?, textSeconds: Double, secondsUntilNextPrompt: Double): Boolean =
        !busy && (msSinceSpeechEnd == null || msSinceSpeechEnd >= QUIET_AFTER_PROMPT_MS) &&
            secondsUntilNextPrompt >= textSeconds + MARGIN_SECONDS

    fun commitSilently(distanceMeters: Double): Boolean = distanceMeters < COMMIT_SILENT_METERS
}

/**
 * The time to the next turn prompt of the running navigation, published by the navigation each second so that other
 * speakers (the EV trip) can use the same [InfoGate] (in-process, like [OwnMusic]).
 */
object PromptWindow {
    @Volatile
    private var seconds = VoicePrompter.NO_PROMPT_SECONDS
    @Volatile
    private var atMs = 0L

    /** The next turn prompt is due in [secondsUntil] seconds, measured at [nowMs]. */
    fun publish(secondsUntil: Double, nowMs: Long) {
        seconds = secondsUntil
        atMs = nowMs
    }

    fun clear() {
        seconds = VoicePrompter.NO_PROMPT_SECONDS
        atMs = 0L
    }

    /** Seconds until the next turn prompt at [nowMs]; a value older than [MAX_AGE_MS] says nothing (no navigation runs): large. */
    fun secondsUntilNext(nowMs: Long): Double {
        if (atMs == 0L || nowMs - atMs > MAX_AGE_MS) return VoicePrompter.NO_PROMPT_SECONDS
        return (seconds - (nowMs - atMs) / 1000.0).coerceAtLeast(0.0)
    }

    const val MAX_AGE_MS = 5_000L
}

/**
 * The test switches of the quiet-prompt experiments (all default off = today's behaviour; pure, unit-tested).
 * [skipColdNextToMusic]: no cold start (500 ms open wait, 400 ms lead) while the own music plays (C2 test).
 * [enhancerInSamples]: the +6 dB are in the samples, no LoudnessEnhancer on the track (C6 test).
 * [keepAliveLoud]: the guidance keep-alive dither is -50 dBFS instead of -72 (it may be gated as silence).
 */
data class AudioTestFlags(
    val skipColdNextToMusic: Boolean = false,
    val enhancerInSamples: Boolean = false,
    val keepAliveLoud: Boolean = false,
) {
    val keepAliveLevelDb: Double get() = if (keepAliveLoud) LOUD_DB else com.smsoft.carnavigationhelper.audio.KeepAliveSignal.DEFAULT_LEVEL_DB

    /** The stream counts as cold for this prompt: the raw rule, unless the test skips it next to the own music. */
    fun effectiveCold(rawCold: Boolean, ownMusic: Boolean): Boolean = rawCold && !(skipColdNextToMusic && ownMusic)

    /** The gain in dB the samples carry for the boost when it is not an effect on the track. */
    fun sampleBoostDb(volume: Float): Double = if (enhancerInSamples) PromptLevel.boostMb(volume) / 100.0 else 0.0

    fun text(): String = "coldNextToMusic=${if (skipColdNextToMusic) "off" else "on"} enh=${if (enhancerInSamples) "samples" else "effect"} kaLevel=${keepAliveLevelDb.toInt()}"

    companion object {
        const val LOUD_DB = -50.0
    }
}

/** Whether the experimental guidance keep-alive stream plays (pure, unit-tested). */
object GuidanceKeepAliveRule {
    fun shouldRun(enabled: Boolean, tripActive: Boolean): Boolean = enabled && tripActive
}
