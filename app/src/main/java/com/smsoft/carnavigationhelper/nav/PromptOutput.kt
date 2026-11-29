package com.smsoft.carnavigationhelper.nav

/**
 * Where the rendered prompts leave the app (setting "Prompt output"). [NAV] is an AudioTrack on the navigation guidance
 * usage, the way a navigation app (Waze) plays its voice: the car sees a guidance stream. [BASS] is the old output: a
 * push stream of the app's BASS device (media usage), mixed with the music, with the wake pre-roll ([PathWake]).
 */
enum class PromptOutputMode(val key: String) {
    NAV("nav"),
    BASS("bass");

    companion object {
        val DEFAULT = NAV

        /** The stored [key]; anything unknown (or missing) is the [DEFAULT]. */
        fun fromKey(key: String?): PromptOutputMode = entries.firstOrNull { it.key == key } ?: DEFAULT
    }
}

/**
 * One prompt on one output (a new sink per prompt; pure interface, the implementations are [AudioTrackPromptSink] and
 * [BassPromptSink]). All callbacks of [Listener] may come on any thread; [PromptPlayer] moves them to its own thread.
 */
interface PromptSink {
    val mode: PromptOutputMode

    /** BASS_IsStarted() just before the stream started (BASS output only; null for any other). */
    val startedBefore: Int? get() = null

    /**
     * Takes the mono [samples] (floats at [sampleRate], lead-in and voice gain already in them) and starts to play them
     * with the stream volume [volume] (0..1). False when the output could not be set up: nothing plays, nothing is
     * left to release. After true exactly one of [Listener.onCompleted] / [Listener.onError] follows, unless [cancel].
     */
    fun start(samples: FloatArray, sampleRate: Int, volume: Float, listener: Listener): Boolean

    /** Holds the playback (the buffer is kept); [resume] goes on. */
    fun pause()

    fun resume()

    fun setVolume(volume: Float)

    /** Frames of the prompt played so far (at the prompt's sample rate), -1 when unknown or not playing. */
    fun positionFrames(): Long

    /** Ends the prompt now, fading out over [fadeMs]; the callbacks do not come any more. Frees the output (also later). */
    fun cancel(fadeMs: Int)

    /** Frees the output after the prompt ended by itself (or failed). Idempotent. */
    fun release()

    interface Listener {
        fun onCompleted()

        /** The output failed after [playedFrames] frames (0 = nothing was heard). */
        fun onError(reason: String, playedFrames: Long)
    }
}

/** What a [PromptPlayer] plays: [samples] at [sampleRate] with the stream volume. */
class PromptRequest(val samples: FloatArray, val sampleRate: Int, val volume: Float)

/** How a prompt that was started ended. [out] is the output that played the end of it. */
data class PromptEnded(val out: PromptOutputMode, val completed: Boolean)

/** The output a prompt started on, and why it is not the chosen one ([fallbackReason], null = the chosen one). */
data class PromptStarted(val out: PromptOutputMode, val fallbackReason: String?)

/**
 * Plays one prompt at a time on the chosen output and falls back to the BASS output when the navigation stream does not
 * work (pure apart from the sinks [create] gives; unit-tested with fake sinks). Call from one thread (the main thread):
 * the callbacks of the sinks are moved there with [post].
 *
 * A navigation stream that cannot be set up, or that fails before anything was heard, is replaced by BASS for this
 * prompt and for the next ones ([navBroken] until the setting is changed): a prompt must not be lost because of the
 * output the setting asked for.
 */
class PromptPlayer(
    private val create: (PromptOutputMode) -> PromptSink,
    private val post: (() -> Unit) -> Unit,
    private val log: (String) -> Unit = {},
) {
    @Volatile
    var mode: PromptOutputMode = PromptOutputMode.DEFAULT
        private set

    @Volatile
    private var navBroken: String? = null

    private class Active(
        val generation: Int,
        val sink: PromptSink,
        val request: (PromptOutputMode) -> PromptRequest,
        val onEnd: (PromptEnded) -> Unit,
    )

    private var active: Active? = null
    private var counter = 0

    /** Changes the setting (and gives the navigation stream another chance). A prompt that plays is not touched. */
    fun setMode(mode: PromptOutputMode) {
        this.mode = mode
        navBroken = null
    }

    /** The output the next prompt goes to: the setting, unless the navigation stream failed meanwhile. */
    fun effectiveMode(): PromptOutputMode = if (mode == PromptOutputMode.NAV && navBroken == null) PromptOutputMode.NAV else PromptOutputMode.BASS

    val isPlaying: Boolean get() = active != null

    /** Changes with every prompt that starts (and every fallback): tells a poll that its prompt is gone. */
    val generation: Int get() = counter

    /**
     * Starts a prompt on [effectiveMode]; [requestFor] builds the samples for the output that is really used (the BASS
     * output has the wake pre-roll, the navigation stream does not), and may be asked again for the other output when
     * the first one fails. [onEnd] runs once, on the calling thread's [post], when the prompt ended by itself or failed
     * for good; it does not run after [stop]. Returns null when no output could start it (the caller falls back to the
     * system voice).
     */
    fun play(requestFor: (PromptOutputMode) -> PromptRequest, onEnd: (PromptEnded) -> Unit): PromptStarted? {
        stop(0)
        val first = effectiveMode()
        var reason: String? = navBroken?.takeIf { mode == PromptOutputMode.NAV }
        if (tryStart(first, requestFor, onEnd)) return PromptStarted(first, reason)
        if (first == PromptOutputMode.NAV) {
            reason = "nav-init-failed"
            navBroken = reason
            log("navigation stream cannot start, the BASS output plays the prompt")
            if (tryStart(PromptOutputMode.BASS, requestFor, onEnd)) return PromptStarted(PromptOutputMode.BASS, reason)
        }
        return null
    }

    private fun tryStart(out: PromptOutputMode, requestFor: (PromptOutputMode) -> PromptRequest, onEnd: (PromptEnded) -> Unit): Boolean {
        val sink = try {
            create(out)
        } catch (e: Exception) {
            log("$out output not created: $e")
            return false
        }
        val generation = ++counter
        val entry = Active(generation, sink, requestFor, onEnd)
        val listener = object : PromptSink.Listener {
            override fun onCompleted() = post { if (active?.generation == generation) finish(entry, true) }
            override fun onError(reason: String, playedFrames: Long) = post { if (active?.generation == generation) failed(entry, reason, playedFrames) }
        }
        active = entry
        val ok = try {
            val r = requestFor(out)
            sink.start(r.samples, r.sampleRate, r.volume, listener)
        } catch (e: Exception) {
            log("$out output did not start: $e")
            false
        }
        if (!ok) {
            active = null
            try {
                sink.release()
            } catch (_: Exception) {
            }
        }
        return ok
    }

    private fun finish(entry: Active, completed: Boolean) {
        active = null
        try {
            entry.sink.release()
        } catch (_: Exception) {
        }
        entry.onEnd(PromptEnded(entry.sink.mode, completed))
    }

    // The output failed while it played: nothing heard yet = the BASS output takes over, else the prompt ends here
    private fun failed(entry: Active, reason: String, playedFrames: Long) {
        log("${entry.sink.mode} output failed after $playedFrames frames: $reason")
        if (entry.sink.mode == PromptOutputMode.NAV) {
            navBroken = "nav-error"
            if (playedFrames <= 0L) {
                active = null
                try {
                    entry.sink.release()
                } catch (_: Exception) {
                }
                if (tryStart(PromptOutputMode.BASS, entry.request, entry.onEnd)) return
            }
        }
        finish(entry, false)
    }

    /** Frames played so far by the prompt that plays, -1 when none plays or the output does not know. */
    fun positionFrames(): Long = active?.sink?.positionFrames() ?: -1L

    val startedBefore: Int? get() = active?.sink?.startedBefore

    fun setVolume(volume: Float) {
        try {
            active?.sink?.setVolume(volume)
        } catch (_: Exception) {
        }
    }

    fun pause() {
        active?.sink?.pause()
    }

    fun resume() {
        active?.sink?.resume()
    }

    /**
     * Cuts the prompt that plays (urgent replacement, mute, end of the burst): it fades out over [fadeMs], its end
     * callback does not come. Returns the frames it had played, -1 when none played or the output did not know.
     */
    fun stop(fadeMs: Int): Long {
        val entry = active ?: return -1L
        active = null
        val frames = try {
            entry.sink.positionFrames()
        } catch (_: Exception) {
            -1L
        }
        try {
            entry.sink.cancel(fadeMs)
        } catch (_: Exception) {
        }
        return frames
    }
}

/** Lead-in and extra start delay of a prompt on the navigation stream (pure, unit-tested). */
object NavStreamStart {
    /** Silence in front of the words that an AudioTrack needs to be running when they start. */
    const val MIN_LEAD_MS = 100
    const val MAX_LEAD_MS = AnnouncementPlanner.LEAD_IN_MS

    /**
     * The start rule of the burst ([PromptStartRule]) for the navigation stream: no wake pre-roll, no wait for the
     * keep-alive, and never the long cold lead-in. The duck pad next to the own music stays (the track starts while the
     * music ramps down, so a pad that is long enough replaces the lead-in). Otherwise a short silent lead-in of
     * [MIN_LEAD_MS]..[MAX_LEAD_MS] comes before the words, as it does with Waze.
     */
    fun decide(begin: PromptStartRule.Start): PromptStartRule.Start {
        val lead = if (begin.padMs >= MIN_LEAD_MS) 0 else begin.leadMs.coerceIn(MIN_LEAD_MS, MAX_LEAD_MS)
        return PromptStartRule.Start(leadMs = lead, padMs = begin.padMs, waitForReady = false, wake = false)
    }

    /**
     * How much later than after the short lead-in the announce distances already allow for
     * ([AnnouncementPlanner.LEAD_IN_MS]) the first word comes: only the duck pad next to the own music. The wake
     * pre-roll is not part of the navigation stream.
     */
    fun extraStartDelayMs(ownMusic: Boolean): Int =
        ((if (ownMusic) MusicDuck.PAD_MS else MIN_LEAD_MS) - AnnouncementPlanner.LEAD_IN_MS).coerceAtLeast(0)
}

/** When sound of a prompt left the output (for [OutputActivity]) (pure, unit-tested). */
object PlayedSpan {
    /**
     * The end of the sound of a prompt: [nowMs] when it ended by itself ([playedFrames] < 0), else where its position got
     * to, never later than [nowMs]. A prompt that is cut before its words has no span ([fromMs] not reached).
     */
    fun endMs(startedMs: Long, nowMs: Long, playedFrames: Long, sampleRate: Int): Long {
        if (playedFrames < 0 || sampleRate <= 0) return nowMs
        return minOf(nowMs, startedMs + playedFrames * 1000L / sampleRate)
    }
}

/** Buffer and sample format of the navigation stream track (pure, unit-tested). */
object NavTrackFormat {
    /** The track buffer holds at least this much audio: the writer thread (blocking writes) is never starved by a late slice. */
    const val BUFFER_MS = 400

    /**
     * Buffer size in bytes: at least [BUFFER_MS] of audio and at least four times what the device says it needs at
     * least ([minBufferBytes], <= 0 when it did not say), rounded up to whole frames.
     */
    fun bufferBytes(minBufferBytes: Int, sampleRate: Int, bytesPerFrame: Int): Int {
        val wanted = (sampleRate.toLong() * BUFFER_MS / 1000) * bytesPerFrame
        val byDevice = if (minBufferBytes > 0) minBufferBytes.toLong() * 4 else 0L
        val bytes = maxOf(wanted, byDevice).coerceAtMost(Int.MAX_VALUE.toLong() / 2)
        val frames = (bytes + bytesPerFrame - 1) / bytesPerFrame
        return (frames * bytesPerFrame).toInt()
    }

    /** One write is at most this many frames (a quarter of the buffer): a cut never waits for a long blocking write. */
    fun sliceFrames(bufferBytes: Int, bytesPerFrame: Int): Int = (bufferBytes / bytesPerFrame / 4).coerceAtLeast(1)

    /** 16-bit PCM of [src] ([off] .. [off]+[len]) into [dst], clipped to -1..1 (the track format when float is refused). */
    fun toPcm16(src: FloatArray, off: Int, len: Int, dst: ShortArray) {
        for (i in 0 until len) {
            val v = src[off + i]
            val c = if (v.isNaN()) 0f else v.coerceIn(-1f, 1f)
            dst[i] = Math.round(c * 32767f).toShort()
        }
    }
}
