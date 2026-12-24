package com.smsoft.carnavigationhelper.nav

import android.content.Context
import android.content.Intent
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Handler
import android.os.Looper
import android.os.Process
import android.os.SystemClock
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.speech.tts.Voice
import android.util.Log
import com.smsoft.carnavigationhelper.audio.PathReadiness
import com.smsoft.carnavigationhelper.audio.Pcm
import com.smsoft.carnavigationhelper.audio.VoiceChain
import com.smsoft.carnavigationhelper.audio.WakeSignal
import com.smsoft.carnavigationhelper.diag.AnnounceDiagLog
import com.smsoft.carnavigationhelper.diag.PromptDiag
import java.io.File
import java.util.Locale
import java.util.concurrent.Executors
import kotlin.math.roundToInt

/** Speaks navigation prompts. */
interface Speaker {
    fun speak(text: String, language: NavLanguage)
    fun stop()
    fun isVoiceAvailable(language: NavLanguage): Boolean
    fun release()

    /** Like [speak], with the [priority] that decides whether a prompt being spoken may be cut. Default: [speak]. */
    fun speak(text: String, language: NavLanguage, priority: PromptPriority) = speak(text, language)

    /**
     * Like [speak] with [priority]; [key] names what the prompt is about (a queued prompt with the same key is replaced),
     * [validForMs]: the prompt is dropped when it is still waiting this long after it was handed over. Default: [speak].
     */
    fun speak(text: String, language: NavLanguage, priority: PromptPriority, key: String?, validForMs: Long?) =
        speak(text, language, priority)

    /**
     * A short "ding" before a spoken notice (rerouting), through the same queue, focus and navigation stream as the
     * spoken prompts, so it keeps their order and rules. [key] as in [speak]. Default: ignored.
     */
    fun playDing(priority: PromptPriority, key: String?) {}

    /** A prompt is open (rendering, waiting or speaking). Default: false. */
    fun isBusy(): Boolean = false

    /** Ms since the last prompt ended (or was cut), null when none did yet. Default: null. */
    fun msSinceSpeechEnd(): Long? = null

    /** The length in seconds of the rendered prompt [text] when it is known, else null. Default: null. */
    fun knownSpeechSeconds(text: String): Double? = null

    /** Seconds the synthesis of [text] is predicted to take: 0 when it is rendered already, else from the engine idle time and the length. Default: 0. */
    fun predictedRenderSeconds(text: String): Double = 0.0

    /** A line for the diagnostics log (why a prompt was shortened, kept or dropped). Default: ignored. */
    fun note(text: String) {}

    /** Whether the prompts take the audio focus ([FocusMode]). Default: ignored. */
    fun setFocusMode(mode: FocusMode) {}

    /** Experimental: an inaudible stream on the guidance usage plays during a trip. Default: ignored. */
    fun setGuidanceKeepAlive(enabled: Boolean) {}

    /** The owner marks the last prompt as "quiet": an event line in the audio log. Default: ignored. */
    fun markQuiet() {}

    /** The test switches of the quiet-prompt experiments ([AudioTestFlags], all off = today's behaviour). Default: ignored. */
    fun setAudioTestFlags(flags: AudioTestFlags) {}

    /** Parked test: [text] is spoken at gaps of 10 s, 30 s, 90 s and 5 min after the end of the previous prompt. Default: ignored. */
    fun startParkedTest(text: String, language: NavLanguage) {}

    fun stopParkedTest() {}

    /** Loudness of the spoken prompts in percent (0..100, 100 = unchanged). Default: ignored. */
    fun setVolume(percent: Int) {}

    /** Extra gain of the voice in dB (0..12). Default: ignored. */
    fun setVoiceGainDb(db: Double) {}

    /** Engine and voices. Default: ignored. */
    fun setVoiceSelection(selection: VoiceSelection) {}

    /** Renders [texts] ahead (no sound), so they start without delay when they are spoken. Default: ignored. */
    fun prepare(texts: List<String>, language: NavLanguage) {}

    /**
     * Starts the speech engine and renders one short throwaway phrase (no sound), so the first real prompt does not pay
     * the engine start and the voice loading. Default: ignored.
     */
    fun warmUp(language: NavLanguage) {}

    /** A navigation or EV trip ([source]) begins or ends: the audio path is kept awake meanwhile. Default: ignored. */
    fun setTripActive(source: String, active: Boolean) {}

    /** The setting "keep audio path awake during navigation". Default: ignored. */
    fun setKeepPathAwake(enabled: Boolean) {}

    /**
     * Seconds the first word of a prompt handed over now would come later than usual: the duck pad next to the own
     * music and the open wait of a cold navigation stream ([NavStreamStart]). The prompts are started that much
     * earlier. Default: 0.
     */
    fun extraStartDelaySeconds(): Double = 0.0

    /**
     * Speaks [text] now with the voice [voiceName] ("" or null = automatic), cutting what is spoken: the play button
     * of the voice list. Default: [speak].
     */
    fun preview(text: String, language: NavLanguage, voiceName: String?) {
        stop()
        speak(text, language)
    }
}

/** Loudness of the voice as the engine parameter (pure, unit-tested). */
object VoiceVolume {
    fun clamp(percent: Int): Int = percent.coerceIn(0, 100)

    /** The value for TextToSpeech.Engine.KEY_PARAM_VOLUME, 0.0..1.0. */
    fun engineValue(percent: Int): Float = clamp(percent) / 100f
}

/** The extra voice gain (pure, unit-tested). */
object VoiceGain {
    const val MIN_DB = 0.0
    const val MAX_DB = 12.0
    const val DEFAULT_DB = 8.0
    const val STEP_DB = 0.5

    fun clamp(db: Double): Double = if (db.isNaN()) DEFAULT_DB else (Math.round(db / STEP_DB) * STEP_DB).coerceIn(MIN_DB, MAX_DB)

    /** The gain in millibel (for the log; the gain itself is applied to the rendered samples, see VoiceChain.playback). */
    fun millibel(db: Double): Int = (clamp(db) * 100).roundToInt()
}

/** Which language the engine speaks when the requested one has no voice (pure, unit-tested). */
object SpeakerLanguage {
    /** [requested] when [setUsable] accepts it, else the other language when it is accepted, else null. */
    fun pick(requested: NavLanguage, setUsable: (NavLanguage) -> Boolean): NavLanguage? {
        if (setUsable(requested)) return requested
        val other = NavLanguage.entries.firstOrNull { it != requested } ?: return null
        return if (setUsable(other)) other else null
    }
}

/**
 * The utterances that are open (spoken or queued), by id, with their priority (pure, unit-tested). A callback of an
 * utterance that was dropped by [clear] (stop) or already finished is ignored: it must not end the "speaking" state
 * of a later one.
 */
class UtteranceTracker {
    private val open = LinkedHashMap<String, PromptPriority>()

    val count: Int get() = open.size

    /** The priorities of the open utterances, oldest first. */
    val priorities: Collection<PromptPriority> get() = open.values.toList()

    fun begin(id: String, priority: PromptPriority = PromptPriority.ROUTINE) {
        open[id] = priority
    }

    /** True when [id] was open and it was the last one: the audio focus can be given back. */
    fun finish(id: String?): Boolean = id != null && open.remove(id) != null && open.isEmpty()

    fun clear() = open.clear()
}

/**
 * [Speaker] on the Android text to speech engine. The engine starts on the first use (or [whenReady]); texts spoken
 * before it is ready wait for it.
 *
 * The engine only renders each prompt to a file
 * (TextToSpeech.synthesizeToFile, at its own sample rate), the [VoiceChain] cleans it up once (high-pass, presence,
 * level, compressor, limiter) and it is cached ([PromptRenderer]). It is then played, ALWAYS, as an AudioTrack on the
 * navigation guidance usage ([PromptPlayer], [AudioTrackPromptSink]) with the voice gain in the samples and a +6 dB
 * LoudnessEnhancer on the track: one path, so every announcement has the same loudness and sound. The app's own music
 * is lowered in the app meanwhile ([OwnAnnouncement] -> BassPlayer, the "music level during announcements" setting),
 * and the transient MAY_DUCK focus with the navigation guidance usage is requested, so another app lowers its music
 * (as Waze does). During a navigation or EV trip (and two minutes after) the [AudioPathKeeper] holds the audio path
 * awake with a permanent inaudible keep-alive stream.
 *
 * There is no other way out of the app (owner decision 2026-12-08; before that a prompt could also leave by the BASS
 * media output or be spoken raw by the engine, and sounded different each way):
 * - A navigation stream that does not start or fails before anything was heard is tried once more after a short delay
 *   ([PromptPlayer.RETRY_DELAY_MS]); the next prompt always tries the navigation stream again.
 * - The engine never speaks a prompt itself (no TextToSpeech.speak anywhere in this class). A prompt whose render is
 *   late waits for it; one whose render is not there [PromptDeadline.HARD_CAP_MS] after its synthesis started, or
 *   whose render failed twice, is dropped with a log line ("prompt DROPPED"). So is a prompt that is out of date: at
 *   the head of the queue and still without its render [PromptDeadline.staleCapMs] after it was handed over (3 s for
 *   an urgent one: "turn now" must not be spoken several hundred meters late).
 * - Nothing stops the engine while it renders (no QUEUE_FLUSH, no TextToSpeech.stop() for a prompt). Only a synthesis
 *   that timed out is flushed by the [PromptRenderer], and after two timeouts in a row the engine is started anew.
 * - While the next prompt is still rendered and nothing plays, the burst (focus, lowered music) is closed after
 *   [PromptDeadline.BURST_WAIT_MS]; the prompt opens a new one when it starts.
 *
 * A routine prompt waits behind the open ones (also while they are still rendered); a more urgent one cuts them
 * ([PromptQueue], [InterruptRule]). Each prompt writes one line to the log: adb logcat -s AnnounceAudio PromptTrack.
 * Call from the main thread (other threads are moved there).
 */
class AndroidSpeaker(context: Context) : Speaker {

    private class Job(
        val text: String,
        val language: NavLanguage,
        val priority: PromptPriority,
        // Preview of a voice: its name ("" = automatic), null = the stored choice
        val voiceOverride: String?,
        // What the prompt is about (a queued one with the same key is replaced) and how long it may wait (null = no limit)
        val key: String? = null,
        val validForMs: Long? = null,
    ) {
        // Level of the samples that were handed to the track (active RMS and peak, dBFS), measured once per prompt
        var outRmsDb: Double? = null
        var outPeakDb: Double? = null
        var rendered: Pcm? = null
        var cacheHit: Boolean? = null
        var renderMs: Long? = null
        // The engine really started to synthesize this prompt at this time (SystemClock.elapsedRealtime), 0 = not yet
        // (it waits for the engine or behind another synthesis) or never (cache hit). [PromptDeadline] counts from here
        var synthStartedMs = 0L
        // The render failed once and was asked for again
        var renderRetried = false
        // The voice the render was asked for (null: the language decides, the engine has no voice list), for the log
        var voiceName: String? = null
        // Ms the engine had not rendered anything when the prompt was handed over (null: never in this process)
        var engineIdleMs: Long? = null
        // The first failed render was asked for again on a fresh engine instance
        var freshEngineRetry = false
        // SystemClock.elapsedRealtime() marks for the diagnostics: speak() called, render done
        var dueAtMs = 0L
        var readyAtMs = 0L
        // The open wait of a cold navigation stream before the prompt started: ms and its name
        var readyWaitMs: Long? = null
        var readyResult: String? = null
        // How long the output had been without sound when the prompt started, null = never had any
        var silentMs: Long? = null
        // The start rule of the burst for this prompt, and what the navigation stream made of it (lead-in, pad)
        var begin: PromptStartRule.Start? = null
        val out: PromptOutputMode = PromptOutputMode.NAV
        // The navigation stream did not start at once and is tried a second time (why), null = it started
        var navRetry: String? = null
        var started: PromptStartRule.Start? = null
        // Played on a cold navigation stream ([NavStreamStart.isCold]): open wait and longer lead-in
        var navCold = false
        var navIdle = false
        // The raw cold decision (before the "no cold start next to the own music" test)
        var navColdRaw = false
        // 17a diagnostics: ms the main thread took to start the output, ms the delayed cold start came late, started after a cut
        var startCallMs: Long? = null
        var startLateMs: Long? = null
        var afterCut = false
    }

    private val appContext = context.applicationContext
    private val audioManager = appContext.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private val mainHandler = Handler(Looper.getMainLooper())

    private var selection = VoiceSelection()

    private var tts: TextToSpeech? = null
    private var engineStarted: String? = null
    // Counts the engine starts: the init report of an engine that was replaced meanwhile is ignored
    private var engineGeneration = 0
    private var ready = false
    private var starting = false
    private var released = false
    // The last start failed and the next one is not due yet: prompts are dropped meanwhile
    private var failed = false
    private val retry = EngineRetry()
    private val retryStart = Runnable {
        failed = false
        ensureStarted()
    }
    private var initTimeout: Runnable? = null
    private val readyCallbacks = ArrayList<() -> Unit>()
    private var appliedLanguage: NavLanguage? = null

    // The voices of the engine (refreshed now and then: voices get installed while the app runs)
    private var voices: Map<String, Voice> = emptyMap()
    private var voiceInfos: List<VoiceInfo> = emptyList()
    private var voicesReadMs = 0L
    // The engine's own default voice, read with the voice list (TextToSpeech.getDefaultVoice reads the whole list again)
    private var engineDefaultVoice: String? = null
    // A voice list read runs on [voiceReader] (the list is a large parcel: 0.4-1 s on the box): its result is used
    private var voicesReading = false
    private val voiceCache = VoiceResolveCache()
    private val voiceApplier = VoiceApplier()
    private val voiceReader = Executors.newSingleThreadExecutor { r -> Thread(r, "VoiceList").apply { isDaemon = true } }
    private val reportedMissing = HashSet<String>()

    private val queue = PromptQueue<Job>()
    private var nextId = 0L
    // Prompts that wait for the engine before they can be rendered, and the prefetches asked for meanwhile (the
    // navigation and the EV trip both ask: the last few are kept, not only the last one)
    private val waitingForEngine = ArrayList<Long>()
    private val pendingPrepare = ArrayList<Pair<List<String>, NavLanguage>>()
    // The warm-up asked for before the engine was ready, and the warm-up phrases already rendered by this process
    private var pendingWarmUp: NavLanguage? = null
    private val warmedKeys = HashSet<String>()
    // Engine warm-keeping during a trip ([TtsWarmRule]): when the engine last finished a render (0 = never), the language
    // of the last request, the times of the warm renders of the last hour and the periodic check
    private var lastEngineRenderMs = 0L
    private var warmLanguage: NavLanguage? = null
    private val warmTimes = ArrayList<Long>()
    private var warmTick: Runnable? = null

    // The burst is open from the first prompt that starts until the queue is empty
    private var burstOpen = false
    private var plan: AnnouncementPlan? = null
    private var focusRequest: AudioFocusRequest? = null
    private var focusHeld = false
    private var focusGranted: Boolean? = null
    // The focus setting (default: the plan decides, no focus request next to the own music) and what it did for this burst
    @Volatile
    private var focusMode = FocusMode.DEFAULT
    private var burstFocusRequested = false
    // Rendered prompts: text -> seconds, so the prompter plans with the real length (rule 10)
    private val knownSeconds = java.util.concurrent.ConcurrentHashMap<String, Double>()
    // The experimental inaudible stream on the guidance usage during a trip (setting, off by default)
    private var guidanceKeepAliveEnabled = false
    private var guidanceTrips = HashSet<String>()
    @Volatile
    private var testFlags = AudioTestFlags()
    private val guidanceKeepAlive = GuidanceKeepAlive(onEvent = { diagLog.event(it) }, levelDb = { testFlags.keepAliveLevelDb })
    // The parked test (gaps between prompts): index of the next prompt, -1 = not running
    private var parkedIndex = -1
    private var parkedRunnable: Runnable? = null
    // The box media volume as last seen, for the change events
    private var lastBoxVolume = -1
    private var volumeReceiver: android.content.BroadcastReceiver? = null
    // Players and the other-music decision when the burst opened, for the diagnostics line
    private var burstPlayers: String? = null
    private var burstOtherMusic: String? = null

    // What plays: the prompt on the navigation stream (also while it waits for a cold stream to open)
    private var playingId = -1L
    private var watchdog: Runnable? = null
    // The burst is open, nothing plays and the next prompt is still rendered: the check that closes the burst
    private var burstWait: Runnable? = null
    // A prompt waits for the cold navigation stream to open: the start that follows, cancelled when it is cut
    private var pendingStart: Runnable? = null

    private val diagLog = AnnounceDiagLog.get(appContext)
    // What Android said about music and players just before the keep-alive started (it is truthful only then): the
    // baseline of [OtherMusic]
    private var baselineMusicActive: Boolean? = null
    private var baselineMedia: Int? = null
    private val keeper = AudioPathKeeper(
        onEvent = { diagLog.event(it) },
        beforeStart = {
            baselineMusicActive = isMusicActiveNow()
            baselineMedia = playerCount()?.media
        },
    )
    // The prompt before the next one in this burst was cut (it did not end by itself)
    private var cutPending = false
    // End of the last own prompt (elapsedRealtime), 0 = none yet in this process
    private var lastSoundEndMs = 0L
    // When the last prompt on the navigation stream ended (0 = none yet)
    private var lastNavEndMs = 0L
    // From when the mixed prompt that plays now is sound of the output: its start with a wake pre-roll, else its first
    // word (after the silent lead-in and pad); 0 = nothing plays
    private var soundFromMs = 0L
    private var soundStartedMs = 0L
    private var soundRate = 0

    @Volatile
    private var volumePercent = 100
    private var voiceGainDb = VoiceGain.DEFAULT_DB

    private val worker = Executors.newSingleThreadExecutor { r ->
        Thread({
            Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND)
            r.run()
        }, "VoiceRender")
    }
    private val renderer = PromptRenderer(
        File(appContext.cacheDir, "voice-prompts"), mainHandler, worker,
        onSynth = { lastEngineRenderMs = SystemClock.elapsedRealtime() },
        onHung = { inARow ->
            // The renderer already flushed the item that timed out. An engine that hangs again right after that is
            // started anew: nothing else gets it going, and every prompt would be dropped until the app restarts
            if (inARow >= HUNG_RENDERS_BEFORE_RESTART && !released && tts != null) {
                diagLog.event("speech engine restart: $inARow renders in a row timed out")
                restartEngine("$inARow renders in a row timed out")
            }
        },
    ) { engine, request ->
        configureEngine(engine, request.language, request.voiceName)
    }
    // Plays the rendered prompts: an AudioTrack on the navigation guidance usage, the only output there is
    private val promptOutput = PromptPlayer(
        create = { AudioTrackPromptSink(useEnhancer = !testFlags.enhancerInSamples) },
        post = { mainHandler.post(it) },
        postDelayed = { ms, action -> mainHandler.postDelayed(action, ms) },
        log = {
            Log.w(TAG, it)
            diagLog.event("nav-stream: $it")
        },
    )

    // The engine only renders ("render-" utterances); it never speaks a prompt itself
    private val progress = object : UtteranceProgressListener() {
        override fun onStart(utteranceId: String?) {}
        override fun onDone(utteranceId: String?) = ended(utteranceId, true, false)
        @Deprecated("Deprecated in Java")
        override fun onError(utteranceId: String?) = ended(utteranceId, false, false)
        override fun onError(utteranceId: String?, errorCode: Int) = ended(utteranceId, false, false)
        override fun onStop(utteranceId: String?, interrupted: Boolean) = ended(utteranceId, false, true)
    }

    // Engine callbacks come on another thread
    private fun ended(id: String?, success: Boolean, interrupted: Boolean) {
        if (id != null && id.startsWith("render-")) renderer.onSynthEnd(id, success, interrupted)
    }

    private fun onMain(action: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) action() else mainHandler.post(action)
    }

    // ---- Settings ----

    override fun setVolume(percent: Int) = onMain {
        volumePercent = VoiceVolume.clamp(percent)
        promptOutput.setVolume(volumePercent / 100f)
    }

    override fun setVoiceGainDb(db: Double) = onMain { voiceGainDb = VoiceGain.clamp(db) }

    override fun setVoiceSelection(selection: VoiceSelection) = onMain {
        val old = this.selection
        this.selection = selection
        if (old.engine.orEmpty() != selection.engine.orEmpty() && (tts != null || starting || failed)) restartEngine("the engine setting changed")
    }

    override fun setTripActive(source: String, active: Boolean) = onMain {
        keeper.setTripActive(source, active)
        if (active) guidanceTrips.add(source) else guidanceTrips.remove(source)
        applyGuidanceKeepAlive()
        applyWarmKeeping()
    }

    // ---- Engine warm-keeping ([TtsWarmRule]) ----

    private fun engineIdleNow(): Long? = if (lastEngineRenderMs == 0L) null else SystemClock.elapsedRealtime() - lastEngineRenderMs

    private fun engineState(): String = when {
        released -> "released"
        failed -> "failed"
        ready -> "ready"
        starting -> "starting"
        else -> "none"
    }

    // The periodic check runs while a trip (navigation or EV) is active and stops with it
    private fun applyWarmKeeping() {
        if (released || guidanceTrips.isEmpty()) {
            warmTick?.let { mainHandler.removeCallbacks(it) }
            warmTick = null
            return
        }
        if (warmTick != null) return
        scheduleWarmTick()
    }

    private fun scheduleWarmTick() {
        val r = Runnable {
            warmTick = null
            if (released || guidanceTrips.isEmpty()) return@Runnable
            checkWarm()
            scheduleWarmTick()
        }
        warmTick = r
        mainHandler.postDelayed(r, TtsWarmRule.CHECK_INTERVAL_MS)
    }

    private fun checkWarm() {
        val language = warmLanguage ?: return
        val now = SystemClock.elapsedRealtime()
        warmTimes.removeAll { now - it > TtsWarmRule.HOUR_MS }
        val idle = engineIdleNow()
        val dueIn = PromptWindow.secondsUntilNext(System.currentTimeMillis())
        // Busy: a prompt is open, or the renderer has work (a prefetch or the like): the engine is not idle then
        if (!TtsWarmRule.shouldWarm(true, isBusy() || renderer.hasWork(), ready, idle, warmTimes.size, dueIn)) return
        warmTimes.add(now)
        val request = requestOf(WarmUpPhrase.text(language), language, null)
        renderer.request(request, urgent = false, fresh = true) { r ->
            diagLog.event(
                if (r.pcm != null) com.smsoft.carnavigationhelper.diag.AnnounceDiag.warmLine(r.renderMs, idle)
                else "warm render FAILED (${r.error}) after ${r.renderMs}ms gap=${idle ?: "-"}ms",
            )
        }
    }

    override fun setGuidanceKeepAlive(enabled: Boolean) = onMain {
        guidanceKeepAliveEnabled = enabled
        applyGuidanceKeepAlive()
    }

    private fun applyGuidanceKeepAlive() {
        if (released) return
        if (GuidanceKeepAliveRule.shouldRun(guidanceKeepAliveEnabled, guidanceTrips.isNotEmpty())) guidanceKeepAlive.start()
        else guidanceKeepAlive.stop()
    }

    override fun setFocusMode(mode: FocusMode) = onMain { focusMode = mode }

    override fun setAudioTestFlags(flags: AudioTestFlags) = onMain {
        if (flags != testFlags) diagLog.event("audio test switches: ${flags.text()}")
        val levelChanged = flags.keepAliveLoud != testFlags.keepAliveLoud
        testFlags = flags
        // The keep-alive level is read when it starts: a running one is started again
        if (levelChanged && guidanceKeepAlive.isRunning) {
            guidanceKeepAlive.stop()
            applyGuidanceKeepAlive()
        }
    }

    // Parked test: the test prompt again and again, each time after the next gap since the end of the previous prompt
    override fun startParkedTest(text: String, language: NavLanguage) = onMain {
        stopParkedTestNow()
        parkedIndex = 0
        diagLog.event("parked test start: gaps ${PARKED_GAPS_S.joinToString("/")} s ${testFlags.text()} ownMusic=${OwnMusic.playing.value}")
        parkedStep(text, language, endBefore = lastSoundEndMs, spokenAtMs = 0L)
    }

    override fun stopParkedTest() = onMain { stopParkedTestNow() }

    private fun stopParkedTestNow() {
        parkedRunnable?.let { mainHandler.removeCallbacks(it) }
        parkedRunnable = null
        if (parkedIndex >= 0) diagLog.event("parked test stop")
        parkedIndex = -1
    }

    // One check per second: the next prompt is spoken once the previous one ended and the gap has passed
    private fun parkedStep(text: String, language: NavLanguage, endBefore: Long, spokenAtMs: Long) {
        if (released || parkedIndex < 0) return
        var end = endBefore
        var spoken = spokenAtMs
        val now = SystemClock.elapsedRealtime()
        val waitingForEnd = spoken != 0L && lastSoundEndMs == end && now - spoken < PARKED_END_WAIT_MS
        if (!waitingForEnd && !isBusy()) {
            if (spoken != 0L && lastSoundEndMs == end) {
                diagLog.event("parked test: the prompt did not play, stopped")
                parkedIndex = -1
                return
            }
            if (parkedIndex > PARKED_GAPS_S.size) {
                diagLog.event("parked test done")
                parkedIndex = -1
                return
            }
            // Prompt 1 is the baseline right away; prompt k+1 comes PARKED_GAPS_S[k-1] seconds after the end of the one before
            val gapMs = if (parkedIndex == 0) 0L else PARKED_GAPS_S[parkedIndex - 1] * 1000L
            val since = msSinceSpeechEnd()
            if (parkedIndex == 0 || (since != null && since >= gapMs)) {
                diagLog.event("parked test: prompt ${parkedIndex + 1}/${PARKED_GAPS_S.size + 1} gap=${gapMs / 1000}s since=${since ?: "-"}ms")
                end = lastSoundEndMs
                spoken = now
                parkedIndex++
                speak(text, language)
            }
        }
        val r = Runnable { parkedStep(text, language, end, spoken) }
        parkedRunnable = r
        mainHandler.postDelayed(r, 1000L)
    }

    override fun isBusy(): Boolean = !queue.isEmpty

    override fun msSinceSpeechEnd(): Long? = if (lastSoundEndMs == 0L) null else SystemClock.elapsedRealtime() - lastSoundEndMs

    override fun knownSpeechSeconds(text: String): Double? = knownSeconds[PromptCacheKey.normalizeText(text)]

    override fun predictedRenderSeconds(text: String): Double =
        if (knownSeconds.containsKey(PromptCacheKey.normalizeText(text))) 0.0
        else RenderEstimate.seconds(text.trim().length, TtsWarmRule.isIdle(engineIdleNow()))

    override fun note(text: String) { diagLog.event(text) }

    // "That one was quiet": the owner taps a button while driving; the event is placed in the log next to the prompt lines
    override fun markQuiet() {
        diagLog.event("MARK quiet: the last prompt was too quiet (boxVol=${boxVolumeText() ?: "-"} focusMode=${focusMode.key} sincePrompt=${msSinceSpeechEnd() ?: "-"}ms ownMusic=${OwnMusic.playing.value})")
    }

    private fun boxVolumeText(): String? = try {
        "${audioManager.getStreamVolume(AudioManager.STREAM_MUSIC)}/${audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC)}"
    } catch (_: Exception) {
        null
    }

    // The box media volume changes are events of the log: a prompt that rides on a volume that moves around it is quiet
    private fun registerVolumeReceiver() {
        if (volumeReceiver != null || released) return
        lastBoxVolume = try { audioManager.getStreamVolume(AudioManager.STREAM_MUSIC) } catch (_: Exception) { -1 }
        val r = object : android.content.BroadcastReceiver() {
            override fun onReceive(c: Context?, i: Intent?) {
                if (i?.getIntExtra("android.media.EXTRA_VOLUME_STREAM_TYPE", -1) != AudioManager.STREAM_MUSIC) return
                val now = i.getIntExtra("android.media.EXTRA_VOLUME_STREAM_VALUE", -1)
                diagLog.event("box media volume changed ${if (lastBoxVolume >= 0) lastBoxVolume else "?"}->$now of ${try { audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC) } catch (_: Exception) { -1 }} ownPrompt=${OwnAnnouncement.active.value} ownMusic=${OwnMusic.playing.value}")
                lastBoxVolume = now
            }
        }
        try {
            val filter = android.content.IntentFilter("android.media.VOLUME_CHANGED_ACTION")
            if (android.os.Build.VERSION.SDK_INT >= 33) appContext.registerReceiver(r, filter, Context.RECEIVER_NOT_EXPORTED)
            else appContext.registerReceiver(r, filter)
            volumeReceiver = r
        } catch (_: Exception) {
        }
    }

    override fun setKeepPathAwake(enabled: Boolean) = onMain { keeper.setEnabled(enabled) }

    // Read by the navigation loop on its own thread: only synchronized and volatile state is touched
    override fun extraStartDelaySeconds(): Double =
        NavStreamStart.extraStartDelayMs(
            OwnMusic.playing.value,
            !burstOpen && testFlags.effectiveCold(NavStreamStart.isCold(sinceLastNavMs()), OwnMusic.playing.value),
            !burstOpen && NavStreamStart.isIdle(sinceLastNavMs()),
            // Next to the own music the plan requests no focus (only the focus mode "always" does)
            focusRequested = !OwnMusic.playing.value || focusMode.requests(false),
        ) / 1000.0

    // ---- Engine ----

    private fun ensureStarted() {
        if (tts != null || starting || released || failed) return
        registerVolumeReceiver()
        starting = true
        val pkg = selection.engine?.takeIf { it.isNotBlank() }
        engineStarted = pkg
        val generation = ++engineGeneration
        val listener = TextToSpeech.OnInitListener { status -> mainHandler.post { if (generation == engineGeneration) onInit(status) } }
        tts = if (pkg == null) TextToSpeech(appContext, listener) else TextToSpeech(appContext, listener, pkg)
        // An engine that never answers counts as failed too
        val timeout = Runnable { if (starting && generation == engineGeneration) onInit(TextToSpeech.ERROR) }
        initTimeout = timeout
        mainHandler.postDelayed(timeout, retry.initTimeoutMs)
    }

    private fun shutDownEngine() {
        // A late answer of this engine is ignored
        engineGeneration++
        try {
            tts?.stop()
            tts?.shutdown()
        } catch (_: Exception) {
        }
        tts = null
    }

    // Shuts the engine down and starts it (or the newly chosen one) again
    private fun restartEngine(why: String) {
        Log.w(TAG, "speech engine ${selection.engine ?: "system default"} is started anew: $why")
        renderer.engine = null
        lastEngineRenderMs = 0L
        shutDownEngine()
        initTimeout?.let { mainHandler.removeCallbacks(it) }
        mainHandler.removeCallbacks(retryStart)
        retry.reset()
        failed = false
        ready = false
        starting = false
        appliedLanguage = null
        voiceApplier.clear()
        voicesReadMs = 0L
        // The render that ran on the old engine is asked again from the new one (renderer.engine = null above); the
        // prompts handed over until the new engine is ready wait for it (waitingForEngine)
        ensureStarted()
    }

    private fun onInit(status: Int) {
        starting = false
        initTimeout?.let { mainHandler.removeCallbacks(it) }
        initTimeout = null
        val engine = tts
        if (released || engine == null) return
        if (status == TextToSpeech.SUCCESS) {
            engine.setOnUtteranceProgressListener(progress)
            // The voice list is read off the main thread first; the engine counts as ready once it is there, so the
            // first prompts pick their voice from the full list as before (they wait in waitingForEngine meanwhile)
            val generation = engineGeneration
            readVoicesAsync(engine) {
                if (generation == engineGeneration && tts === engine && !released) engineReady(engine)
            }
            return
        } else if (engineStarted != null) {
            // The chosen engine is gone (uninstalled): the system default speaks instead
            Log.w(TAG, "speech engine $engineStarted did not start, using the system default")
            shutDownEngine()
            selection = selection.copy(engine = null)
            ensureStarted()
            return
        } else {
            failed = true
            shutDownEngine()
            val pause = retry.failed()
            Log.w(TAG, "speech engine did not start: no prompt can be spoken, next try in ${pause}ms")
            mainHandler.postDelayed(retryStart, pause)
            waitingForEngine.clear()
            queue.clear()
            endBurst()
        }
        pump()
        val callbacks = ArrayList(readyCallbacks)
        readyCallbacks.clear()
        callbacks.forEach { it() }
    }

    private fun engineReady(engine: TextToSpeech) {
        ready = true
        renderer.engine = engine
        // The warm-up goes first: it is the render that loads the voice
        pendingWarmUp?.let { warmUp(it) }
        pendingWarmUp = null

        val waiting = ArrayList(waitingForEngine)
        waitingForEngine.clear()
        val now = SystemClock.elapsedRealtime()
        waiting.forEach { id ->
            val entry = queue.find(id) ?: return@forEach
            if (retry.stillUseful(now - entry.item.dueAtMs)) render(entry) else queue.finish(id)
        }
        retry.reset()
        val prepares = ArrayList(pendingPrepare)
        pendingPrepare.clear()
        prepares.forEach { (texts, language) -> prepare(texts, language) }
        pump()
        val callbacks = ArrayList(readyCallbacks)
        readyCallbacks.clear()
        callbacks.forEach { it() }
    }

    /** Runs [action] on the main thread when the engine is ready (or has failed to start: then [isVoiceAvailable] is false). */
    fun whenReady(action: () -> Unit) {
        if (released) return
        ensureStarted()
        if (ready || failed) action() else readyCallbacks.add(action)
    }

    // The voice list (and the engine's default voice) is refreshed now and then: voices get installed while the app
    // runs. The prompts meanwhile use the list read before; a newly installed voice speaks from the next prompt on
    private fun refreshVoicesIfDue() {
        val engine = tts ?: return
        if (!ready || voicesReading) return
        if (SystemClock.elapsedRealtime() - voicesReadMs < VOICES_REFRESH_MS) return
        readVoicesAsync(engine, null)
    }

    // Reads the voice list of [engine] on [voiceReader] and applies it on the main thread, then [then]. A result of an
    // engine that was replaced meanwhile is dropped (and [then] not run)
    private fun readVoicesAsync(engine: TextToSpeech, then: (() -> Unit)?) {
        voicesReading = true
        voicesReadMs = SystemClock.elapsedRealtime()
        val generation = engineGeneration
        val task = Runnable {
            val list = try {
                engine.voices?.toList().orEmpty()
            } catch (e: Exception) {
                emptyList()
            }
            val infos = list.map(::infoOf)
            val default = try {
                engine.defaultVoice?.name
            } catch (_: Exception) {
                null
            }
            mainHandler.post {
                if (generation != engineGeneration || tts !== engine || released) {
                    if (generation == engineGeneration) voicesReading = false
                    return@post
                }
                voicesReading = false
                voices = list.associateBy { it.name }
                voiceInfos = infos
                engineDefaultVoice = default
                voiceCache.setVoices(infos)
                then?.invoke()
            }
        }
        try {
            voiceReader.execute(task)
        } catch (_: java.util.concurrent.RejectedExecutionException) {
            voicesReading = false
        }
    }

    private fun networkUp(): Boolean = try {
        val cm = appContext.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        cm.getNetworkCapabilities(cm.activeNetwork)?.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) == true
    } catch (_: Exception) {
        false
    }

    // The voice that speaks [language]: the stored (or previewed) one when it still exists, else the best one
    private fun resolveVoice(language: NavLanguage, override: String?): String? {
        refreshVoicesIfDue()
        if (voiceInfos.isEmpty()) return null
        val stored = override ?: selection.voiceFor(language)
        // Same ranking as VoiceRanking.resolve over the list, computed once per list, choice, language, network state
        // and engine default (the default voice comes with the list read instead of a getVoices call per prompt)
        val r = voiceCache.resolve(stored?.takeIf { it.isNotBlank() }, language, networkUp(), engineDefaultVoice)
        if (r.storedMissing && reportedMissing.add("$language/$stored")) {
            Log.w(TAG, "stored voice '$stored' for $language no longer exists: automatic (${r.voice?.name}) speaks")
        }
        return r.voice?.name
    }

    // Puts voice (or at least the language) on the engine. False when the language cannot be spoken
    private fun configureEngine(engine: TextToSpeech, language: NavLanguage, voiceName: String?): Boolean {
        val voice = voiceName?.let { voices[it] }
        // setVoice (a binder call that loads the voice in the speech service) only when the voice or the engine changed
        val voiceSet = voice != null && voiceApplier.apply(engine, voice.name) { engine.setVoice(voice) == TextToSpeech.SUCCESS }
        if (voiceSet) {
            appliedLanguage = null
        } else if (appliedLanguage != language) {
            // setLanguage replaces the voice on the engine
            voiceApplier.clear()
            // No voice list or the voice is refused: the language decides; the other supported one when it is missing
            val picked = SpeakerLanguage.pick(language) { l ->
                try {
                    usable(engine.setLanguage(locale(l)))
                } catch (_: Exception) {
                    false
                }
            } ?: return false
            if (picked != language) Log.w(TAG, "Voice for $language missing, using $picked")
            appliedLanguage = language
        }
        return true
    }

    private fun locale(language: NavLanguage): Locale = when (language) {
        NavLanguage.GERMAN -> Locale.GERMANY
        NavLanguage.ENGLISH -> Locale.US
    }

    private fun usable(result: Int) = result >= TextToSpeech.LANG_AVAILABLE

    // ---- Prompts ----

    override fun speak(text: String, language: NavLanguage) = speak(text, language, PromptPriority.ROUTINE)

    override fun speak(text: String, language: NavLanguage, priority: PromptPriority) = speak(text, language, priority, null, null)

    override fun speak(text: String, language: NavLanguage, priority: PromptPriority, key: String?, validForMs: Long?) = onMain {
        warmLanguage = language
        if (!released && text.isNotBlank() && volumePercent > 0) enqueue(Job(text, language, priority, null, key, validForMs))
    }

    // The ding is a job like a sentence, but its samples are made here: no speech engine is needed for it
    override fun playDing(priority: PromptPriority, key: String?) = onMain {
        if (!released && volumePercent > 0) enqueue(Job(Earcon.TEXT, NavLanguage.ENGLISH, priority, null, key, 6_000L))
    }

    override fun preview(text: String, language: NavLanguage, voiceName: String?) = onMain {
        if (released) return@onMain
        stop()
        enqueue(Job(text, language, PromptPriority.ROUTINE, voiceName.orEmpty()))
    }

    override fun prepare(texts: List<String>, language: NavLanguage) = onMain {
        if (released) return@onMain
        warmLanguage = language
        ensureStarted()
        if (!ready) {
            pendingPrepare.add(texts to language)
            while (pendingPrepare.size > MAX_PENDING_PREPARES) pendingPrepare.removeAt(0)
            return@onMain
        }
        // Voice and engine are the same for all of them: asked once (each ask is several calls into the speech service and the
        // connectivity service, on the main thread; a prefetch has a dozen texts and comes again whenever the speed moves them)
        val voice = resolveVoice(language, null)
        val engineName = engineNameNow()
        texts.filter { it.isNotBlank() }.distinct().forEach { text ->
            renderer.request(requestFor(text, language, voice, engineName), urgent = false) { r -> r.pcm?.let { knownSeconds[PromptCacheKey.normalizeText(text)] = it.durationMs / 1000.0 } }
        }
    }

    override fun warmUp(language: NavLanguage) = onMain {
        if (released) return@onMain
        warmLanguage = language
        ensureStarted()
        if (!ready) {
            pendingWarmUp = language
            return@onMain
        }
        val request = requestOf(WarmUpPhrase.text(language), language, null)
        // Once per engine, voice and language of this process; always synthesized (a cached file would warm nothing)
        if (warmedKeys.add(request.key)) renderer.request(request, urgent = false, fresh = true)
    }

    private fun requestOf(text: String, language: NavLanguage, override: String?): PromptRenderer.Request =
        requestFor(text, language, resolveVoice(language, override), engineNameNow())

    private fun engineNameNow(): String? = selection.engine?.takeIf { it.isNotBlank() } ?: try {
        tts?.defaultEngine
    } catch (_: Exception) {
        null
    }

    private fun requestFor(text: String, language: NavLanguage, voice: String?, engineName: String?): PromptRenderer.Request {
        val key = PromptCacheKey.of(engineName, voice, language, text)
        return PromptRenderer.Request(key, PromptCacheKey.normalizeText(text), language, voice)
    }

    private fun enqueue(job: Job) {
        job.dueAtMs = SystemClock.elapsedRealtime()
        job.engineIdleMs = engineIdleNow()
        ensureStarted()
        val id = ++nextId
        val dropped = queue.add(id, job, job.priority, ready = false, key = job.key)
        // A more urgent prompt: what is spoken or waiting is cut, the burst (focus, lowered music) stays
        dropped.forEach {
            if (it.id == playingId) {
                cutPending = true
                stopPlayback()
            }
        }
        render(queue.find(id) ?: return)
        // The check for a prompt that is out of date before its render is there (pump looks at the head of the queue)
        mainHandler.postDelayed({ pump() }, PromptDeadline.staleCapMs(job.priority) + 1L)
        // The check for a rendered prompt that waits behind another one past its time (see LatePrompt)
        job.validForMs?.let { mainHandler.postDelayed({ pump() }, it + 1L) }
        pump()
    }

    private fun render(entry: PromptQueue.Entry<Job>) {
        if (entry.item.text == Earcon.TEXT) {
            val job = entry.item
            job.rendered = Earcon.ding()
            job.cacheHit = true
            job.renderMs = 0L
            job.readyAtMs = SystemClock.elapsedRealtime()
            queue.rendered(entry.id, true)
            pump()
            return
        }
        if (failed) {
            queue.rendered(entry.id, false)
            return
        }
        if (!ready) {
            waitingForEngine.add(entry.id)
            return
        }
        val job = entry.item
        val request = requestOf(job.text, job.language, job.voiceOverride)
        job.voiceName = request.voiceName
        renderer.request(
            request,
            urgent = true,
            onSynthStart = { startedMs ->
                // The deadline of the prompt runs from the moment the engine really starts on it (the first time): the
                // wait behind a prefetch, the warm-up or the engine start is not the prompt's fault. The check runs
                // when the cap is over (pump looks at the head of the queue)
                if (job.synthStartedMs == 0L) {
                    job.synthStartedMs = startedMs
                    mainHandler.postDelayed({ pump() }, PromptDeadline.remainingMs(SystemClock.elapsedRealtime() - startedMs) + 1L)
                }
            },
        ) { result ->
            val open = queue.find(entry.id)
            if (result.pcm == null && !job.renderRetried && !released && result.error != "cancelled" && open != null && open.state == PromptQueue.State.RENDERING) {
                // A failed render (engine error, timeout) is asked for once more instead of handing the prompt to the
                // raw system voice; the cap of the prompt keeps running from its first synthesis start
                job.renderRetried = true
                // A cold engine (idle before this prompt) that hung or refused is started anew for the retry: the same
                // instance will not do better a second time. The prompt waits for the new engine (waitingForEngine)
                val fresh = TtsWarmRule.retryOnFreshEngine(result.error, job.engineIdleMs) && !starting
                job.freshEngineRetry = fresh
                Log.w(TAG, "render failed (${result.error}): asking for it once more" + (if (fresh) " on a fresh engine" else ""))
                diagLog.event("render failed (${result.error}): retry${if (fresh) " on fresh engine" else ""} engine=${engineState()} engineIdle=${job.engineIdleMs ?: "-"}ms")
                if (fresh) restartEngine("first render after idle failed (${result.error})")
                render(entry)
            } else {
                job.rendered = result.pcm
                result.pcm?.let { knownSeconds[PromptCacheKey.normalizeText(job.text)] = it.durationMs / 1000.0 }
                job.cacheHit = result.cacheHit
                job.renderMs = result.renderMs
                job.readyAtMs = SystemClock.elapsedRealtime()
                queue.rendered(entry.id, result.pcm != null)
                pump()
            }
        }
    }

    // Starts the first prompt when nothing plays and it is ready; ends the burst when nothing is left
    private fun pump() {
        if (released || queue.playing != null) return
        dropUnrenderable()
        val entry = queue.startable()
        if (entry == null) {
            if (queue.isEmpty) endBurst() else holdBurstBriefly()
            return
        }
        start(entry)
    }

    // The head is still rendered and nothing plays: the open burst (guidance focus, lowered own music) is not held in
    // silence for the whole wait. It is closed after a moment; start() opens a new one for the prompt
    private fun holdBurstBriefly() {
        if (!burstOpen || burstWait != null) return
        val r = Runnable {
            burstWait = null
            if (!released && burstOpen && queue.playing == null && !queue.isEmpty && queue.startable() == null) {
                Log.i(TAG, "the next prompt is still rendered: the burst is closed meanwhile")
                endBurst()
            }
        }
        burstWait = r
        mainHandler.postDelayed(r, PromptDeadline.BURST_WAIT_MS)
    }

    private fun cancelBurstWait() {
        burstWait?.let { mainHandler.removeCallbacks(it) }
        burstWait = null
    }

    // The prompts at the head that cannot be played are dropped: one whose render failed (twice), one whose render
    // is still not there [PromptDeadline.HARD_CAP_MS] after its synthesis started, and one that is out of date (still
    // no render [PromptDeadline.staleCapMs] after it was handed over, whatever it waited for: the engine start, another
    // synthesis or its own). A rendered prompt is never out of date here. They are NOT spoken by the engine
    // itself: the raw system voice has another loudness and sound, and its start used to cut the render in progress.
    // A prompt whose render is merely slow waits here (nothing else plays meanwhile); its render goes on for the cache
    private fun dropUnrenderable() {
        while (true) {
            val head = queue.head ?: return
            val job = head.item
            val reason = when {
                head.state == PromptQueue.State.FAILED -> PromptDeadline.REASON_FAILED
                head.state == PromptQueue.State.READY && job.rendered == null -> PromptDeadline.REASON_FAILED
                head.state == PromptQueue.State.RENDERING && job.synthStartedMs != 0L &&
                    PromptDeadline.expired(SystemClock.elapsedRealtime() - job.synthStartedMs) -> PromptDeadline.REASON
                head.state == PromptQueue.State.RENDERING &&
                    PromptDeadline.stale(job.priority, SystemClock.elapsedRealtime() - job.dueAtMs) -> PromptDeadline.REASON_STALE
                // A rendered prompt that waited behind another one past its time would be wrong now (distance, turn passed)
                head.state == PromptQueue.State.READY &&
                    LatePrompt.isLate(job.validForMs, SystemClock.elapsedRealtime() - job.dueAtMs, if (job.readyAtMs != 0L) job.readyAtMs - job.dueAtMs else 0L) -> LatePrompt.REASON
                else -> return
            }
            drop(head, reason)
        }
    }

    private fun drop(entry: PromptQueue.Entry<Job>, reason: String) {
        val job = entry.item
        val now = SystemClock.elapsedRealtime()
        val waited = now - job.dueAtMs
        val synth = if (job.synthStartedMs != 0L) "${now - job.synthStartedMs}ms" else "not started"
        val renderWait = if (job.readyAtMs != 0L) job.readyAtMs - job.dueAtMs else 0L
        val engineInfo = "engine=${engineState()} engineGen=$engineGeneration engineIdle=${job.engineIdleMs ?: "-"}ms engineIdleNow=${engineIdleNow() ?: "-"}ms renderRetried=${job.renderRetried} freshEngineRetry=${job.freshEngineRetry} warms1h=${warmTimes.size}"
        Log.w(TAG, "prompt DROPPED reason=$reason waited=${waited}ms synth=$synth prio=${job.priority} voice=${job.voiceName ?: "language-default"} $engineInfo: not spoken (no raw system voice) \"${job.text.take(60)}\"")
        // Kind, length and a salted hash only: the spoken words never reach the diagnostics file
        val (kind, length, hash) = diagLog.describe(job.text)
        diagLog.event("prompt dropped reason=$reason waited=${waited}ms renderWait=${renderWait}ms validFor=${job.validForMs ?: "-"}ms synth=$synth prio=${job.priority} kind=$kind len=$length hash=$hash $engineInfo")
        queue.finish(entry.id)
    }

    private fun start(entry: PromptQueue.Entry<Job>) {
        val job = entry.item
        if (job.rendered == null) {
            // Not reached (pump drops these first); a prompt without samples must never block the queue
            drop(entry, PromptDeadline.REASON_FAILED)
            pump()
            return
        }
        cancelBurstWait()
        // 11b: a prompt that waited longer than its validity only because its own render was slow is still spoken: say so in the log
        job.validForMs?.let { v ->
            val waited = SystemClock.elapsedRealtime() - job.dueAtMs
            if (waited >= v) {
                val (kind, length, _) = diagLog.describe(job.text)
                diagLog.event("prompt kept after slow render: waited=${waited}ms validFor=${v}ms renderWait=${if (job.readyAtMs != 0L) job.readyAtMs - job.dueAtMs else 0L}ms prio=${job.priority} kind=$kind len=$length engineIdle=${job.engineIdleMs ?: "-"}ms")
            }
        }
        val first = !burstOpen
        // Navigation stream silent for a while (or never used): the head unit has to open and settle its channel first
        job.navColdRaw = NavStreamStart.isCold(sinceLastNavMs())
        job.navCold = testFlags.effectiveCold(job.navColdRaw, OwnMusic.playing.value)
        job.navIdle = NavStreamStart.isIdle(sinceLastNavMs())
        if (first && !openBurst()) return
        // Decided per prompt, not per burst: a prompt that replaces a cut one may meet a path that only just started
        val begin = PromptStartRule.decide(
            plan = plan ?: AnnouncementPlan(AnnouncementRoute.MIX_ALONE, false, 0, 0),
            firstOfBurst = first,
            ownMusic = OwnMusic.playing.value,
            systemVoice = false,
            keeperRunningMs = keeper.runningMs(),
            msSinceOwnSoundEnded = if (lastSoundEndMs == 0L) null else SystemClock.elapsedRealtime() - lastSoundEndMs,
            followsCut = cutPending,
        )
        job.afterCut = cutPending
        cutPending = false
        job.begin = begin
        // Navigation stream: no pre-roll, no wait for the path, a short lead-in ([NavStreamStart])
        startFor(job)
        // A keep-alive that plays now stays until the burst ends, however long the prompts take
        if (keeper.running) keeper.ensureRunning()
        queue.markPlaying(entry.id)
        playingId = entry.id
        OwnAnnouncement.edge(SystemClock.elapsedRealtime())
        if (job.navCold && focusGranted != null) {
            // Cold navigation stream: the focus is held, nothing plays for a moment while the channel opens (a cut stops it).
            // Without a requested focus (next to the own music) there is nothing to wait for: the cold lead is in the track
            val id = entry.id
            val askedAt = SystemClock.elapsedRealtime()
            val waitMs = NavStreamStart.coldOpenWaitMs(true).toLong()
            val r = Runnable {
                pendingStart = null
                // How much later than asked the main thread got here (it was busy): part of a late first word
                job.startLateMs = (SystemClock.elapsedRealtime() - askedAt - waitMs).coerceAtLeast(0L)
                if (!released && playingId == id) launch(entry, job)
            }
            pendingStart = r
            job.readyWaitMs = waitMs
            job.readyResult = "nav-cold"
            mainHandler.postDelayed(r, waitMs)
        } else {
            launch(entry, job)
        }
    }

    // Lead-in and pad of the prompt on the navigation stream
    private fun startFor(job: Job): PromptStartRule.Start {
        val begin = job.begin ?: PromptStartRule.Start(0, 0, false)
        job.silentMs = OutputSound.activity.silentMs(SystemClock.elapsedRealtime())
        val st = NavStreamStart.decide(begin, job.navCold, job.navIdle)
        job.started = st
        return st
    }

    // The prompt starts to sound on the navigation stream
    private fun launch(entry: PromptQueue.Entry<Job>, job: Job) {
        val pcm = job.rendered
        if (pcm == null) {
            promptDone(entry.id)
            return
        }
        val idle = sinceLastPromptMs()
        startMixed(entry.id, job, pcm)
        val st = job.started ?: PromptStartRule.Start(0, 0, false)
        val route = if (OwnMusic.playing.value) AnnouncementRoute.MIX_WITH_MUSIC else AnnouncementRoute.MIX_ALONE
        logPrompt(job, route, st.leadMs, pcm)
        traceMixed(job, route, st.leadMs, st.padMs, pcm, idle)
    }

    // Decides route, focus and lead-in for the burst. False when the needed focus was refused (a call): the prompts are dropped
    private fun openBurst(): Boolean {
        val own = OwnMusic.playing.value
        val musicActive = isMusicActiveNow() ?: false
        val counts = playerCount()
        val other = OtherMusic.active(
            musicActive, own, keeper.running, counts?.media,
            baselineMusicActive = baselineMusicActive, baselineMedia = baselineMedia,
        )
        burstPlayers = counts?.text()
        burstOtherMusic = "$other music=$musicActive keeper=${keeper.running} base=${baselineMedia ?: "-"}/${baselineMusicActive ?: "-"}"
        val warm = AudioPathPolicy.isWarm(own, keeper.runningMs())
        val p = AnnouncementPlanner.plan(own, other, rendered = true, pathWarm = warm)
        // The focus setting decides ([FocusMode]): by default the plan, so no MAY_DUCK guidance focus next to the own music
        // (the box or the head unit would duck the channel of the prompt together with the music). Refused while the plan
        // needed it (a call): the prompts are dropped; refused otherwise: the prompt plays anyway
        val requested = focusMode.requests(p.requestFocus)
        burstFocusRequested = requested
        val request = focusRequestOf(NAVIGATION_GUIDANCE) { change -> diagLog.event("speaker focus change=$change") }
        val answer = if (!requested) null else try {
            audioManager.requestAudioFocus(request)
        } catch (e: Exception) {
            AudioManager.AUDIOFOCUS_REQUEST_FAILED
        }
        focusGranted = answer?.let { it == AudioManager.AUDIOFOCUS_REQUEST_GRANTED }
        if (focusGranted == true) {
            focusRequest = request
            focusHeld = true
        } else if (FocusMode.dropsOnRefusal(requested, p.requestFocus)) {
            Log.w(TAG, "prompt dropped: audio focus refused (route ${p.route})")
            queue.clear()
            return false
        } else {
            if (requested) Log.w(TAG, "guidance focus refused on the navigation stream: the prompt plays without it")
        }
        plan = p
        burstOpen = true
        OwnAnnouncement.set(true)
        return true
    }

    // The last prompt is done: the focus goes back, the music comes back up
    private fun endBurst() {
        cancelBurstWait()
        if (!burstOpen) return
        Log.i(TAG, "burst end: focus " + (if (focusHeld) "given back" else "not held") + ", own music " + (if (OwnMusic.playing.value) "back up" else "not playing"))
        if (focusHeld) focusRequest?.let { audioManager.abandonAudioFocusRequest(it) }
        focusHeld = false
        focusRequest = null
        burstOpen = false
        plan = null
        cutPending = false
        // The primer of a cold prompt is not needed any more (with the setting on the hold of a few seconds follows)
        keeper.endPrompt()
        OwnAnnouncement.edge(SystemClock.elapsedRealtime())
        OwnAnnouncement.set(false)
    }

    // Plays the rendered prompt on the navigation stream. The lead-in is part of the samples. A stream that does not
    // start is tried once more by [PromptPlayer]; when that fails too the prompt ends here (it is dropped), and the
    // next prompt tries the navigation stream again
    private fun startMixed(id: Long, job: Job, pcm: Pcm) {
        val volume = volumePercent / 100f
        val gainDb = voiceGainDb
        val st = job.started ?: startFor(job)
        val callAt = SystemClock.elapsedRealtime()
        val started = promptOutput.play(
            // The voice gain is in the samples (limiter after it); the track volume is the voice volume setting only
            request = {
                // Test: the +6 dB boost in the samples instead of the effect on the track (the limiter of the chain follows it)
                val samples = VoiceChain.playback(pcm, gainDb + testFlags.sampleBoostDb(volume), st.leadMs + st.padMs, st.wake, WakeSignal.gainFor(volume))
                // What leaves the app: the level of the spoken part of exactly these samples (the same every time, or not)
                val lead = (pcm.sampleRate.toLong() * (st.leadMs + st.padMs) / 1000).toInt().coerceIn(0, samples.size)
                val speech = if (lead > 0) samples.copyOfRange(lead, samples.size) else samples
                job.outRmsDb = VoiceChain.activeRmsDb(speech, pcm.sampleRate).takeIf { it.isFinite() }
                job.outPeakDb = VoiceChain.peak(speech).let { if (it > 0f) 20.0 * Math.log10(it.toDouble()) else null }
                PromptRequest(samples, pcm.sampleRate, volume)
            },
            onEnd = { ended ->
                if (!ended.completed) {
                    Log.w(TAG, "the navigation stream did not play the prompt to its end: the prompt is over, the next one tries the navigation stream again")
                    diagLog.event("nav-stream: prompt not played to its end")
                }
                ended.underruns?.let { if (it > 0) diagLog.event("prompt end underruns=$it") }
                promptDone(id)
            },
        )
        job.navRetry = started.retryReason
        job.startCallMs = SystemClock.elapsedRealtime() - callAt
        val leadMs = st.leadMs + st.padMs
        val startedMs = SystemClock.elapsedRealtime()
        soundFromMs = if (st.wake) startedMs else startedMs + leadMs
        soundStartedMs = startedMs
        soundRate = pcm.sampleRate
        armWatchdog(id, leadMs + pcm.durationMs + WATCHDOG_EXTRA_MS + (if (started.retryReason != null) PromptPlayer.RETRY_DELAY_MS else 0L))
    }

    private fun armWatchdog(id: Long, ms: Long) {
        watchdog?.let { mainHandler.removeCallbacks(it) }
        val w = Runnable {
            if (playingId == id) {
                Log.w(TAG, "prompt end not reported after ${ms}ms: finished by the watchdog")
                promptDone(id)
            }
        }
        watchdog = w
        mainHandler.postDelayed(w, ms)
    }

    // The prompt [id] has ended (or failed): the next one starts, or the burst ends
    private fun promptDone(id: Long) {
        if (id != playingId) return
        stopPlayback()
        queue.finish(id)
        lastSoundEndMs = SystemClock.elapsedRealtime()
        lastNavEndMs = lastSoundEndMs
        // The path stays awake a few seconds more for a prompt that follows, counted from the END of this prompt (the
        // keep-alive plays meanwhile as long as the burst is open, so a long prompt cannot outlast the hold)
        if (keeper.running) keeper.holdForPrompt()
        OwnAnnouncement.edge(lastSoundEndMs)
        pump()
    }

    // Stops what plays now (the queue is not touched)
    private fun stopPlayback() {
        watchdog?.let { mainHandler.removeCallbacks(it) }
        watchdog = null
        pendingStart?.let { mainHandler.removeCallbacks(it) }
        pendingStart = null
        // The words of a prompt were sound of the output, whether it ended by itself or is cut now
        val nowMs = SystemClock.elapsedRealtime()
        // A prompt that is still playing is cut here (it fades out); one that ended by itself has no output left
        val cutFrames = promptOutput.stop(CUT_FADE_MS)
        if (soundFromMs != 0L) {
            val end = PlayedSpan.endMs(soundStartedMs, nowMs, cutFrames, soundRate)
            if (end > soundFromMs) OutputSound.activity.heardSpan(soundFromMs, end)
        }
        soundFromMs = 0L
        // The engine is not touched: it only renders, and a TextToSpeech.stop() here would cut the render in progress
        playingId = -1L
    }

    // One line per prompt. All prompts take the same path, so what can still differ between two of them is in the line:
    // the resolved voice, the sample rate of its render, the voice gain and volume, and whether the +6 dB
    // LoudnessEnhancer attached to the track (enh=on(+600mB) / failed / "pending" while the stream is tried again)
    private fun logPrompt(job: Job, route: AnnouncementRoute, leadMs: Int, pcm: Pcm) {
        val own = OwnMusic.playing.value
        Log.i(
            TAG,
            AnnounceLog.line(
                route = route,
                focusRequested = focusGranted != null,
                focusGranted = focusGranted,
                musicBefore = if (own) OwnMusic.fullVolume else null,
                musicAfter = if (own) OwnMusic.duckedVolume else null,
                renderMs = job.renderMs,
                cacheHit = job.cacheHit,
                leadInMs = leadMs,
                durationMs = pcm.durationMs,
                priority = job.priority,
                text = job.text,
                out = job.out.key,
            ) + (job.navRetry?.let { " navRetry=$it" } ?: "") + " gain=${voiceGainDb}dB vol=$volumePercent%" +
                " voice=${job.voiceName ?: "language-default"} rate=${pcm.sampleRate}Hz enh=${enhancerText(job)}" +
                (if (job.renderRetried) " renderRetry=yes" else "") + " engineIdle=${job.engineIdleMs ?: "-"}ms" +
                " silent=" + (job.silentMs?.let { "${it}ms" } ?: "never") +
                " boxVol=${boxVolumeText() ?: "-"} focusMode=${focusMode.key} outRms=${job.outRmsDb?.let { String.format(Locale.ROOT, "%.1f", it) } ?: "-"}dB ownMusic=$own",
        )
    }

    // What the navigation stream did about the +6 dB boost for the prompt that just started
    private fun enhancerText(job: Job): String = promptOutput.boostInfo ?: if (job.navRetry != null) "pending" else "unknown"

    // ---- Diagnostics (the audio diagnostics log, see AnnounceDiagLog) ----

    // Time since the last prompt ended by itself; it says nothing about the keep-alive or the own music (own fields)
    private fun sinceLastPromptMs(): Long? = if (lastSoundEndMs == 0L) null else SystemClock.elapsedRealtime() - lastSoundEndMs

    private fun sinceLastNavMs(): Long? = if (lastNavEndMs == 0L) null else SystemClock.elapsedRealtime() - lastNavEndMs

    private fun isMusicActiveNow(): Boolean? = try {
        audioManager.isMusicActive
    } catch (_: Exception) {
        null
    }

    // The active playback configurations by usage and content type (public API only: the player state is not available)
    private fun playerCount(): PlayerCount? = try {
        PlayerCount.of(audioManager.activePlaybackConfigurations.map { it.audioAttributes.usage to it.audioAttributes.contentType })
    } catch (_: Exception) {
        null
    }

    private fun baseDiag(job: Job, route: AnnouncementRoute, lead: Int, pad: Int, pcm: Pcm, idle: Long?): PromptDiag {
        val now = SystemClock.elapsedRealtime()
        val musicActive = try {
            audioManager.isMusicActive
        } catch (_: Exception) {
            null
        }
        // Kind, length and a salted hash: the spoken words (street names, destinations) never reach the log
        val (kind, length, hash) = diagLog.describe(job.text)
        return PromptDiag(
            timeText = diagLog.timeText(),
            route = route.toString(),
            priority = job.priority.toString(),
            renderMs = if (job.readyAtMs != 0L) job.readyAtMs - job.dueAtMs else null,
            dueToStartMs = if (job.dueAtMs != 0L) now - job.dueAtMs else null,
            leadInMs = lead,
            padMs = pad,
            readyWaitMs = job.readyWaitMs,
            readyResult = job.readyResult,
            fallbackReason = job.navRetry,
            focus = when (focusGranted) {
                null -> "no"
                true -> "granted"
                false -> "refused"
            },
            ownMusic = OwnMusic.playing.value,
            musicActive = musicActive,
            keeperRunning = keeper.running,
            keeperRunningMs = keeper.runningMs(),
            sinceLastPromptMs = idle,
            engineIdleMs = job.engineIdleMs,
            devices = diagLog.devicesText(),
            kind = kind,
            textLength = length,
            textHash = hash,
            players = burstPlayers,
            otherMusic = burstOtherMusic,
            voice = job.voiceName ?: "language-default",
            sampleRate = pcm.sampleRate,
            enhancer = enhancerText(job),
            boxVolume = boxVolumeText(),
            focusMode = focusMode.key,
            outRmsDb = job.outRmsDb,
            outPeakDb = job.outPeakDb,
            gainDb = voiceGainDb,
            volumePercent = volumePercent,
            ownDuck = if (OwnMusic.playing.value) String.format(Locale.ROOT, "%.2f->%.2f", OwnMusic.fullVolume, OwnMusic.duckedVolume) else null,
            cold = job.navCold,
            coldRaw = job.navColdRaw,
            idle = job.navIdle,
            keepAliveGuidance = guidanceKeepAlive.status,
            tests = testFlags.text(),
            startCallMs = job.startCallMs,
            startLateMs = job.startLateMs,
            afterCut = job.afterCut,
        )
    }

    // The BASS volume of the own music right now (about the first word), with the full and ducked targets
    private fun musicVolText(): String? {
        if (!OwnMusic.playing.value) return null
        val live = try { OwnMusic.liveVolume?.invoke() } catch (_: Throwable) { null }
        return String.format(Locale.ROOT, "%s(full=%.2f,duck=%.2f)", live?.let { String.format(Locale.ROOT, "%.2f", it) } ?: "?", OwnMusic.fullVolume, OwnMusic.duckedVolume)
    }

    // The line of a mixed prompt is written when the position of its output has shown how fast it started
    private fun traceMixed(job: Job, route: AnnouncementRoute, lead: Int, pad: Int, pcm: Pcm, idle: Long?) {
        if (!promptOutput.isPlaying) return
        val generation = promptOutput.generation
        val base = baseDiag(job, route, lead, pad, pcm, idle)
        // Frames of the output (the unit of its position)
        val readiness = PathReadiness(pcm.sampleRate / 1000.0)
        val begin = SystemClock.elapsedRealtime()
        val leadFrames = pcm.sampleRate.toLong() * (lead + pad) / 1000
        val poll = object : Runnable {
            override fun run() {
                val now = SystemClock.elapsedRealtime()
                val pos = if (promptOutput.generation == generation) promptOutput.positionFrames() else -1L
                if (pos >= 0) readiness.add(now, pos)
                val reachedLead = readiness.reachedMs(leadFrames.coerceAtLeast(1L))
                if (pos < 0 || now - begin >= DIAG_POLL_MS || reachedLead != null) {
                    val same = promptOutput.generation == generation
                    diagLog.prompt(
                        base.copy(
                            posAdvanceMs = readiness.firstAdvanceMs(), posLeadMs = reachedLead,
                            routed = if (same) promptOutput.routedDevice else null,
                            startLagMs = if (same) promptOutput.startLagMs else null,
                            enhancerLater = if (same) promptOutput.enhancerLater else null,
                            underruns = if (same) promptOutput.underruns else null,
                            musicVol = musicVolText(),
                        ),
                    )
                } else {
                    diagLog.pollHandler.postDelayed(this, 5L)
                }
            }
        }
        diagLog.pollHandler.post(poll)
    }

    override fun stop() = onMain {
        waitingForEngine.clear()
        stopPlayback()
        queue.clear()
        endBurst()
    }

    /** False while the engine is still starting or when it has no voice (or no data) for [language]. */
    override fun isVoiceAvailable(language: NavLanguage): Boolean {
        if (released) return false
        ensureStarted()
        val engine = tts
        if (!ready || engine == null) return false
        return usable(engine.isLanguageAvailable(locale(language)))
    }

    /** What the engine can speak in [language] now. Only meaningful from [whenReady]. */
    fun voiceStatus(language: NavLanguage): VoiceStatus {
        refreshVoicesIfDue()
        val engineName = engineStarted ?: try {
            tts?.defaultEngine
        } catch (_: Exception) {
            null
        }
        return VoiceStatus.of(
            language, ready, engineName, voiceInfos, selection.voiceFor(language)?.takeIf { it.isNotBlank() }, isVoiceAvailable(language),
        )
    }

    /** Opens the system screen that installs the voice data of the text to speech engine. */
    fun installVoiceIntent(): Intent =
        Intent(TextToSpeech.Engine.ACTION_INSTALL_TTS_DATA).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)

    override fun release() = onMain {
        if (released) return@onMain
        released = true
        initTimeout?.let { mainHandler.removeCallbacks(it) }
        mainHandler.removeCallbacks(retryStart)
        readyCallbacks.clear()
        waitingForEngine.clear()
        stopPlayback()
        queue.clear()
        endBurst()
        renderer.cancelAll()
        renderer.engine = null
        keeper.release()
        guidanceKeepAlive.stop()
        stopParkedTestNow()
        warmTick?.let { mainHandler.removeCallbacks(it) }
        warmTick = null
        volumeReceiver?.let { runCatching { appContext.unregisterReceiver(it) } }
        volumeReceiver = null
        promptOutput.stop(0)
        try {
            tts?.stop()
            tts?.shutdown()
        } catch (_: Exception) {
        }
        tts = null
        ready = false
        worker.shutdown()
        voiceReader.shutdown()
    }

    private companion object {
        const val TAG = "AnnounceAudio"
        // The diagnostics follow the position of a prompt stream this long at most
        const val DIAG_POLL_MS = 2000L
        const val VOICES_REFRESH_MS = 60_000L
        // Prefetch requests kept while the engine starts
        const val MAX_PENDING_PREPARES = 8
        // This many render timeouts one after the other and the speech engine is shut down and started again
        const val HUNG_RENDERS_BEFORE_RESTART = 2
        // The end report of the track may come a little late; only a lost one is caught by the watchdog
        const val WATCHDOG_EXTRA_MS = 1500L
        // A prompt that is cut fades out this long (the sink frees its output a little after that)
        const val CUT_FADE_MS = 30
        // Parked test: gaps in seconds after the end of the previous prompt (the first prompt plays at once)
        val PARKED_GAPS_S = longArrayOf(10, 30, 90, 300)
        const val PARKED_END_WAIT_MS = 60_000L

        fun infoOf(v: Voice): VoiceInfo = VoiceInfo(
            name = v.name,
            localeTag = v.locale?.let { VoiceLabels.tagOf(it.language, it.country) } ?: "",
            quality = v.quality,
            latency = v.latency,
            requiresNetwork = v.isNetworkConnectionRequired,
            notInstalled = v.features?.contains(TextToSpeech.Engine.KEY_FEATURE_NOT_INSTALLED) == true,
        )

        // The attributes of the focus request of a burst (the track itself: AudioTrackPromptSink.ATTRIBUTES, the same)
        val NAVIGATION_GUIDANCE: AudioAttributes = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_ASSISTANCE_NAVIGATION_GUIDANCE)
            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
            .build()

        // willPauseWhenDucked: Android does not duck this app's own players itself when another app takes a MAY_DUCK focus
        // meanwhile (it would mark the UID as ducked and start the next prompt at about -14 dB); the changes are logged
        fun focusRequestOf(attributes: AudioAttributes, onChange: (Int) -> Unit): AudioFocusRequest =
            AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK)
                .setAudioAttributes(attributes)
                .setWillPauseWhenDucked(true)
                .setOnAudioFocusChangeListener { onChange(it) }
                .build()
    }
}

/** The sentence of the "test voice" button. */
object VoiceTestPhrase {
    fun text(language: NavLanguage): String = when (language) {
        NavLanguage.ENGLISH -> "In 300 meters, turn right. This is a test of the voice."
        NavLanguage.GERMAN -> "In 300 Metern rechts abbiegen. Das ist ein Test der Sprachausgabe."
    }
}

/** The short ding played before "rerouting": two soft, quickly fading tones (pure, unit-tested). */
object Earcon {
    /** Marks the job of a ding in the prompt queue; never handed to the speech engine. */
    const val TEXT = "[[ding]]"
    const val SAMPLE_RATE = 24_000
    private const val DURATION_MS = 450
    private const val PEAK = 0.35f

    fun ding(): com.smsoft.carnavigationhelper.audio.Pcm {
        val n = SAMPLE_RATE * DURATION_MS / 1000
        val out = FloatArray(n)
        for (i in 0 until n) {
            val t = i / SAMPLE_RATE.toDouble()
            val attack = (i / (SAMPLE_RATE * 0.005)).coerceAtMost(1.0)
            val decay = Math.exp(-t * 9.0)
            val tone = Math.sin(2 * Math.PI * 880.0 * t) + 0.5 * Math.sin(2 * Math.PI * 1320.0 * t)
            out[i] = (PEAK * attack * decay * tone / 1.5).toFloat()
        }
        return com.smsoft.carnavigationhelper.audio.Pcm(out, SAMPLE_RATE)
    }
}
