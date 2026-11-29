package com.smsoft.carnavigationhelper.nav

/**
 * When sound with a real level last left the app's output (pure, unit-tested): the music, measured at the stream
 * ([OwnMusic.level]), the spoken part of the prompts and their wake pre-roll. A run is sound without a gap longer than
 * [gapMs]; the keep-alive dither and silent lead-ins are not sound here. Fed from the main thread and read there;
 * synchronized because the music player and the speaker are different objects.
 */
class OutputActivity(private val gapMs: Long = PathWake.AWAKE_WINDOW_MS) {
    private var runStartMs = -1L
    private var lastMs = -1L

    /** Sound is leaving the output now. */
    @Synchronized
    fun heard(nowMs: Long) = heardSpan(nowMs, nowMs)

    /** Sound left the output from [fromMs] to [toMs] (a prompt that was spoken, with its wake pre-roll). */
    @Synchronized
    fun heardSpan(fromMs: Long, toMs: Long) {
        val from = minOf(fromMs, toMs)
        // A new run after a gap (or when the clock went back)
        if (lastMs < 0 || from - lastMs > gapMs || toMs < lastMs) runStartMs = from
        lastMs = toMs
    }

    /** Ms since the last sound, null when there was none in this process. */
    @Synchronized
    fun silentMs(nowMs: Long): Long? = if (lastMs < 0) null else (nowMs - lastMs).coerceAtLeast(0L)

    /** How long the run of sound lasted that ended last (or still goes on), null when there was none. */
    @Synchronized
    fun runMs(): Long? = if (lastMs < 0) null else lastMs - runStartMs

    @Synchronized
    fun reset() {
        runStartMs = -1L
        lastMs = -1L
    }
}

/**
 * The wake pre-roll of a prompt (pure, unit-tested): the start of a prompt must not depend on the output being awake.
 * Used by the BASS output only (setting "Prompt output" = BASS): it was a workaround for the unproven idea that the
 * hardware sleeps. The navigation stream (default) does not use it, see [NavStreamStart].
 *
 *
 * The keep-alive ([AudioPathPolicy]) and "the own music plays" only say that Android's side of the path runs. What sits
 * behind it (the adapter of the box, the head unit, the amplifier) can still sleep: the keep-alive is dither at
 * -72 dBFS, a paused, stalled or silent song is no sound at all, and the old lead-in was exact zeros. So after minutes
 * without a prompt the first words were lost although every check said "awake". The rule here does not trust any of
 * that: only sound with a real level that left the output a moment ago ([OutputActivity]) proves the path is awake.
 * Otherwise the prompt gets a pre-roll of [com.smsoft.carnavigationhelper.audio.WakeSignal], long enough for the path
 * to wake, and the prompt is delayed by it (the announce distances allow for that, [extraStartDelayMs]). With music that is
 * really heard nothing is added.
 */
object PathWake {
    /**
     * Sound within this time before the prompt: the path cannot have gone to sleep yet. Short on purpose: how fast the
     * path of the car sleeps is not measured, and a pre-roll too many costs nothing but the earlier start it is given.
     */
    const val AWAKE_WINDOW_MS = 3_000L

    /**
     * Length of the pre-roll: the path must have had sound for this long before the first word. The setting "audio
     * delay compensation" lengthens it for a slow path, up to [MAX_MS].
     */
    const val DEFAULT_MS = 800
    const val MAX_MS = 1_500

    /** A peak level of the music stream above this (linear, -45 dBFS) is sound that keeps the path awake. */
    const val AUDIBLE_PEAK = 0.0056f

    fun isAudible(peak: Float): Boolean = !peak.isNaN() && peak >= AUDIBLE_PEAK

    /** Length of the pre-roll for a path that is not proven awake. [audioLagMs]: the audio delay setting ([AudioLag]). */
    fun lengthMs(audioLagMs: Int): Int = maxOf(DEFAULT_MS, audioLagMs).coerceAtMost(MAX_MS)

    /**
     * Ms of wake pre-roll the prompt needs, 0 when the path is awake. [silentMs]: since sound last left the output,
     * null = never. [soundRunMs]: how long that sound lasted, null = never. Sound that ended [AWAKE_WINDOW_MS] ago or
     * earlier proves nothing: the whole pre-roll. Recent sound counts for as long as it lasted: music that only just
     * started, or the pre-roll of a prompt that was cut before its words, leaves only the rest to play, so a prompt
     * that replaces a cut one does not pay the pre-roll twice.
     */
    fun preRollMs(silentMs: Long?, soundRunMs: Long?, audioLagMs: Int): Int {
        val need = lengthMs(audioLagMs)
        if (silentMs == null || soundRunMs == null || silentMs !in 0 until AWAKE_WINDOW_MS) return need
        return (need - soundRunMs.coerceAtLeast(0L)).coerceIn(0L, need.toLong()).toInt()
    }

    /** True when the path is proven awake by sound that left the output a moment ago and lasted long enough. */
    fun isAwake(silentMs: Long?, soundRunMs: Long?, audioLagMs: Int = 0): Boolean =
        preRollMs(silentMs, soundRunMs, audioLagMs) == 0

    /**
     * The start of a prompt ([PromptStartRule]) with the pre-roll: lead-in and duck pad together are never shorter than
     * it, and the whole time before the words is then the wake signal instead of silence ([PromptStartRule.Start.wake]).
     * An awake path keeps what the rule said (nothing is added next to music that is heard).
     */
    fun apply(start: PromptStartRule.Start, silentMs: Long?, soundRunMs: Long?, audioLagMs: Int): PromptStartRule.Start {
        val wake = preRollMs(silentMs, soundRunMs, audioLagMs)
        if (wake <= 0) return start
        return start.copy(leadMs = maxOf(start.leadMs, wake - start.padMs), wake = true)
    }

    /**
     * How much later than after the short lead-in ([AnnouncementPlanner.LEAD_IN_MS], which the announce distances
     * already allow for) the first word of a prompt comes that would start now during a trip (the keep-alive runs): the
     * duck pad next to [ownMusic], or the wake pre-roll when that is longer. [AnnounceDistances] starts a prompt this
     * much earlier, so the pre-roll does not make it late.
     */
    fun extraStartDelayMs(silentMs: Long?, soundRunMs: Long?, audioLagMs: Int, ownMusic: Boolean): Int {
        val start = maxOf(preRollMs(silentMs, soundRunMs, audioLagMs), if (ownMusic) MusicDuck.PAD_MS else AnnouncementPlanner.LEAD_IN_MS)
        return (start - AnnouncementPlanner.LEAD_IN_MS).coerceAtLeast(0)
    }
}
