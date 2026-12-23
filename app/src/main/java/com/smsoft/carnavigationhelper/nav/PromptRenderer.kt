package com.smsoft.carnavigationhelper.nav

import android.os.Handler
import android.os.SystemClock
import android.speech.tts.TextToSpeech
import android.util.Log
import com.smsoft.carnavigationhelper.audio.Pcm
import com.smsoft.carnavigationhelper.audio.VoiceChain
import com.smsoft.carnavigationhelper.audio.VoiceChainParams
import com.smsoft.carnavigationhelper.audio.Wav
import java.io.File
import java.util.concurrent.ExecutorService

/**
 * Renders prompts to samples with TextToSpeech.synthesizeToFile, puts them through the [VoiceChain] and keeps them in
 * an LRU file cache (cache key: text, engine, voice, chain version). One synthesis runs at a time; a
 * prompt that is to be spoken goes before the prefetched ones. The engine is set by the owner ([engine]) once it is
 * ready, and [configure] puts the voice of a request on it right before its synthesis.
 * Everything but the file work runs on the main thread ([main]); file work and the chain run on [worker].
 */
internal class PromptRenderer(
    private val dir: File,
    private val main: Handler,
    private val worker: ExecutorService,
    // Told (main thread) each time a synthesis timed out, with the number of timeouts in a row on this engine
    private val onHung: (Int) -> Unit = {},
    // Told (main thread) each time the engine finished a synthesis of its own (not a cache hit) with a result
    private val onSynth: () -> Unit = {},
    private val configure: (TextToSpeech, Request) -> Boolean,
) {
    data class Request(
        val key: String,
        val text: String,
        val language: NavLanguage,
        val voiceName: String?,
    )

    /** [pcm] null: the render failed ([error] says why). */
    class Result(val pcm: Pcm?, val cacheHit: Boolean, val renderMs: Long, val error: String? = null)

    private class Job(val request: Request, var urgent: Boolean) {
        val callbacks = ArrayList<(Result) -> Unit>()
        // Told each time the engine really starts to synthesize this job (elapsedRealtime of the start)
        val startCallbacks = ArrayList<(Long) -> Unit>()
        var needsSynth = false
        var utteranceId: String? = null
        var tmp: File? = null
        var startedMs = 0L
        var retries = 0
    }

    private companion object {
        const val TAG = "AnnounceAudio"
        // A synthesis that takes longer is given up (the engine hangs or a network voice waits for the network): the
        // speaker asks for it once more, then drops the prompt. A local voice needs well under a second, the first one
        // after the engine start about two. The item that timed out is taken out of the engine (TextToSpeech.stop()),
        // else every later synthesis would queue behind it and time out as well
        const val SYNTH_TIMEOUT_MS = 4000L
    }

    var engine: TextToSpeech? = null
        set(value) {
            field = value
            hungInARow = 0
            if (value == null) requeueActive() else pumpSynth()
        }

    private val jobs = LinkedHashMap<String, Job>()
    private var active: Job? = null
    private var counter = 0
    private var timeout: Runnable? = null
    // Syntheses that timed out one after the other on the current engine (0 again after one that ended in time)
    private var hungInARow = 0

    init {
        execute {
            dir.mkdirs()
            // Engine files of an earlier run that was killed during a synthesis (old ones only: another speaker of
            // this process, e.g. the settings screen's, may be writing one right now)
            val old = System.currentTimeMillis() - 10 * 60_000L
            dir.listFiles { f -> f.name.startsWith("tmp-") && f.lastModified() < old }?.forEach { it.delete() }
        }
    }

    /**
     * Renders [request] (or takes it from the cache) and calls [callback] on the main thread. [urgent]: a prompt to
     * speak now, rendered before the prefetched ones. A request for a key that is under way joins it. [fresh]: always
     * synthesized, even when the cache has the file (the warm-up: a cache hit would warm nothing).
     * [onSynthStart]: called on the main thread with SystemClock.elapsedRealtime() when the engine really starts to
     * synthesize this request (at once when it joins a synthesis that already runs; again when the synthesis has to be
     * started again); never called for a cache hit. The time a request waits behind another synthesis is not in it.
     */
    fun request(
        request: Request,
        urgent: Boolean,
        fresh: Boolean = false,
        onSynthStart: ((Long) -> Unit)? = null,
        callback: ((Result) -> Unit)? = null,
    ) {
        val existing = jobs[request.key]
        if (existing != null) {
            callback?.let { existing.callbacks.add(it) }
            onSynthStart?.let {
                existing.startCallbacks.add(it)
                if (active === existing) it(existing.startedMs)
            }
            if (urgent && !existing.urgent) existing.urgent = true
            return
        }
        val job = Job(request, urgent)
        callback?.let { job.callbacks.add(it) }
        onSynthStart?.let { job.startCallbacks.add(it) }
        jobs[request.key] = job
        val file = cacheFile(request.key)
        if (fresh) {
            job.needsSynth = true
            pumpSynth()
            return
        }
        execute {
            val cached = readCache(file)
            main.post {
                if (jobs[request.key] !== job) return@post
                if (cached != null) complete(job, Result(cached, cacheHit = true, renderMs = 0))
                else {
                    job.needsSynth = true
                    pumpSynth()
                }
            }
        }
    }

    /**
     * The engine reports the end of a synthesis (any thread). [interrupted]: it was stopped by TextToSpeech.stop()
     * (the speaker does not do that while a render runs any more; an engine may still report it): it is tried once more.
     * The stop() after a render timeout is not seen here: that item is not the active one any more.
     */
    fun onSynthEnd(utteranceId: String?, success: Boolean, interrupted: Boolean = false) {
        if (utteranceId == null || !utteranceId.startsWith("render-")) return
        main.post {
            val job = active ?: return@post
            if (job.utteranceId != utteranceId) return@post
            active = null
            timeout?.let { main.removeCallbacks(it) }
            timeout = null
            val tmp = job.tmp
            val took = SystemClock.elapsedRealtime() - job.startedMs
            if (success) hungInARow = 0
            if (interrupted && job.retries == 0 && jobs[job.request.key] === job) {
                job.retries++
                tmp?.delete()
                job.needsSynth = true
            } else if (!success || tmp == null) {
                tmp?.delete()
                complete(job, Result(null, false, took, "engine error"))
            } else {
                execute {
                    val pcm = processAndStore(tmp, cacheFile(job.request.key))
                    val total = SystemClock.elapsedRealtime() - job.startedMs
                    main.post { complete(job, Result(pcm, false, total, if (pcm == null) "unreadable file" else null)) }
                }
            }
            pumpSynth()
        }
    }

    fun isPending(key: String): Boolean = jobs.containsKey(key)

    /** Drops what is waiting (e.g. on release); callbacks get a failure. */
    fun cancelAll() {
        val all = ArrayList(jobs.values)
        jobs.clear()
        active = null
        timeout?.let { main.removeCallbacks(it) }
        timeout = null
        all.forEach { job -> job.callbacks.forEach { it(Result(null, false, 0, "cancelled")) } }
    }

    // The engine went away (a new engine is starting): the running synthesis is started again on the next one
    private fun requeueActive() {
        val job = active ?: return
        active = null
        timeout?.let { main.removeCallbacks(it) }
        timeout = null
        job.tmp?.delete()
        job.needsSynth = true
    }

    private fun pumpSynth() {
        if (active != null) return
        val tts = engine ?: return
        val job = jobs.values.firstOrNull { it.needsSynth && it.urgent } ?: jobs.values.firstOrNull { it.needsSynth } ?: return
        job.needsSynth = false
        active = job
        job.startedMs = SystemClock.elapsedRealtime()
        val id = "render-" + (++counter)
        job.utteranceId = id
        val tmp = File(dir, "tmp-${System.identityHashCode(this)}-$counter.wav")
        job.tmp = tmp
        val result = try {
            if (!configure(tts, job.request)) TextToSpeech.ERROR
            else tts.synthesizeToFile(job.request.text, android.os.Bundle(), tmp, id)
        } catch (e: Exception) {
            Log.w(TAG, "synthesizeToFile failed: $e")
            TextToSpeech.ERROR
        }
        if (result != TextToSpeech.SUCCESS) {
            active = null
            complete(job, Result(null, false, 0, "synthesizeToFile refused"))
            main.post { pumpSynth() }
            return
        }
        ArrayList(job.startCallbacks).forEach { it(job.startedMs) }
        val t = Runnable {
            if (active === job) {
                Log.w(TAG, "render timeout after ${SYNTH_TIMEOUT_MS}ms: \"${job.request.text.take(40)}\"")
                active = null
                // The engine is still busy with this item (it hangs, or a network voice waits): it is flushed, so the
                // next synthesis does not wait behind it. One synthesis is in the engine at a time, so nothing else is
                // cut; the late onStop/onDone of this item is ignored (its utterance id is not the active one any more)
                try {
                    tts.stop()
                } catch (e: Exception) {
                    Log.w(TAG, "TextToSpeech.stop() after a render timeout failed: $e")
                }
                job.tmp?.delete()
                complete(job, Result(null, false, SYNTH_TIMEOUT_MS, "timeout"))
                // The owner may replace the engine here (engine = null, then the new one): pumpSynth waits for it then
                onHung(++hungInARow)
                pumpSynth()
            }
        }
        timeout = t
        main.postDelayed(t, SYNTH_TIMEOUT_MS)
    }

    private fun complete(job: Job, result: Result) {
        if (jobs[job.request.key] === job) jobs.remove(job.request.key)
        if (result.pcm == null && result.error != null && result.error != "cancelled") {
            Log.w(TAG, "render failed (${result.error}): \"${job.request.text.take(40)}\"")
        }
        if (!result.cacheHit && result.pcm != null) onSynth()
        job.callbacks.forEach { it(result) }
    }

    /** True while a request is waiting or in the engine. */
    fun hasWork(): Boolean = jobs.isNotEmpty()

    private fun cacheFile(key: String) = File(dir, "$key.wav")

    // The worker is shut down with the speaker: late work is dropped then
    private fun execute(work: () -> Unit) {
        try {
            worker.execute(work)
        } catch (_: java.util.concurrent.RejectedExecutionException) {
        }
    }

    // Worker thread: a cached prompt, its use time refreshed for the LRU
    private fun readCache(file: File): Pcm? {
        if (!file.isFile) return null
        return try {
            val pcm = Wav.parse(file.readBytes())
            if (pcm == null) file.delete() else file.setLastModified(System.currentTimeMillis())
            pcm
        } catch (e: Exception) {
            null
        }
    }

    // Worker thread: engine file -> chain -> cache file, then the cache is kept under its size limit
    private fun processAndStore(tmp: File, target: File): Pcm? {
        return try {
            val raw = Wav.parse(tmp.readBytes()) ?: return null
            val done = VoiceChain.processDetailed(raw)
            val pcm = done.pcm
            if (pcm.samples.isEmpty()) return null
            // Input level and the gain the chain applied, once per render (a quiet prompt can be traced to its render)
            Log.i(TAG, "render level in=%.1fdB gain=%+.1fdB out=%.1fdB".format(java.util.Locale.ROOT, done.inputDb, done.gainDb, done.outputDb))
            if (done.levelLow()) {
                // Something fooled the normalisation: this render is played once but not kept, the next one is made anew
                Log.w(TAG, "render level low: out=%.1fdB (target %.1fdB), not cached".format(java.util.Locale.ROOT, done.outputDb, VoiceChainParams().targetActiveRmsDb))
                return pcm
            }
            target.writeBytes(Wav.encode16(pcm))
            evict()
            pcm
        } catch (e: Exception) {
            Log.w(TAG, "render processing failed: $e")
            null
        } finally {
            tmp.delete()
        }
    }

    private fun evict() {
        val files = dir.listFiles { f -> f.isFile && f.name.endsWith(".wav") && !f.name.startsWith("tmp-") } ?: return
        val victims = PromptCacheEviction.victims(files.map { CacheEntry(it.name, it.length(), it.lastModified()) }).toSet()
        files.filter { it.name in victims }.forEach { it.delete() }
    }
}
