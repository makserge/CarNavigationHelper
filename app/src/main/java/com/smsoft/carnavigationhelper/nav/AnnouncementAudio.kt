package com.smsoft.carnavigationhelper.nav

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** How urgent a prompt is. Only a more urgent prompt may cut one that is being spoken. */
enum class PromptPriority { ROUTINE, URGENT }

/** A prompt to speak with its [priority]. */
data class Prompt(val text: String, val priority: PromptPriority = PromptPriority.ROUTINE)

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

    /** The music plays at this percentage of its current level while a prompt is spoken. */
    const val DEFAULT_PERCENT = 20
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
