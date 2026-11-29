package com.smsoft.carnavigationhelper.nav

import android.content.Context
import android.content.Intent
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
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
import com.un4seen.bass.BassPromptPlayer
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

    /** The setting "Prompt output": navigation stream (AudioTrack) or the old BASS output. Default: ignored. */
    fun setPromptOutput(mode: PromptOutputMode) {}

    /**
     * Seconds the first word of a prompt handed over now would come later than usual: the duck pad next to the own
     * music on the navigation stream ([NavStreamStart]), or, with the BASS output, the wake pre-roll of a path that is
     * not proven awake ([PathWake]). The prompts are started that much earlier. Default: 0.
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
    const val DEFAULT_DB = 6.0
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
 * level, compressor, limiter) and it is cached ([PromptRenderer]). It is then played as a second stream of the app's
 * own BASS output ([BassPromptPlayer]), mixed with the app's music, which is lowered in the app ([OwnAnnouncement] ->
 * BassPlayer) by the "music level during announcements" setting. So the car sees one media player only: no player of
 * the engine, no new player per prompt, and no audio focus request while the own music plays. Without own music the
 * output has to start first. (That is the old "BASS" output; since 2026-11-26 the default output of the rendered
 * prompts is an AudioTrack on the navigation guidance usage, see [PromptPlayer], [AudioTrackPromptSink] and the setting
 * "Prompt output". Everything below about the wake pre-roll applies to the BASS output only.) During a navigation or EV trip (and two minutes after) the [AudioPathKeeper] holds the
 * audio path awake with a permanent inaudible keep-alive stream in the same output, so the first prompt of a burst needs
 * a short lead-in only; without it the prompt first waits for the output to run (a primer stream whose position must
 * advance, [AudioPathPolicy]) and gets a longer lead-in. None of this proves that what sits behind Android (adapter,
 * head unit, amplifier) is awake, so a prompt that starts when no sound with a real level left the output a moment ago
 * begins with the wake pre-roll instead of silence ([PathWake], [com.smsoft.carnavigationhelper.audio.WakeSignal]).
 * When another app plays music the transient MAY_DUCK focus with the navigation guidance usage is requested, so that
 * app lowers its music (as Waze does).
 *
 * A prompt whose rendering fails (or comes too late) falls back to the "system voice": the engine plays it itself on
 * the navigation guidance channel (focus unless the own music plays, the wake tone as a primer until the engine starts).
 *
 * A routine prompt waits behind the open ones (also while they are still rendered); a more urgent one cuts them
 * ([PromptQueue], [InterruptRule]). Each prompt writes one line to the log: adb logcat -s AnnounceAudio.
 * Call from the main thread (other threads are moved there).
 */
class AndroidSpeaker(context: Context) : Speaker {

    private class Job(
        val text: String,
        val language: NavLanguage,
        val priority: PromptPriority,
        // Preview of a voice: its name ("" = automatic), null = the stored choice
        val voiceOverride: String?,
    ) {
        var rendered: Pcm? = null
        var cacheHit: Boolean? = null
        var renderMs: Long? = null
        var systemFallback = false
        // The render was asked for at this time (SystemClock.elapsedRealtime), 0 = not yet (waits for the engine)
        var renderAskedMs = 0L
        // The render did not come in time ([PromptDeadline]): the system voice speaks it now
        var deadlineMissed = false
        // Why the system voice speaks a prompt that was meant to be mixed (for the log)
        var fallbackReason: String? = null
        // SystemClock.elapsedRealtime() marks for the diagnostics: speak() called, render done
        var dueAtMs = 0L
        var readyAtMs = 0L
        // The wait for the path to run before the prompt started (cold start): ms and how it ended
        var readyWaitMs: Long? = null
        var readyResult: String? = null
        // Ms of wake signal played before the words ([PathWake]; the primer of the system voice), 0 = none; how long the
        // output had been without sound when the prompt started, null = never had any
        var wakeMs = 0
        var silentMs: Long? = null
        // The start rule of the burst for this prompt, and what the output in use made of it (lead-in, pad, wake)
        var begin: PromptStartRule.Start? = null
        var out: PromptOutputMode = PromptOutputMode.BASS
        var outFallback: String? = null
        var started: PromptStartRule.Start? = null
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
    private var failed = false
    private val readyCallbacks = ArrayList<() -> Unit>()
    private var appliedLanguage: NavLanguage? = null

    // The voices of the engine (refreshed now and then: voices get installed while the app runs)
    private var voices: Map<String, Voice> = emptyMap()
    private var voiceInfos: List<VoiceInfo> = emptyList()
    private var voicesReadMs = 0L
    private val reportedMissing = HashSet<String>()

    private val queue = PromptQueue<Job>()
    private var nextId = 0L
    // Prompts that wait for the engine before they can be rendered, and the last prefetch asked for meanwhile
    private val waitingForEngine = ArrayList<Long>()
    private var pendingPrepare: Pair<List<String>, NavLanguage>? = null
    // The warm-up asked for before the engine was ready, and the warm-up phrases already rendered by this process
    private var pendingWarmUp: NavLanguage? = null
    private val warmedKeys = HashSet<String>()

    // The burst is open from the first prompt that starts until the queue is empty
    private var burstOpen = false
    private var plan: AnnouncementPlan? = null
    private var focusRequest: AudioFocusRequest? = null
    private var focusHeld = false
    private var focusGranted: Boolean? = null
    // Players and the other-music decision when the burst opened, for the diagnostics line
    private var burstPlayers: String? = null
    private var burstOtherMusic: String? = null

    // What plays: a BASS stream, or an utterance of the engine (after its lead-in)
    private var playingId = -1L
    private var playingUtterance: String? = null
    private var primer: AudioTrack? = null
    private var primerDone: Runnable? = null
    private var primerSafety: Runnable? = null
    private var primerStartedMs = 0L
    private var speakCalled = false
    private var watchdog: Runnable? = null
    // A prompt waits for the audio path to run (cold start): the poll that starts it, cancelled when it is cut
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
    // From when the mixed prompt that plays now is sound of the output: its start with a wake pre-roll, else its first
    // word (after the silent lead-in and pad); 0 = nothing plays
    private var soundFromMs = 0L
    private var soundStartedMs = 0L
    private var soundRate = 0
    // The diagnostics line of a system voice prompt, written when the engine starts (or the prompt ends)
    private var systemTrace: PromptDiag? = null

    @Volatile
    private var volumePercent = 100
    private var voiceGainDb = VoiceGain.DEFAULT_DB

    private val worker = Executors.newSingleThreadExecutor { r ->
        Thread({
            Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND)
            r.run()
        }, "VoiceRender")
    }
    private val renderer = PromptRenderer(File(appContext.cacheDir, "voice-prompts"), mainHandler, worker) { engine, request ->
        configureEngine(engine, request.language, request.voiceName)
    }
    private val promptPlayer = BassPromptPlayer()
    // Plays the rendered prompts: an AudioTrack on the navigation guidance usage (default) or the BASS push stream
    private val promptOutput = PromptPlayer(
        create = { out -> if (out == PromptOutputMode.NAV) AudioTrackPromptSink() else BassPromptSink(promptPlayer, mainHandler) },
        post = { mainHandler.post(it) },
        log = { Log.w(TAG, it) },
    )

    private val progress = object : UtteranceProgressListener() {
        override fun onStart(utteranceId: String?) {
            if (utteranceId != null && !utteranceId.startsWith("render-")) mainHandler.post { engineSpeaking(utteranceId) }
        }
        override fun onDone(utteranceId: String?) = ended(utteranceId, true, false)
        @Deprecated("Deprecated in Java")
        override fun onError(utteranceId: String?) = ended(utteranceId, false, false)
        override fun onError(utteranceId: String?, errorCode: Int) = ended(utteranceId, false, false)
        override fun onStop(utteranceId: String?, interrupted: Boolean) = ended(utteranceId, false, true)
    }

    // Engine callbacks come on another thread
    private fun ended(id: String?, success: Boolean, interrupted: Boolean) {
        if (id == null) return
        if (id.startsWith("render-")) {
            renderer.onSynthEnd(id, success, interrupted)
            return
        }
        mainHandler.post {
            if (id == playingUtterance) {
                // Ended by itself: nothing to stop in the engine (a stop would also cut a render that runs)
                playingUtterance = null
                promptDone(playingId)
            }
        }
    }

    private fun onMain(action: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) action() else mainHandler.post(action)
    }

    // ---- Settings ----

    override fun setVolume(percent: Int) = onMain {
        volumePercent = VoiceVolume.clamp(percent)
        promptOutput.setVolume(volumePercent / 100f)
    }

    override fun setPromptOutput(mode: PromptOutputMode) = onMain { promptOutput.setMode(mode) }

    override fun setVoiceGainDb(db: Double) = onMain { voiceGainDb = VoiceGain.clamp(db) }

    override fun setVoiceSelection(selection: VoiceSelection) = onMain {
        val old = this.selection
        this.selection = selection
        if (old.engine.orEmpty() != selection.engine.orEmpty() && (tts != null || starting)) restartEngine()
    }

    override fun setTripActive(source: String, active: Boolean) = onMain { keeper.setTripActive(source, active) }

    override fun setKeepPathAwake(enabled: Boolean) = onMain { keeper.setEnabled(enabled) }

    // Read by the navigation loop on its own thread: only synchronized and volatile state is touched
    override fun extraStartDelaySeconds(): Double = when (promptOutput.effectiveMode()) {
        PromptOutputMode.NAV -> NavStreamStart.extraStartDelayMs(OwnMusic.playing.value) / 1000.0
        PromptOutputMode.BASS -> OutputSound.extraStartDelayMs(SystemClock.elapsedRealtime()) / 1000.0
    }

    // ---- Engine ----

    // The engine says it starts to speak the system voice prompt: its own track takes over, the primer goes (a little overlap)
    private fun engineSpeaking(id: String) {
        if (id != playingUtterance) return
        val gap = if (primerStartedMs != 0L) SystemClock.elapsedRealtime() - primerStartedMs else null
        systemTrace?.let { systemTrace = null; diagLog.prompt(it.copy(primerToEngineMs = gap)) }
        val delay = PrimerRule.releaseDelayMs(PrimerRule.Event.ENGINE_STARTED, speakCalled)
        if (primer != null && delay != null) {
            primerSafety?.let { mainHandler.removeCallbacks(it) }
            val r = Runnable { releasePrimer() }
            primerSafety = r
            mainHandler.postDelayed(r, delay)
        }
    }

    private fun ensureStarted() {
        if (tts != null || starting || released) return
        starting = true
        failed = false
        val pkg = selection.engine?.takeIf { it.isNotBlank() }
        engineStarted = pkg
        val generation = ++engineGeneration
        val listener = TextToSpeech.OnInitListener { status -> mainHandler.post { if (generation == engineGeneration) onInit(status) } }
        tts = if (pkg == null) TextToSpeech(appContext, listener) else TextToSpeech(appContext, listener, pkg)
    }

    private fun restartEngine() {
        Log.i(TAG, "speech engine changes to ${selection.engine ?: "system default"}")
        renderer.engine = null
        try {
            tts?.stop()
            tts?.shutdown()
        } catch (_: Exception) {
        }
        tts = null
        ready = false
        starting = false
        appliedLanguage = null
        voicesReadMs = 0L
        // A system utterance of the old engine never ends: the watchdog of that prompt finishes it
        ensureStarted()
    }

    private fun onInit(status: Int) {
        starting = false
        val engine = tts
        if (released || engine == null) return
        if (status == TextToSpeech.SUCCESS) {
            engine.setOnUtteranceProgressListener(progress)
            ready = true
            readVoices(force = true)
            renderer.engine = engine
            val waiting = ArrayList(waitingForEngine)
            waitingForEngine.clear()
            waiting.forEach { id -> queue.find(id)?.let { render(it) } }
            // The warm-up goes first: it is the render that loads the voice
            pendingWarmUp?.let { warmUp(it) }
            pendingWarmUp = null
            pendingPrepare?.let { (texts, language) -> prepare(texts, language) }
            pendingPrepare = null
        } else if (engineStarted != null) {
            // The chosen engine is gone (uninstalled): the system default speaks instead
            Log.w(TAG, "speech engine $engineStarted did not start, using the system default")
            tts = null
            selection = selection.copy(engine = null)
            ensureStarted()
            return
        } else {
            failed = true
            Log.w(TAG, "speech engine did not start: no prompt can be spoken")
            waitingForEngine.clear()
            queue.clear()
            endBurst()
        }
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

    private fun readVoices(force: Boolean = false) {
        val engine = tts ?: return
        val now = SystemClock.elapsedRealtime()
        if (!force && now - voicesReadMs < VOICES_REFRESH_MS) return
        voicesReadMs = now
        val list = try {
            engine.voices?.toList().orEmpty()
        } catch (e: Exception) {
            emptyList()
        }
        voices = list.associateBy { it.name }
        voiceInfos = list.map(::infoOf)
    }

    private fun networkUp(): Boolean = try {
        val cm = appContext.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        cm.getNetworkCapabilities(cm.activeNetwork)?.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) == true
    } catch (_: Exception) {
        false
    }

    // The voice that speaks [language]: the stored (or previewed) one when it still exists, else the best one
    private fun resolveVoice(language: NavLanguage, override: String?): String? {
        readVoices()
        if (voiceInfos.isEmpty()) return null
        val stored = override ?: selection.voiceFor(language)
        val engineDefault = try {
            tts?.defaultVoice?.name
        } catch (_: Exception) {
            null
        }
        val r = VoiceRanking.resolve(stored?.takeIf { it.isNotBlank() }, voiceInfos, language, networkUp(), engineDefault)
        if (r.storedMissing && reportedMissing.add("$language/$stored")) {
            Log.w(TAG, "stored voice '$stored' for $language no longer exists: automatic (${r.voice?.name}) speaks")
        }
        return r.voice?.name
    }

    // Puts voice (or at least the language) on the engine. False when the language cannot be spoken
    private fun configureEngine(engine: TextToSpeech, language: NavLanguage, voiceName: String?): Boolean {
        val voice = voiceName?.let { voices[it] }
        val voiceSet = voice != null && try {
            engine.setVoice(voice) == TextToSpeech.SUCCESS
        } catch (_: Exception) {
            false
        }
        if (voiceSet) {
            appliedLanguage = null
        } else if (appliedLanguage != language) {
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

    override fun speak(text: String, language: NavLanguage, priority: PromptPriority) = onMain {
        if (!released && text.isNotBlank() && volumePercent > 0) enqueue(Job(text, language, priority, null))
    }

    override fun preview(text: String, language: NavLanguage, voiceName: String?) = onMain {
        if (released) return@onMain
        stop()
        enqueue(Job(text, language, PromptPriority.ROUTINE, voiceName.orEmpty()))
    }

    override fun prepare(texts: List<String>, language: NavLanguage) = onMain {
        if (released) return@onMain
        ensureStarted()
        if (!ready) {
            pendingPrepare = texts to language
            return@onMain
        }
        texts.filter { it.isNotBlank() }.distinct().forEach { text ->
            renderer.request(requestOf(text, language, null), urgent = false)
        }
    }

    override fun warmUp(language: NavLanguage) = onMain {
        if (released) return@onMain
        ensureStarted()
        if (!ready) {
            pendingWarmUp = language
            return@onMain
        }
        val request = requestOf(WarmUpPhrase.text(language), language, null)
        // Once per engine, voice and language of this process; always synthesized (a cached file would warm nothing)
        if (warmedKeys.add(request.key)) renderer.request(request, urgent = false, fresh = true)
    }

    private fun requestOf(text: String, language: NavLanguage, override: String?): PromptRenderer.Request {
        val voice = resolveVoice(language, override)
        val engineName = selection.engine?.takeIf { it.isNotBlank() } ?: try {
            tts?.defaultEngine
        } catch (_: Exception) {
            null
        }
        val key = PromptCacheKey.of(engineName, voice, language, text)
        return PromptRenderer.Request(key, PromptCacheKey.normalizeText(text), language, voice)
    }

    private fun enqueue(job: Job) {
        job.dueAtMs = SystemClock.elapsedRealtime()
        ensureStarted()
        val id = ++nextId
        val dropped = queue.add(id, job, job.priority, ready = false)
        // A more urgent prompt: what is spoken or waiting is cut, the burst (focus, lowered music) stays
        dropped.forEach {
            if (it.id == playingId) {
                cutPending = true
                stopPlayback()
            }
        }
        render(queue.find(id) ?: return)
        pump()
    }

    private fun render(entry: PromptQueue.Entry<Job>) {
        if (failed) {
            queue.rendered(entry.id, false)
            return
        }
        if (!ready) {
            waitingForEngine.add(entry.id)
            return
        }
        val job = entry.item
        job.renderAskedMs = SystemClock.elapsedRealtime()
        // The deadline check runs when it is over (pump looks at the head of the queue)
        mainHandler.postDelayed({ pump() }, PromptDeadline.limitMs(job.priority))
        renderer.request(requestOf(job.text, job.language, job.voiceOverride), urgent = true) { result ->
            job.rendered = result.pcm
            job.cacheHit = result.cacheHit
            job.renderMs = result.renderMs
            job.readyAtMs = SystemClock.elapsedRealtime()
            queue.rendered(entry.id, result.pcm != null)
            pump()
        }
    }

    // Starts the first prompt when nothing plays and it is ready; ends the burst when nothing is left
    private fun pump() {
        if (released || queue.playing != null) return
        expireHead()
        val entry = queue.startable()
        if (entry == null) {
            if (queue.isEmpty) endBurst()
            return
        }
        start(entry)
    }

    // The prompt at the head is still rendered after its deadline: it is spoken now by the system voice, the render goes on
    // for the cache. Not while the engine is not ready (it could not speak either) and not before the render was asked for
    private fun expireHead() {
        val head = queue.head ?: return
        val job = head.item
        if (head.state != PromptQueue.State.RENDERING || !ready || job.renderAskedMs == 0L) return
        val waited = SystemClock.elapsedRealtime() - job.renderAskedMs
        if (!PromptDeadline.expired(waited, head.priority)) return
        job.deadlineMissed = true
        Log.w(TAG, "render not ready after ${waited}ms (limit ${PromptDeadline.limitMs(head.priority)}ms): the system voice speaks it")
        queue.rendered(head.id, false)
    }

    private fun start(entry: PromptQueue.Entry<Job>) {
        val job = entry.item
        val out = promptOutput.effectiveMode()
        job.out = out
        // The BASS output has to start first; an AudioTrack is made when the prompt starts (a failure there falls back)
        val mixedOk = job.rendered != null && (out == PromptOutputMode.NAV || promptPlayer.ensureOutput())
        val first = !burstOpen
        if (first && !openBurst(mixedOk)) return
        // Decided per prompt, not per burst: a prompt that replaces a cut one may meet a path that only just started
        val begin = PromptStartRule.decide(
            plan = plan ?: AnnouncementPlan(AnnouncementRoute.MIX_ALONE, false, 0, 0),
            firstOfBurst = first,
            ownMusic = OwnMusic.playing.value,
            systemVoice = !(mixedOk && job.rendered != null),
            keeperRunningMs = keeper.runningMs(),
            msSinceOwnSoundEnded = if (lastSoundEndMs == 0L) null else SystemClock.elapsedRealtime() - lastSoundEndMs,
            followsCut = cutPending,
        )
        cutPending = false
        job.begin = begin
        // BASS output: whatever the rule says about the keep-alive and the music, only sound that really left the output
        // a moment ago proves the path awake. Otherwise the time before the words becomes the wake pre-roll ([PathWake]).
        // Navigation stream: no pre-roll, no wait for the path, a short lead-in ([NavStreamStart])
        val woken = startFor(job, out)
        val wait = woken.waitForReady
        // A keep-alive that plays now stays until the burst ends, however long the prompts take
        if (!wait && keeper.running) keeper.ensureRunning()
        queue.markPlaying(entry.id)
        playingId = entry.id
        OwnAnnouncement.edge(SystemClock.elapsedRealtime())
        // Nothing keeps the path awake: the keep-alive starts now and the prompt waits until its position advances
        if (wait && keeper.ensureRunning()) {
            waitForPath(entry.id, job) { launch(entry, job, mixedOk) }
        } else {
            if (wait) job.readyResult = "skip"
            launch(entry, job, mixedOk)
        }
    }

    // Lead-in, pad and wake of the prompt for the output [out] (the BASS output after a fallback asks again)
    private fun startFor(job: Job, out: PromptOutputMode): PromptStartRule.Start {
        val begin = job.begin ?: PromptStartRule.Start(0, 0, false)
        val nowMs = SystemClock.elapsedRealtime()
        val silent = OutputSound.activity.silentMs(nowMs)
        job.silentMs = silent
        val st = if (out == PromptOutputMode.NAV) NavStreamStart.decide(begin)
        else PathWake.apply(begin, silent, OutputSound.activity.runMs(), AudioLag.currentMs)
        job.started = st
        return st
    }

    // Polls the position of the keep-alive stream every 10 ms until it shows the output runs, at most READY_TIMEOUT_MS
    // ([ReadyWait]). A prompt that is cut meanwhile stops the poll (playingId changes, stopPlayback removes it)
    private fun waitForPath(id: Long, job: Job, then: () -> Unit) {
        val wait = ReadyWait(keeper.newReadiness(), SystemClock.elapsedRealtime())
        val poll = object : Runnable {
            override fun run() {
                if (released || playingId != id) return
                val outcome = wait.poll(SystemClock.elapsedRealtime(), keeper.positionBytes())
                if (outcome != ReadyWait.Outcome.WAIT) {
                    pendingStart = null
                    job.readyWaitMs = wait.waitedMs
                    job.readyResult = if (outcome == ReadyWait.Outcome.READY) "ready" else "timeout"
                    then()
                } else {
                    mainHandler.postDelayed(this, READY_POLL_MS)
                }
            }
        }
        pendingStart = poll
        poll.run()
    }

    // The prompt starts to sound: the navigation stream or the BASS stream, or the engine
    private fun launch(entry: PromptQueue.Entry<Job>, job: Job, mixedOk: Boolean) {
        val pcm = job.rendered
        val idle = sinceLastPromptMs()
        if (mixedOk && pcm != null && startMixed(entry.id, job, pcm)) {
            val st = job.started ?: PromptStartRule.Start(0, 0, false)
            if (st.wake) job.wakeMs = st.leadMs + st.padMs
            val route = if (OwnMusic.playing.value) AnnouncementRoute.MIX_WITH_MUSIC else AnnouncementRoute.MIX_ALONE
            logPrompt(job, route, st.leadMs, pcm.durationMs)
            traceMixed(job, route, st.leadMs, st.padMs, pcm, idle)
            return
        }
        // Not rendered, or no output plays it: the engine speaks it itself
        job.systemFallback = true
        job.fallbackReason = when {
            job.deadlineMissed -> PromptDeadline.REASON
            pcm == null -> "render-failed"
            else -> if (job.out == PromptOutputMode.NAV) "nav-and-bass-refused" else "bass-refused"
        }
        Log.w(TAG, "prompt falls back to the system voice (${job.fallbackReason})")
        val lead = job.started?.leadMs ?: 0
        startSystem(entry.id, job, lead)
        logPrompt(job, AnnouncementRoute.SYSTEM_VOICE, lead, 0)
        if (playingId == entry.id) systemTrace = baseDiag(job, AnnouncementRoute.SYSTEM_VOICE, lead, 0, idle)
    }

    // Decides route, focus and lead-in for the burst. False when the needed focus was refused (a call): the prompts are dropped
    private fun openBurst(rendered: Boolean): Boolean {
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
        val p = AnnouncementPlanner.plan(own, other, rendered, warm)
        focusGranted = null
        if (p.requestFocus) {
            val request = focusRequestOf(NAVIGATION_GUIDANCE)
            val answer = try {
                audioManager.requestAudioFocus(request)
            } catch (e: Exception) {
                AudioManager.AUDIOFOCUS_REQUEST_FAILED
            }
            focusGranted = answer == AudioManager.AUDIOFOCUS_REQUEST_GRANTED
            if (focusGranted != true) {
                Log.w(TAG, "prompt dropped: audio focus refused (route ${p.route})")
                queue.clear()
                return false
            }
            focusRequest = request
            focusHeld = true
        }
        plan = p
        burstOpen = true
        OwnAnnouncement.set(true)
        return true
    }

    // The last prompt is done: the focus goes back, the music comes back up
    private fun endBurst() {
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

    // Plays the rendered prompt on the output in use. The lead-in is part of the samples; the wake pre-roll only exists
    // for the BASS output ([PathWake]): it is asked for there, also when the navigation stream failed and BASS takes over
    private fun startMixed(id: Long, job: Job, pcm: Pcm): Boolean {
        val volume = volumePercent / 100f
        val gainDb = voiceGainDb
        val started = promptOutput.play(
            requestFor = { out ->
                val st = if (out == job.out) job.started ?: startFor(job, out) else startFor(job, out)
                job.started = st
                // The voice gain is in the samples (limiter after it); the track volume is the voice volume setting only
                PromptRequest(VoiceChain.playback(pcm, gainDb, st.leadMs + st.padMs, st.wake, WakeSignal.gainFor(volume)), pcm.sampleRate, volume)
            },
            onEnd = { ended ->
                if (!ended.completed) Log.w(TAG, "prompt output ${ended.out} ended with an error")
                promptDone(id)
            },
        ) ?: return false
        job.out = started.out
        job.outFallback = started.fallbackReason
        val st = job.started ?: PromptStartRule.Start(0, 0, false)
        val leadMs = st.leadMs + st.padMs
        val startedMs = SystemClock.elapsedRealtime()
        soundFromMs = if (st.wake) startedMs else startedMs + leadMs
        soundStartedMs = startedMs
        soundRate = pcm.sampleRate
        armWatchdog(id, leadMs + pcm.durationMs + WATCHDOG_EXTRA_MS)
        return true
    }

    private fun startSystem(id: Long, job: Job, leadMs: Int) {
        // The wake tone as a primer belongs to the old output only; on the navigation stream the engine starts after a short silence
        val primerAllowed = job.out == PromptOutputMode.BASS
        val engine = tts
        if (engine == null || !ready) {
            promptDone(id)
            return
        }
        val attributes = NAVIGATION_GUIDANCE
        try {
            engine.setAudioAttributes(attributes)
        } catch (_: Exception) {
        }
        val utterance = "nav-$id"
        playingUtterance = utterance
        speakCalled = false
        // A rough upper bound of the speaking time, in case the engine never reports the end
        armWatchdog(id, leadMs + 2000L + job.text.length * 120L)
        val speakNow = Runnable {
            primerDone = null
            if (playingUtterance != utterance) {
                releasePrimer()
                return@Runnable
            }
            val voice = resolveVoice(job.language, job.voiceOverride)
            speakCalled = true
            val result = try {
                if (!configureEngine(engine, job.language, voice)) TextToSpeech.ERROR
                else engine.speak(job.text, if (job.deadlineMissed) TextToSpeech.QUEUE_FLUSH else TextToSpeech.QUEUE_ADD, android.os.Bundle().apply {
                    putFloat(TextToSpeech.Engine.KEY_PARAM_VOLUME, VoiceVolume.engineValue(volumePercent))
                }, utterance)
            } catch (_: Exception) {
                TextToSpeech.ERROR
            }
            if (result != TextToSpeech.SUCCESS) {
                if (PrimerRule.shouldRelease(PrimerRule.Event.ENGINE_ERROR, speakCalled)) releasePrimer()
                promptDone(id)
            } else if (primer != null) {
                // The primer plays on until the engine's onStart; this releases it if the engine never reports
                val safety = Runnable {
                    if (PrimerRule.shouldRelease(PrimerRule.Event.SAFETY_TIMEOUT, speakCalled)) releasePrimer()
                }
                primerSafety = safety
                mainHandler.postDelayed(safety, PrimerRule.safetyDelayMs(true) ?: PrimerRule.SAFETY_MS)
            }
        }
        if (leadMs > 0 && primerAllowed && startPrimer(attributes)) {
            job.wakeMs = leadMs
            primerDone = speakNow
            mainHandler.postDelayed(speakNow, leadMs.toLong())
        } else if (leadMs > 0 && !primerAllowed) {
            primerDone = speakNow
            mainHandler.postDelayed(speakNow, leadMs.toLong())
        } else {
            speakNow.run()
        }
    }

    // Plays real sound with [attributes] until it is released: the wake tone with the dither in a loop (it wakes the
    // output, unlike the engine's silence, which only waits, and unlike zeros or the dither alone, which a level-detecting
    // adapter does not count as sound)
    private fun startPrimer(attributes: AudioAttributes): Boolean {
        val frames = LEAD_IN_RATE
        val samples = frames * 2
        val track = try {
            AudioTrack.Builder()
                .setAudioAttributes(attributes)
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setSampleRate(LEAD_IN_RATE)
                        .setChannelMask(AudioFormat.CHANNEL_OUT_STEREO)
                        .build()
                )
                .setTransferMode(AudioTrack.MODE_STATIC)
                .setBufferSizeInBytes(samples * 2)
                .build()
        } catch (e: Exception) {
            Log.w(TAG, "Lead-in track not available: $e")
            return false
        }
        return try {
            val data = ShortArray(samples)
            WakeSignal.fillLoopPcm16(data, 2, LEAD_IN_RATE)
            track.write(data, 0, samples)
            track.setLoopPoints(0, frames, -1)
            track.play()
            primer = track
            primerStartedMs = SystemClock.elapsedRealtime()
            true
        } catch (e: Exception) {
            Log.w(TAG, "Lead-in could not play: $e")
            track.release()
            false
        }
    }

    private fun releasePrimer() {
        primerDone?.let { mainHandler.removeCallbacks(it) }
        primerDone = null
        primerSafety?.let { mainHandler.removeCallbacks(it) }
        primerSafety = null
        primer?.let {
            try {
                it.stop()
            } catch (_: Exception) {
            }
            it.release()
        }
        primer = null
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
        // The wake pre-roll and the words of a mixed prompt were sound of the output, whether it ended by itself or is cut
        // now: a prompt that replaces a cut one only gets the rest of the pre-roll ([PathWake.preRollMs])
        val nowMs = SystemClock.elapsedRealtime()
        // A prompt that is still playing is cut here (it fades out); one that ended by itself has no output left
        val cutFrames = promptOutput.stop(CUT_FADE_MS)
        if (soundFromMs != 0L) {
            val end = PlayedSpan.endMs(soundStartedMs, nowMs, cutFrames, soundRate)
            if (end > soundFromMs) OutputSound.activity.heardSpan(soundFromMs, end)
        }
        soundFromMs = 0L
        // The primer plays until the engine started (or this): whatever ended the prompt, it goes now
        releasePrimer()
        systemTrace?.let { systemTrace = null; diagLog.prompt(it) }
        if (playingUtterance != null) {
            playingUtterance = null
            try {
                tts?.stop()
            } catch (_: Exception) {
            }
        }
        speakCalled = false
        playingId = -1L
    }

    private fun logPrompt(job: Job, route: AnnouncementRoute, leadMs: Int, durationMs: Long) {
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
                durationMs = durationMs,
                priority = job.priority,
                text = job.text,
                fallbackReason = job.fallbackReason,
                out = if (route == AnnouncementRoute.SYSTEM_VOICE) null else job.out.key,
            ) + (job.outFallback?.let { " outFallback=$it" } ?: "") + " gain=${voiceGainDb}dB vol=$volumePercent%" +
                " wake=" + (if (job.wakeMs > 0) "${job.wakeMs}ms" else "no") + " silent=" + (job.silentMs?.let { "${it}ms" } ?: "never"),
        )
    }

    // ---- Diagnostics (the audio diagnostics log, see AnnounceDiagLog) ----

    // Time since the last prompt ended by itself; it says nothing about the keep-alive or the own music (own fields)
    private fun sinceLastPromptMs(): Long? = if (lastSoundEndMs == 0L) null else SystemClock.elapsedRealtime() - lastSoundEndMs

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

    private fun baseDiag(job: Job, route: AnnouncementRoute, lead: Int, pad: Int, idle: Long?): PromptDiag {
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
            fallbackReason = job.fallbackReason,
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
            devices = diagLog.devicesText(),
            kind = kind,
            textLength = length,
            textHash = hash,
            players = burstPlayers,
            otherMusic = burstOtherMusic,
        )
    }

    // The line of a mixed prompt is written when the position of its output has shown how fast it started
    private fun traceMixed(job: Job, route: AnnouncementRoute, lead: Int, pad: Int, pcm: Pcm, idle: Long?) {
        if (!promptOutput.isPlaying) return
        val generation = promptOutput.generation
        val base = baseDiag(job, route, lead, pad, idle).copy(bassStartedBefore = promptOutput.startedBefore)
        // Frames of the output (the unit of the position of both outputs)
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
                    diagLog.prompt(base.copy(posAdvanceMs = readiness.firstAdvanceMs(), posLeadMs = reachedLead))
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

    /** Opens the system screen that installs the voice data of the text to speech engine. */
    fun installVoiceIntent(): Intent =
        Intent(TextToSpeech.Engine.ACTION_INSTALL_TTS_DATA).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)

    override fun release() = onMain {
        if (released) return@onMain
        released = true
        readyCallbacks.clear()
        waitingForEngine.clear()
        stopPlayback()
        queue.clear()
        endBurst()
        renderer.cancelAll()
        renderer.engine = null
        keeper.release()
        promptOutput.stop(0)
        promptPlayer.release()
        try {
            tts?.stop()
            tts?.shutdown()
        } catch (_: Exception) {
        }
        tts = null
        ready = false
        worker.shutdown()
    }

    private companion object {
        const val TAG = "AnnounceAudio"
        const val LEAD_IN_RATE = 48_000
        const val READY_POLL_MS = 10L
        // The diagnostics follow the position of a prompt stream this long at most
        const val DIAG_POLL_MS = 2000L
        const val VOICES_REFRESH_MS = 60_000L
        // The BASS end report may come a little late; only a lost one is caught by the watchdog
        const val WATCHDOG_EXTRA_MS = 1500L
        // A prompt that is cut fades out this long (the sink frees its output a little after that)
        const val CUT_FADE_MS = 30

        fun infoOf(v: Voice): VoiceInfo = VoiceInfo(
            name = v.name,
            localeTag = v.locale?.let { VoiceLabels.tagOf(it.language, it.country) } ?: "",
            quality = v.quality,
            latency = v.latency,
            requiresNetwork = v.isNetworkConnectionRequired,
            notInstalled = v.features?.contains(TextToSpeech.Engine.KEY_FEATURE_NOT_INSTALLED) == true,
        )

        // Rendered prompts are mixed into the own media output; only the focus request (when another app plays music)
        // and the system voice fallback use the navigation guidance usage
        val NAVIGATION_GUIDANCE: AudioAttributes = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_ASSISTANCE_NAVIGATION_GUIDANCE)
            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
            .build()

        fun focusRequestOf(attributes: AudioAttributes): AudioFocusRequest =
            AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK)
                .setAudioAttributes(attributes)
                .setOnAudioFocusChangeListener { }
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
