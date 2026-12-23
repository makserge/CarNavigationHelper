package com.smsoft.carnavigationhelper.nav

import java.security.MessageDigest
import java.util.Locale

/** How a prompt reaches the car. */
enum class AnnouncementRoute {
    /** Rendered, played on the navigation stream while the app's own music plays: the music is lowered in the app. */
    MIX_WITH_MUSIC,
    /** Rendered, played on the navigation stream alone (no own music). */
    MIX_ALONE,
    /**
     * The speech engine plays the prompt itself. Not used by the speaker any more (2026-12-08: every prompt is rendered
     * and goes to the navigation stream; one that cannot be rendered is dropped); kept for the planner and old log lines.
     */
    SYSTEM_VOICE,
}

/**
 * What a burst of prompts does: the [route], whether the transient MAY_DUCK focus is requested ([requestFocus]), the
 * silent lead-in before the first prompt ([leadInMs]) and the pause that lets the music ramp down first ([duckPadMs]).
 * Both are what an awake path needs; [PathWake] turns them into the wake pre-roll when the path is not proven awake.
 */
data class AnnouncementPlan(
    val route: AnnouncementRoute,
    val requestFocus: Boolean,
    val leadInMs: Int,
    val duckPadMs: Int,
    /** The path is not known to be awake: the prompt waits for a measured readiness signal first ([AudioPathPolicy]). */
    val waitForReady: Boolean = false,
)

/** The decision per burst (pure, unit-tested). */
object AnnouncementPlanner {
    /**
     * The silent lead-in before the first prompt of a burst while the audio path is held awake (the keep-alive of a
     * navigation or EV trip, [AudioPathPolicy]): only a short safety margin.
     */
    const val LEAD_IN_MS = 150

    /**
     * The lead-in when nothing keeps the path awake (no trip): the prompt first waits until the position of a primer
     * stream shows the output runs, then this much silence follows.
     */
    const val COLD_LEAD_IN_MS = 500

    /**
     * [ownMusicPlaying]: the app's own player plays. [otherMusicActive]: some other app plays music (Android reports
     * music as active and it is not ours). [rendered]: the first prompt was rendered (else the system voice speaks it).
     *
     * Mixed in the app, nothing asks for the audio focus while the own music plays: there is one player only, the
     * music is lowered in the app, and nobody else sees a reason to pause anything. Without own music the focus
     * (navigation guidance, MAY_DUCK, as Waze does) is requested only when another app plays music, so that app lowers
     * its music; with silence everywhere nothing is requested. The system voice (fallback) keeps its old rule.
     *
     * [pathWarm]: the keep-alive holds the audio path awake ([AudioPathPolicy.isWarm]): short lead-in. Otherwise the
     * prompt waits for the readiness signal and has the longer [COLD_LEAD_IN_MS]. With own music the path runs anyway.
     */
    fun plan(
        ownMusicPlaying: Boolean,
        otherMusicActive: Boolean,
        rendered: Boolean,
        pathWarm: Boolean = false,
    ): AnnouncementPlan = when {
        rendered && ownMusicPlaying ->
            AnnouncementPlan(AnnouncementRoute.MIX_WITH_MUSIC, requestFocus = false, leadInMs = 0, duckPadMs = MusicDuck.PAD_MS)
        rendered ->
            AnnouncementPlan(
                AnnouncementRoute.MIX_ALONE, requestFocus = otherMusicActive,
                leadInMs = if (pathWarm) LEAD_IN_MS else COLD_LEAD_IN_MS, duckPadMs = 0, waitForReady = !pathWarm,
            )
        else -> AnnouncementPlan(
            AnnouncementRoute.SYSTEM_VOICE,
            requestFocus = AnnouncementFocus.needsFocus(ownMusicPlaying),
            // Next to the own music the output already runs: no lead-in. Otherwise always the longer cold primer: the
            // engine plays on the navigation guidance usage, which can be another output or car channel than the media
            // keep-alive, so "the keep-alive runs" does not prove that this path is awake. Only a keep-alive that is
            // confirmed running spares the wait for the readiness signal.
            leadInMs = if (ownMusicPlaying) 0 else COLD_LEAD_IN_MS,
            duckPadMs = 0,
            waitForReady = !ownMusicPlaying && !pathWarm,
        )
    }
}

/** The cache key of a rendered prompt (pure, unit-tested): everything that changes the sound is in it. */
object PromptCacheKey {
    /** Spaces collapsed, so the same sentence with other whitespace is found again. */
    fun normalizeText(text: String): String = text.trim().replace(SPACES, " ")

    // Compiled once: the prompter asks for the length of a phrase a hundred times per position (it compiled the pattern each time)
    private val SPACES = Regex("\\s+")

    fun of(
        engine: String?,
        voice: String?,
        language: NavLanguage,
        text: String,
        chainVersion: Int = com.smsoft.carnavigationhelper.audio.VoiceChain.VERSION,
        /** The parameters of the chain: a changed value without a version bump must not reuse the old files. */
        chainParams: Int = com.smsoft.carnavigationhelper.audio.VoiceChainParams().hashCode(),
    ): String {
        val raw = listOf(
            "v$chainVersion",
            "p$chainParams",
            engine.orEmpty(),
            voice.orEmpty(),
            language.tag,
            normalizeText(text),
        ).joinToString("\u0000")
        val digest = MessageDigest.getInstance("SHA-1").digest(raw.toByteArray(Charsets.UTF_8))
        return digest.joinToString("") { "%02x".format(it) }
    }
}

/** A file of the prompt cache. */
data class CacheEntry(val name: String, val sizeBytes: Long, val lastUsedMs: Long)

/** LRU limit of the prompt cache (pure, unit-tested). */
object PromptCacheEviction {
    /** About 400 prompts of 3 s at 24 kHz, 16-bit. */
    const val CAP_BYTES = 40L * 1024 * 1024

    /** The files to delete, least recently used first, until the rest fits into [capBytes]. */
    fun victims(entries: List<CacheEntry>, capBytes: Long = CAP_BYTES): List<String> {
        var total = entries.sumOf { it.sizeBytes }
        if (total <= capBytes) return emptyList()
        val out = ArrayList<String>()
        for (e in entries.sortedWith(compareBy<CacheEntry> { it.lastUsedMs }.thenBy { it.name })) {
            if (total <= capBytes) break
            out.add(e.name)
            total -= e.sizeBytes
        }
        return out
    }
}

/**
 * The open prompts in speaking order (pure, unit-tested). A prompt is added while it is still rendered; only the
 * first one may play, and only once it is ready (rendered, or failed: then the caller drops it). A routine prompt waits behind the open ones; a more urgent one drops them all ([InterruptRule]).
 */
class PromptQueue<T> {
    enum class State { RENDERING, READY, FAILED, PLAYING }

    class Entry<T>(val id: Long, val item: T, val priority: PromptPriority, val key: String? = null) {
        var state: State = State.RENDERING
            internal set
    }

    private val entries = ArrayList<Entry<T>>()

    val isEmpty: Boolean get() = entries.isEmpty()
    val size: Int get() = entries.size
    val head: Entry<T>? get() = entries.firstOrNull()
    val playing: Entry<T>? get() = entries.firstOrNull { it.state == State.PLAYING }
    val priorities: List<PromptPriority> get() = entries.map { it.priority }

    /** Adds a prompt; returns the entries it drops (the open ones, when it is more urgent than all of them). */
    fun add(id: Long, item: T, priority: PromptPriority, ready: Boolean = false, key: String? = null): List<Entry<T>> {
        val dropped = ArrayList<Entry<T>>()
        if (InterruptRule.decide(priorities, priority) == InterruptRule.Decision.INTERRUPT) dropped += clear()
        // A newer prompt about the same thing replaces the one that still waits (the one that plays is left alone)
        if (key != null) {
            val same = entries.filter { it.key == key && it.state != State.PLAYING }
            entries.removeAll(same.toSet())
            dropped += same
        }
        entries.add(Entry(id, item, priority, key).also { if (ready) it.state = State.READY })
        return dropped
    }

    /** The render of [id] is done; ignored when it was dropped meanwhile. */
    fun rendered(id: Long, ok: Boolean) {
        val e = entries.firstOrNull { it.id == id } ?: return
        if (e.state == State.RENDERING) e.state = if (ok) State.READY else State.FAILED
    }

    /** The prompt that may start now: the head, when nothing plays and it is no longer rendering. */
    fun startable(): Entry<T>? {
        val h = entries.firstOrNull() ?: return null
        return if (h.state == State.READY || h.state == State.FAILED) h else null
    }

    fun markPlaying(id: Long) {
        entries.firstOrNull { it.id == id }?.state = State.PLAYING
    }

    /** [id] has been spoken (or failed). True when it was open. */
    fun finish(id: Long): Boolean = entries.removeAll { it.id == id }

    fun clear(): List<Entry<T>> {
        val all = ArrayList(entries)
        entries.clear()
        return all
    }

    fun find(id: Long): Entry<T>? = entries.firstOrNull { it.id == id }
}

/** The AnnounceAudio log line of a prompt (pure, unit-tested). */
object AnnounceLog {
    fun line(
        route: AnnouncementRoute,
        focusRequested: Boolean,
        focusGranted: Boolean?,
        musicBefore: Float?,
        musicAfter: Float?,
        renderMs: Long?,
        cacheHit: Boolean?,
        leadInMs: Int,
        durationMs: Long,
        priority: PromptPriority,
        text: String,
        /** Why a prompt did not go its normal way (null: it did), e.g. "render-deadline" for one that was dropped. */
        fallbackReason: String? = null,
        /** The output that plays the prompt: "nav" (navigation stream); null when nothing plays it. */
        out: String? = null,
    ): String {
        val music = if (musicBefore == null || musicAfter == null) "music=off" else
            String.format(Locale.ROOT, "music=%.2f->%.2f", musicBefore, musicAfter)
        val focus = when {
            !focusRequested -> "focus=no"
            focusGranted == true -> "focus=yes(granted)"
            focusGranted == false -> "focus=yes(refused)"
            else -> "focus=yes"
        }
        val render = when {
            cacheHit == true -> "cache=hit"
            renderMs != null -> "cache=miss render=${renderMs}ms"
            else -> "render=none"
        }
        val routeText = if (fallbackReason != null) "FALLBACK reason=$fallbackReason" else route.toString()
        return "prompt route=$routeText $focus $music $render leadIn=${leadInMs}ms len=${durationMs}ms prio=$priority" + (if (out != null) " out=$out" else "") + " \"${text.take(60)}\""
    }
}

/**
 * How long a prompt waits for its render (pure, unit-tested). A prompt is never spoken by the raw system voice: it
 * waits until its render is there, and only after [HARD_CAP_MS] it is dropped (with a log line), whatever its priority.
 * The clock starts when the engine really starts to synthesize that prompt, not when it was handed to the speaker: the
 * time behind another synthesis (a prefetch, the warm-up) or behind the engine start does not count. (Until 2026-12-08
 * a late prompt, 1.2 s urgent / 3 s routine / 6 s cold after it was handed over, went to the system voice instead.)
 * A prompt that would be spoken too late to be true is dropped as well ([stale], counted from the hand-over).
 */
object PromptDeadline {
    /** A render that is not there this long after its synthesis started is given up: the prompt is dropped. */
    const val HARD_CAP_MS = 8000L
    const val REASON = "render-deadline"

    /** Why a prompt whose render failed twice was dropped (for the log). */
    const val REASON_FAILED = "render-failed"

    /** [waitedMs]: time since the synthesis of the prompt started. */
    fun expired(waitedMs: Long): Boolean = waitedMs >= HARD_CAP_MS

    /** Ms left until the prompt is dropped, never negative. */
    fun remainingMs(waitedMs: Long): Long = (HARD_CAP_MS - waitedMs).coerceAtLeast(0L)

    /**
     * The second limit, counted from the moment the prompt was handed to the speaker: a prompt that is at the head of
     * the queue and STILL has no render after this time is out of date and is dropped instead of spoken late. An urgent
     * prompt ("now turn right", "in 300 meters") is wrong a few seconds later; a routine one may wait longer (it also
     * covers an engine that never reports its start). A prompt that is rendered and only waits behind the one being
     * spoken is not touched by it.
     */
    const val STALE_URGENT_MS = 3000L
    const val STALE_ROUTINE_MS = 10_000L
    const val REASON_STALE = "stale"

    fun staleCapMs(priority: PromptPriority): Long = if (priority == PromptPriority.URGENT) STALE_URGENT_MS else STALE_ROUTINE_MS

    /** [waitedMs]: time since the prompt was handed to the speaker. */
    fun stale(priority: PromptPriority, waitedMs: Long): Boolean = waitedMs >= staleCapMs(priority)

    /**
     * A burst (guidance focus held, own music lowered) whose next prompt is still being rendered while nothing plays is
     * closed after this wait, so the music is not held down in silence; the prompt opens a new burst when it starts.
     */
    const val BURST_WAIT_MS = 1000L
}

/** Which maneuvers are rendered ahead (pure, unit-tested). */
object PromptPrefetch {
    /** The next maneuver and the two after it: at the start of a route the first three, later two ahead of the next one. */
    const val WINDOW = 3

    /** Indices of the maneuvers to prefetch for the next maneuver [next] of a route with [total] maneuvers. */
    fun indices(next: Int, total: Int, window: Int = WINDOW): List<Int> {
        if (next < 0 || next >= total || window <= 0) return emptyList()
        return (next until minOf(total, next + window)).toList()
    }
}

/** The short throwaway phrase that warms up the speech engine and the render path (no sound is made). */
object WarmUpPhrase {
    fun text(language: NavLanguage): String = when (language) {
        NavLanguage.ENGLISH -> "Navigation ready."
        NavLanguage.GERMAN -> "Navigation bereit."
    }
}

/**
 * Keeps the speech engine hot during a trip (pure, unit-tested). Evidence from the car box (2026-12-10): the render time
 * of a prompt grows with the idle gap before it, and every prompt after a gap of 13-50 min hit the 8 s cap. So while a
 * trip is active and the engine has not rendered anything for [IDLE_THRESHOLD_MS], a tiny throwaway phrase is rendered
 * (never played, no audio focus, no duck). The cost is capped: at most [MAX_PER_HOUR] warm renders an hour (the
 * threshold alone allows 80); a prompt that is due soon ([PREWARM_WITHIN_S]) may exceed the cap.
 */
object TtsWarmRule {
    /** Idle gap since the last render of the engine from which it is warmed again (the only place of this number). */
    const val IDLE_THRESHOLD_MS = 20_000L

    /** How often the rule is looked at while a trip runs. */
    const val CHECK_INTERVAL_MS = 5_000L

    /** The next prompt is due within this many seconds: warm even over the hourly cap. */
    const val PREWARM_WITHIN_S = 15.0

    const val MAX_PER_HOUR = 180
    const val HOUR_MS = 3_600_000L

    /** [engineIdleMs]: ms since the engine last rendered (null: it has not in this process, counts as idle). */
    fun isIdle(engineIdleMs: Long?): Boolean = engineIdleMs == null || engineIdleMs >= IDLE_THRESHOLD_MS

    fun shouldWarm(
        tripActive: Boolean,
        busy: Boolean,
        engineReady: Boolean,
        engineIdleMs: Long?,
        warmsLastHour: Int,
        secondsUntilNextPrompt: Double,
    ): Boolean {
        if (!tripActive || busy || !engineReady || !isIdle(engineIdleMs)) return false
        return warmsLastHour < MAX_PER_HOUR || secondsUntilNextPrompt <= PREWARM_WITHIN_S
    }

    /**
     * A render that failed for the first time is asked for again on a fresh engine instance (not on the same one) when
     * the engine was idle before it: a cold engine that hung or refused will not do better a second time.
     */
    fun retryOnFreshEngine(error: String?, engineIdleMs: Long?): Boolean =
        error != null && error != "cancelled" && isIdle(engineIdleMs)
}

/**
 * A rendered prompt that still waits behind another one when its [Prompt.validForMs] is over is dropped (pure,
 * unit-tested): "In 300 meters" spoken 6 s late is wrong. Counted from the hand-over to the speaker.
 */
object LatePrompt {
    const val REASON = "late"

    /** The most of the render time that is forgiven (the prompt only waited for its own synthesis). */
    const val RENDER_GRACE_MAX_MS = 4000L

    /**
     * [waitedMs] since the hand-over, [renderWaitMs] of it spent on the prompt's own render. 11b: a prompt that only waited for its own render is still spoken
     * (the wait behind another prompt is what makes it late); the render time forgiven is capped at [RENDER_GRACE_MAX_MS].
     */
    fun isLate(validForMs: Long?, waitedMs: Long, renderWaitMs: Long = 0L): Boolean =
        validForMs != null && waitedMs - renderWaitMs.coerceIn(0L, RENDER_GRACE_MAX_MS) >= validForMs
}

/**
 * Predicted render time of a text that is not cached (pure, unit-tested), from the measurements in announce.log (2026-12-15): warm engine 70-110 ms for a
 * short text, a cold engine (idle for [TtsWarmRule.IDLE_THRESHOLD_MS] or more) 300 ms for the first short one and 3.0 s for 105 characters.
 */
object RenderEstimate {
    fun seconds(chars: Int, cold: Boolean): Double = if (cold) 0.3 + 0.026 * chars else 0.08 + 0.0008 * chars
}
