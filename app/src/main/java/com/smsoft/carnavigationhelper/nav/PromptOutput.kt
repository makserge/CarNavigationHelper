package com.smsoft.carnavigationhelper.nav

/**
 * Where the rendered prompts leave the app: always [NAV], an AudioTrack on the navigation guidance usage, the way a
 * navigation app (Waze) plays its voice: the car sees a guidance stream. (Until 2026-12-08 there was a second output,
 * a push stream of the app's BASS device on the media usage, and a setting to choose it; announcements sounded
 * different on it, so it is gone. A stored "bass" reads as [NAV].)
 */
enum class PromptOutputMode(val key: String) {
    NAV("nav");

    companion object {
        val DEFAULT = NAV

        /** The stored [key]; anything unknown (the old "bass", or missing) is the [DEFAULT]. */
        fun fromKey(key: String?): PromptOutputMode = entries.firstOrNull { it.key == key } ?: DEFAULT
    }
}

/**
 * One prompt on the navigation stream (a new sink per prompt; pure interface, the implementation is
 * [AudioTrackPromptSink]). All callbacks of [Listener] may come on any thread; [PromptPlayer] moves them to its own thread.
 */
interface PromptSink {
    val mode: PromptOutputMode

    /**
     * What the output did about the loudness boost ([PromptLevel]) for this prompt, for the log: e.g. "on(+600mB)" or
     * "failed"; null before [start] or when the output has no such effect.
     */
    val boostInfo: String? get() = null

    /** The output device the track is routed to once it plays (e.g. "BUS"), null when not known. */
    val routedDevice: String? get() = null

    /** Test fields for the per-prompt line (null = not known): ms from play() to the first moved playback head... */
    val startLagMs: Long? get() = null

    /** The loudness effect (enabled, control) read again a moment after play(), "samples" when the boost is in the samples. */
    val enhancerLater: String? get() = null

    /** Underruns of the track so far (null = not known). */
    val underruns: Int? get() = null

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

/** How a prompt that was started ended. [out] is the output that played it (always the navigation stream). */
data class PromptEnded(val out: PromptOutputMode, val completed: Boolean, val underruns: Int? = null)

/**
 * The output a prompt started on (always the navigation stream), and why it did not start at once ([retryReason], null =
 * it plays; else the stream is tried once more after [PromptPlayer.RETRY_DELAY_MS]).
 */
data class PromptStarted(val out: PromptOutputMode, val retryReason: String?)

/**
 * Plays one prompt at a time on the navigation stream (pure apart from the sinks [create] gives; unit-tested with fake
 * sinks). Call from one thread (the main thread): the callbacks of the sinks are moved there with [post].
 *
 * There is no other destination. A navigation stream that cannot be set up, or that fails before anything was heard,
 * is tried once more for the same prompt after [RETRY_DELAY_MS] ([postDelayed]); when that fails too the prompt ends
 * as failed (it is dropped, with a log line). Nothing is remembered about a failure: the next prompt tries the
 * navigation stream again.
 */
class PromptPlayer(
    private val create: () -> PromptSink,
    private val post: (() -> Unit) -> Unit,
    private val postDelayed: (Long, () -> Unit) -> Unit = { _, action -> post(action) },
    private val log: (String) -> Unit = {},
) {
    private class Active(
        val request: () -> PromptRequest,
        val onEnd: (PromptEnded) -> Unit,
    ) {
        // Null while the prompt waits for its second try
        var sink: PromptSink? = null
        var built: PromptRequest? = null
        var retried = false
        var paused = false
    }

    private var active: Active? = null
    private var counter = 0

    /** True while a prompt plays or waits for its second try on the navigation stream. */
    val isPlaying: Boolean get() = active != null

    /** Changes with every prompt that starts: tells a poll that its prompt is gone. */
    val generation: Int get() = counter

    /**
     * Starts a prompt on the navigation stream; [request] builds the samples (once, when the stream is set up). [onEnd]
     * runs once, on the calling thread's [post], when the prompt ended by itself or failed for good (also the second
     * try); it does not run after [stop]. A stream that does not start is tried again after [RETRY_DELAY_MS]: the
     * result says so ([PromptStarted.retryReason]), the prompt counts as playing meanwhile.
     */
    fun play(request: () -> PromptRequest, onEnd: (PromptEnded) -> Unit): PromptStarted {
        stop(0)
        counter++
        val entry = Active(request, onEnd)
        active = entry
        if (startSink(entry)) return PromptStarted(PromptOutputMode.NAV, null)
        log("navigation stream cannot start: trying again in ${RETRY_DELAY_MS}ms")
        scheduleRetry(entry, REASON_INIT)
        return PromptStarted(PromptOutputMode.NAV, REASON_INIT)
    }

    private fun startSink(entry: Active): Boolean {
        val sink = try {
            create()
        } catch (e: Exception) {
            log("navigation stream not created: $e")
            return false
        }
        val listener = object : PromptSink.Listener {
            override fun onCompleted() = post { if (active === entry && entry.sink === sink) finish(entry, true) }
            override fun onError(reason: String, playedFrames: Long) = post { if (active === entry && entry.sink === sink) failed(entry, reason, playedFrames) }
        }
        entry.sink = sink
        val ok = try {
            val r = entry.built ?: entry.request().also { entry.built = it }
            sink.start(r.samples, r.sampleRate, r.volume, listener)
        } catch (e: Exception) {
            log("navigation stream did not start: $e")
            false
        }
        if (!ok) {
            entry.sink = null
            try {
                sink.release()
            } catch (_: Exception) {
            }
        } else if (entry.paused) {
            sink.pause()
        }
        return ok
    }

    // The one second try of a prompt on the navigation stream; a prompt that was cut meanwhile is left alone
    private fun scheduleRetry(entry: Active, reason: String) {
        entry.retried = true
        postDelayed(RETRY_DELAY_MS) {
            if (active === entry) {
                if (startSink(entry)) {
                    log("navigation stream started on the second try ($reason)")
                } else {
                    log("navigation stream failed twice ($reason): the prompt is dropped, the next prompt tries the navigation stream again")
                    finish(entry, false)
                }
            }
        }
    }

    private fun finish(entry: Active, completed: Boolean) {
        active = null
        val underruns = try {
            entry.sink?.underruns
        } catch (_: Exception) {
            null
        }
        try {
            entry.sink?.release()
        } catch (_: Exception) {
        }
        entry.sink = null
        entry.onEnd(PromptEnded(PromptOutputMode.NAV, completed, underruns))
    }

    // The stream failed while it played: nothing heard yet = one more try on the navigation stream, else the prompt ends here
    private fun failed(entry: Active, reason: String, playedFrames: Long) {
        log("navigation stream failed after $playedFrames frames: $reason")
        if (playedFrames <= 0L && !entry.retried) {
            try {
                entry.sink?.release()
            } catch (_: Exception) {
            }
            entry.sink = null
            log("nothing was heard: trying the navigation stream again in ${RETRY_DELAY_MS}ms")
            scheduleRetry(entry, REASON_ERROR)
            return
        }
        finish(entry, false)
    }

    /** Frames played so far by the prompt that plays, -1 when none plays or the output does not know. */
    fun positionFrames(): Long = active?.sink?.positionFrames() ?: -1L

    /** The loudness boost of the prompt that plays ([PromptSink.boostInfo]), null when none plays or it is not known. */
    val boostInfo: String? get() = active?.sink?.boostInfo

    /** The device the prompt that plays is routed to ([PromptSink.routedDevice]), null when none plays or it is not known. */
    val routedDevice: String? get() = active?.sink?.routedDevice

    val startLagMs: Long? get() = active?.sink?.startLagMs
    val enhancerLater: String? get() = active?.sink?.enhancerLater
    val underruns: Int? get() = active?.sink?.underruns

    fun setVolume(volume: Float) {
        try {
            active?.sink?.setVolume(volume)
        } catch (_: Exception) {
        }
    }

    fun pause() {
        active?.paused = true
        active?.sink?.pause()
    }

    fun resume() {
        active?.paused = false
        active?.sink?.resume()
    }

    /**
     * Cuts the prompt that plays (urgent replacement, mute, end of the burst): it fades out over [fadeMs], its end
     * callback does not come (nor does its second try). Returns the frames it had played, -1 when none played or the
     * output did not know.
     */
    fun stop(fadeMs: Int): Long {
        val entry = active ?: return -1L
        active = null
        val sink = entry.sink ?: return -1L
        entry.sink = null
        val frames = try {
            sink.positionFrames()
        } catch (_: Exception) {
            -1L
        }
        try {
            sink.cancel(fadeMs)
        } catch (_: Exception) {
        }
        return frames
    }

    companion object {
        /** A navigation stream that did not start (or failed before anything was heard) is tried again after this long. */
        const val RETRY_DELAY_MS = 300L

        const val REASON_INIT = "nav-init-failed"
        const val REASON_ERROR = "nav-error"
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
    fun decide(begin: PromptStartRule.Start, cold: Boolean = false, idle: Boolean = false): PromptStartRule.Start {
        val pad = begin.padMs >= MIN_LEAD_MS
        var lead = if (pad) 0 else begin.leadMs.coerceIn(MIN_LEAD_MS, MAX_LEAD_MS)
        // A stream idle for a few seconds: the first frames of a new track are lost while the output path ramps up
        // (the first syllable was cut). Not with the music pad (the output runs), not for prompts that follow each other.
        if (idle && !pad) lead = maxOf(lead, IDLE_LEAD_MS)
        // A cold stream: the head unit opens its guidance channel and ramps its level, the words come after more silence
        // The duck pad already is silence in front of the words (the music ramps down meanwhile): it counts into the cold lead
        // instead of adding to it (lead + pad = COLD_LEAD_MS at least, not both in full)
        return PromptStartRule.Start(
            leadMs = if (cold) maxOf(lead, COLD_LEAD_MS - begin.padMs.coerceAtLeast(0)) else lead,
            padMs = begin.padMs, waitForReady = false, wake = false,
        )
    }

    /** Silence in front of the words when the navigation stream is cold ([isCold]). */
    const val COLD_LEAD_MS = 400

    /** Silence in front of the words when the stream was idle for [IDLE_AFTER_MS] (not yet cold). */
    const val IDLE_LEAD_MS = 250

    /** No prompt played on the navigation stream for this long: the output path may have gone to sleep. */
    const val IDLE_AFTER_MS = 5_000L

    /** True when the last prompt on the navigation stream ended [sinceLastMs] ago (null: none yet) and the path may sleep. */
    fun isIdle(sinceLastMs: Long?): Boolean = sinceLastMs == null || sinceLastMs > IDLE_AFTER_MS

    /** Wait after the focus grant before a cold navigation stream starts (nothing plays meanwhile). */
    const val COLD_OPEN_MS = 500

    /** The navigation stream counts as cold when no prompt played on it for this long (or none yet). */
    const val COLD_AFTER_MS = 60_000L

    /** True when the last prompt on the navigation stream ended [sinceLastMs] ago (null: none yet) and the stream went cold. */
    fun isCold(sinceLastMs: Long?): Boolean = sinceLastMs == null || sinceLastMs > COLD_AFTER_MS

    /**
     * How much later than after the short lead-in the announce distances already allow for
     * ([AnnouncementPlanner.LEAD_IN_MS]) the first word comes: the duck pad next to the own music, and on a cold
     * stream the open wait and the longer lead-in. The wake pre-roll is not part of the navigation stream.
     */
    fun extraStartDelayMs(ownMusic: Boolean, cold: Boolean = false, idle: Boolean = false, focusRequested: Boolean = true): Int {
        val base = if (ownMusic) MusicDuck.PAD_MS else if (idle) IDLE_LEAD_MS else MIN_LEAD_MS
        val warm = (base - AnnouncementPlanner.LEAD_IN_MS).coerceAtLeast(0)
        if (!cold) return warm
        // Cold: the open wait (only when the focus was requested, see [coldOpenWaitMs]) and the cold lead, of which the
        // pad (own music) is already part: pad and lead together are [COLD_LEAD_MS] at least
        return (maxOf(base, COLD_LEAD_MS) - AnnouncementPlanner.LEAD_IN_MS).coerceAtLeast(0) + coldOpenWaitMs(focusRequested)
    }

    /** The wait after the focus grant before a cold stream starts: only when a focus was requested (none next to the own music). */
    fun coldOpenWaitMs(focusRequested: Boolean): Int = if (focusRequested) COLD_OPEN_MS else 0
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

/**
 * Level of the navigation prompts above what the samples carry (pure, unit-tested). The samples are limited to
 * [com.smsoft.carnavigationhelper.audio.VoiceChain.CEILING], so the voice gain alone cannot make a prompt louder than a
 * peak at -1 dBFS. A LoudnessEnhancer on the track's audio session adds this much on top (its own limiter stops clipping).
 */
object PromptLevel {
    /** Boost at the top of the voice volume setting (100 %): +2 dB (2026-12-21: was +6 dB, prompts were far louder than the music). */
    const val MAX_BOOST_MB = 200

    /** Hard cap of any boost handed to the effect. */
    const val HARD_CAP_MB = 900

    /** Boost in millibel: 0 = mute stays mute, else always the full boost. The volume setting is the track volume only (it used to scale the boost too: 50 % was -9 dB, not -6 dB). */
    fun boostMb(volume: Float): Int {
        if (volume.isNaN() || volume <= 0f) return 0
        return MAX_BOOST_MB.coerceIn(0, HARD_CAP_MB)
    }
}
