package com.smsoft.carnavigationhelper.nav

import android.media.AudioAttributes

/**
 * When the audio path to the car is held awake and how long a prompt has to wait for it (pure, unit-tested).
 *
 * While a navigation or EV trip runs, and for [GRACE_MS] after it, a permanent keep-alive stream plays into the app's
 * BASS output ([AudioPathKeeper]), so the output device, the Bluetooth/USB/adapter path and the car's channel never go
 * idle between prompts. Then a prompt needs only a short lead-in ([AnnouncementPlanner.LEAD_IN_MS]). Without a trip the
 * first prompt starts the path itself: a keep-alive is started on demand and plays while the prompt is open (waiting,
 * lead-in, speaking); with the setting on it is held [PROMPT_HOLD_MS] after the prompt for the ones that follow. The
 * prompt waits (longer lead-in, [AnnouncementPlanner.COLD_LEAD_IN_MS]) until the position of that stream shows the
 * output runs ([READY_MIN_MS]), at most [READY_TIMEOUT_MS]: never an unbounded wait. With the setting off the stream is
 * only that primer: it ends with the prompt, nothing is held afterwards and no trip holds it.
 */
object AudioPathPolicy {
    /** The sources that report a trip ([AudioPathKeeper.setTripActive]). */
    const val SOURCE_NAV = "nav"
    const val SOURCE_EV = "ev"

    /** The path stays awake this long after the trip ended (the arrival prompt, a quick new start). */
    const val GRACE_MS = 120_000L

    /** After a prompt the keep-alive runs this long (setting on), so a following prompt finds the path awake. */
    const val PROMPT_HOLD_MS = 6_000L

    /** A keep-alive that runs this long (with the position advancing) counts as settled: the path is awake. */
    const val SETTLE_MS = 400L

    /** The position of the primer must advance this long before a cold prompt starts. */
    const val READY_MIN_MS = 120L

    /** A cold prompt starts after this at the latest, ready or not. */
    const val READY_TIMEOUT_MS = 1_200L

    data class Decision(
        /** The keep-alive stream should play now. */
        val keepAlive: Boolean,
        /** Ms until the decision can change by itself (grace or hold running out), null when it cannot. */
        val recheckInMs: Long?,
    )

    /**
     * [enabled]: the setting "keep audio path awake during navigation". [navigating]: a navigation or EV trip is active.
     * [tripEndedAtMs]: when the last trip ended (null: none ended yet or one is active). [promptHoldUntilMs]: end of the
     * hold after the last prompt (0 = none); it counts only while the setting is on. [promptActive]: a prompt is open
     * (waiting for the path, lead-in or speaking): the primer/keep-alive plays whatever the setting says, until the
     * prompt has ended, however long it takes.
     */
    fun decide(
        enabled: Boolean,
        navigating: Boolean,
        tripEndedAtMs: Long?,
        nowMs: Long,
        promptHoldUntilMs: Long = 0L,
        graceMs: Long = GRACE_MS,
        promptActive: Boolean = false,
    ): Decision {
        var keep = promptActive
        var recheck: Long? = null
        fun until(endMs: Long) {
            if (nowMs < endMs) {
                keep = true
                val left = endMs - nowMs
                recheck = recheck?.let { minOf(it, left) } ?: left
            }
        }
        if (enabled) {
            if (navigating) keep = true
            else if (tripEndedAtMs != null) until(tripEndedAtMs + graceMs)
            until(promptHoldUntilMs)
        }
        return Decision(keep, recheck)
    }

    /**
     * Whether a prompt can start at once: the own music runs (the path is awake by it), or the keep-alive has been
     * playing for at least [settleMs]. [keeperRunningMs]: how long the keep-alive plays, null when it does not.
     */
    fun isWarm(ownMusic: Boolean, keeperRunningMs: Long?, settleMs: Long = SETTLE_MS): Boolean =
        ownMusic || (keeperRunningMs != null && keeperRunningMs >= settleMs)

    /** True when a cold prompt can start: the position shows the output runs ([ready]) or the timeout is over. */
    fun readyToStart(ready: Boolean, waitedMs: Long, timeoutMs: Long = READY_TIMEOUT_MS): Boolean = ready || waitedMs >= timeoutMs
}

/**
 * What the keeper has been told so far and what it should do about it (pure, unit-tested; [AudioPathKeeper] only
 * applies the decision to the BASS stream). Single threaded.
 */
class KeeperState(private val clock: () -> Long) {
    var enabled = true
        private set
    private val tripSources = HashSet<String>()
    private var tripEndedAtMs: Long? = null
    private var promptHoldUntilMs = 0L
    var promptActive = false
        private set

    val tripActive: Boolean get() = tripSources.isNotEmpty()

    fun setEnabled(value: Boolean) {
        enabled = value
    }

    fun setTripActive(source: String, active: Boolean) {
        if (active) {
            tripSources.add(source)
            tripEndedAtMs = null
        } else if (tripSources.remove(source) && tripSources.isEmpty()) {
            tripEndedAtMs = clock()
        }
    }

    /** A prompt is open: the keep-alive plays until [endPrompt]. */
    fun beginPrompt() {
        promptActive = true
    }

    /** The prompt (burst) is over: with the setting on the keep-alive plays [AudioPathPolicy.PROMPT_HOLD_MS] more. */
    fun endPrompt() {
        promptActive = false
        holdAfterPrompt()
    }

    /** A prompt ended and the next may follow: the hold counts from now (always from the END of a prompt). */
    fun holdAfterPrompt() {
        promptHoldUntilMs = clock() + AudioPathPolicy.PROMPT_HOLD_MS
    }

    fun decide(): AudioPathPolicy.Decision =
        AudioPathPolicy.decide(enabled, tripActive, tripEndedAtMs, clock(), promptHoldUntilMs, promptActive = promptActive)
}

/** The active media players of the device, counted from the public playback configurations (pure, unit-tested). */
data class PlayerCount(
    /** USAGE_MEDIA players that are not speech or sonification. */
    val media: Int = 0,
    /** USAGE_MEDIA with the content type speech or sonification (not counted as music). */
    val mediaSpeech: Int = 0,
    val game: Int = 0,
    val unknown: Int = 0,
    val other: Int = 0,
) {
    val total: Int get() = media + mediaSpeech + game + unknown + other

    /** For the diagnostics line: where the players come from. */
    fun text(): String = "media=$media speech=$mediaSpeech game=$game unknown=$unknown other=$other"

    companion object {
        /** [configs]: (usage, content type) of every AudioPlaybackConfiguration. Only public AudioAttributes values. */
        fun of(configs: List<Pair<Int, Int>>): PlayerCount {
            var media = 0
            var speech = 0
            var game = 0
            var unknown = 0
            var other = 0
            for ((usage, content) in configs) {
                when (usage) {
                    AudioAttributes.USAGE_MEDIA ->
                        if (content == AudioAttributes.CONTENT_TYPE_SPEECH || content == AudioAttributes.CONTENT_TYPE_SONIFICATION) speech++ else media++
                    AudioAttributes.USAGE_GAME -> game++
                    AudioAttributes.USAGE_UNKNOWN -> unknown++
                    else -> other++
                }
            }
            return PlayerCount(media, speech, game, unknown, other)
        }
    }
}

/**
 * Is another app playing music? (pure, unit-tested.)
 *
 * Android's `isMusicActive` is true for the app's own keep-alive and its own music too, so it is only trusted while the
 * app's output does not run. While it runs, the list of playback configurations has to tell, and it cannot do it
 * reliably: the player state (playing, paused, idle) is not public API, so a paused or idle player of another app
 * (a music app in the background, a video widget, a MediaPlayer without attributes) is listed like a playing one.
 * Failure modes of counting players:
 *  - False positive: a registered but silent player makes prompts request navigation guidance focus in silence (a
 *    paused app is ducked and may resume, the car may react). Counted against: only USAGE_MEDIA players count (not
 *    game, unknown, speech); our own output is ONE player (keep-alive, music and prompts share one BASS stream); players
 *    that were already listed before the keep-alive started ([baselineMedia]) do not count, unless another app was
 *    really playing then ([baselineMusicActive], when `isMusicActive` was still truthful).
 *  - False negative: a player that was listed before the start (paused) and resumes later is not noticed, so no focus
 *    is requested, the other app is not ducked and the prompt may be masked. Also, if BASS registers more or less than
 *    one player, the count is off by that. The numbers are in the diagnostics line (`players=`), to be checked on the box.
 */
object OtherMusic {
    /** The app's own output (one BASS/AAudio stream for keep-alive, music and prompts). */
    const val OWN_PLAYERS = 1

    fun active(
        musicActive: Boolean,
        ownMusic: Boolean,
        keeperRunning: Boolean,
        /** Number of active media players of the device now (null: not known). */
        activeMediaPlayers: Int?,
        /** `isMusicActive` and the media player count taken just before the keep-alive started (null: not known). */
        baselineMusicActive: Boolean? = null,
        baselineMedia: Int? = null,
        ownPlayers: Int = OWN_PLAYERS,
    ): Boolean = when {
        ownMusic -> false
        !keeperRunning -> musicActive
        activeMediaPlayers == null -> false
        else -> baselineMusicActive == true || activeMediaPlayers > (baselineMedia ?: 0) + ownPlayers
    }
}

/**
 * When the primer of the system voice (real sound that keeps the path awake while the speech engine synthesizes) is
 * released (pure, unit-tested). The engine opens its own track only when its first audio is ready, so the primer must
 * play until the engine really starts, never be released before `engine.speak` was called.
 */
object PrimerRule {
    /** The primer is released this long after the engine says it started (a small overlap of the two sounds). */
    const val OVERLAP_MS = 100L

    /** The primer is released this long after `engine.speak` at the latest, if the engine never reports. */
    const val SAFETY_MS = 3_000L

    enum class Event {
        /** The lead-in is over and `engine.speak` is about to be called. */
        LEAD_ELAPSED,
        ENGINE_STARTED,
        ENGINE_ENDED,
        ENGINE_ERROR,
        SAFETY_TIMEOUT,

        /** The prompt was cut or the speaker stopped. */
        CANCELLED,
    }

    /** [speakCalled]: `engine.speak` was already called for this utterance. */
    fun shouldRelease(event: Event, speakCalled: Boolean): Boolean = when (event) {
        Event.LEAD_ELAPSED -> false
        Event.CANCELLED -> true
        Event.ENGINE_STARTED, Event.ENGINE_ENDED, Event.ENGINE_ERROR, Event.SAFETY_TIMEOUT -> speakCalled
    }

    /** Ms from [event] until the primer is released, null when it is not released by it (timing of the primer). */
    fun releaseDelayMs(event: Event, speakCalled: Boolean): Long? = when {
        !shouldRelease(event, speakCalled) -> null
        event == Event.ENGINE_STARTED -> OVERLAP_MS
        else -> 0L
    }

    /** Ms from `engine.speak` until the watchdog releases the primer (the engine never reported its start). */
    fun safetyDelayMs(speakCalled: Boolean): Long? = if (shouldRelease(Event.SAFETY_TIMEOUT, speakCalled)) SAFETY_MS else null
}
