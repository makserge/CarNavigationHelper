package com.smsoft.carnavigationhelper.nav

import java.security.MessageDigest
import java.util.Locale

/** How a prompt reaches the car. */
enum class AnnouncementRoute {
    /** Rendered, played by the app's BASS output while its own music plays: the music is lowered in the app. */
    MIX_WITH_MUSIC,
    /** Rendered, played by the app's BASS output alone (no own music): the output has to start first (lead-in). */
    MIX_ALONE,
    /** The speech engine plays the prompt itself (the fallback when rendering failed or came too late). */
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
    fun normalizeText(text: String): String = text.trim().replace(Regex("\\s+"), " ")

    fun of(
        engine: String?,
        voice: String?,
        language: NavLanguage,
        text: String,
        chainVersion: Int = com.smsoft.carnavigationhelper.audio.VoiceChain.VERSION,
    ): String {
        val raw = listOf(
            "v$chainVersion",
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
 * first one may play, and only once it is ready (rendered, or failed: then the caller speaks it with the system
 * voice). A routine prompt waits behind the open ones; a more urgent one drops them all ([InterruptRule]).
 */
class PromptQueue<T> {
    enum class State { RENDERING, READY, FAILED, PLAYING }

    class Entry<T>(val id: Long, val item: T, val priority: PromptPriority) {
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
    fun add(id: Long, item: T, priority: PromptPriority, ready: Boolean = false): List<Entry<T>> {
        val dropped = if (InterruptRule.decide(priorities, priority) == InterruptRule.Decision.INTERRUPT) clear() else emptyList()
        entries.add(Entry(id, item, priority).also { if (ready) it.state = State.READY })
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
        /** Why the system voice speaks a prompt that was meant to be mixed (null: not a fallback), e.g. "render-deadline". */
        fallbackReason: String? = null,
        /** The output that plays the prompt: "nav" (navigation stream) or "bass" (old output); null for the system voice. */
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
 * How long a prompt may wait for its render before the system voice speaks it instead (pure, unit-tested). An urgent
 * prompt (the "now" stage) is late quickly, a routine one can wait longer for the render. The render goes on after the
 * fallback, so the cache has the prompt next time.
 */
object PromptDeadline {
    const val URGENT_MS = 1200L
    const val ROUTINE_MS = 3000L
    const val REASON = "render-deadline"

    fun limitMs(priority: PromptPriority): Long = if (priority == PromptPriority.URGENT) URGENT_MS else ROUTINE_MS

    /** [waitedMs]: time since the prompt was handed to the speaker. */
    fun expired(waitedMs: Long, priority: PromptPriority): Boolean = waitedMs >= limitMs(priority)

    /** Ms left until the deadline, never negative. */
    fun remainingMs(waitedMs: Long, priority: PromptPriority): Long = (limitMs(priority) - waitedMs).coerceAtLeast(0L)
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
