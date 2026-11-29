package com.un4seen.bass

import android.util.Log
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * The one BASS output of the process, shared by the music player and the voice prompts. Each user acquires it once
 * and releases it once; BASS is freed only when the last user is gone, so a prompt never loses its output because the
 * music player was released (or the other way round). Both play into the same output: the car sees one player.
 */
object BassOutput {
    private const val TAG = "BassOutput"
    private var users = 0
    private var initialised = false

    /**
     * DIAGNOSTICS ONLY, compile-time switch, always false in a release: BASS_CONFIG_DEV_NONSTOP at BASS_Init makes the
     * device run for the whole process lifetime without a playing channel. It is deliberately NOT tied to any setting:
     * BASS is initialised once (the music player keeps it initialised), so the setting could not switch it off again, the
     * output would never stop between trips (the car keeps the box as its source, `isMusicActive` stays true) and the
     * audio path test "without keep-alive" would not start cold. The keep-alive stream does the job with an explicit
     * lifetime (trip + grace). Result of the BASS_SetConfig call: see [nonStopApplied].
     */
    private const val DIAGNOSTIC_NON_STOP = false

    /** True/false: what BASS answered to the last BASS_SetConfig(DEV_NONSTOP); null: not tried yet. */
    @Volatile
    var nonStopApplied: Boolean? = null
        private set

    /** True when the output is (now) usable. Every acquire that returned true needs one [release]. */
    @Synchronized
    fun acquire(): Boolean {
        if (!initialised) {
            nonStopApplied = BASS.BASS_SetConfig(BASS.BASS_CONFIG_DEV_NONSTOP, if (DIAGNOSTIC_NON_STOP) 1 else 0)
            if (BASS.BASS_Init(-1, 44100, 0) || BASS.BASS_ErrorGetCode() == BASS.BASS_ERROR_ALREADY) {
                initialised = true
            } else {
                Log.e(TAG, "BASS Init Error: ${BASS.BASS_ErrorGetCode()}")
                return false
            }
        }
        users++
        return true
    }

    @Synchronized
    fun release() {
        if (users <= 0) return
        users--
        if (users == 0 && initialised) {
            BASS.BASS_Free()
            initialised = false
        }
    }
}

/**
 * Plays rendered voice prompts as a second BASS stream next to the music. Each prompt is one push stream with all of
 * its samples (mono floats at the engine's rate); BASS resamples it with a 32-point sinc to the output rate and mixes
 * it with the music. The end comes through [play]'s callback on a BASS thread. Call from the main thread.
 */
class BassPromptPlayer {
    private companion object {
        const val TAG = "BassPromptPlayer"
        // BASS_ATTRIB_SRC: 0 linear, 1 8-point sinc (default), 2 16-point, 3 32-point
        const val SRC_QUALITY = 3f
    }

    private var acquired = false

    /** BASS_IsStarted() just before the last [play] started its stream: 0 = the output device was stopped (cold start). */
    @Volatile
    var startedBeforeLastPlay: Int = -1
        private set
    // The syncs must stay reachable while BASS may call them
    private val syncs = HashMap<Int, BASS.SYNCPROC>()

    /** Starts the output when needed; false when BASS cannot play here. */
    fun ensureOutput(): Boolean {
        if (!acquired) acquired = BassOutput.acquire()
        return acquired
    }

    /**
     * Plays [samples] at [sampleRate] with the stream volume [volume] (0..1). Returns the stream handle (0 when it
     * could not start); [onEnd] runs once on a BASS thread when the last sample was played.
     */
    fun play(samples: FloatArray, sampleRate: Int, volume: Float, onEnd: (Int) -> Unit): Int {
        if (!ensureOutput() || samples.isEmpty() || sampleRate <= 0) return 0
        val handle = BASS.BASS_StreamCreate(sampleRate, 1, BASS.BASS_SAMPLE_FLOAT, BASS.STREAMPROC_PUSH, null)
        if (handle == 0) {
            Log.e(TAG, "Prompt stream not created: BASS error ${BASS.BASS_ErrorGetCode()}")
            return 0
        }
        val bytes = samples.size * 4
        val buffer = ByteBuffer.allocateDirect(bytes).order(ByteOrder.nativeOrder())
        buffer.asFloatBuffer().put(samples)
        if (BASS.BASS_StreamPutData(handle, buffer, bytes or BASS.BASS_STREAMPROC_END) == -1) {
            Log.e(TAG, "Prompt data not taken: BASS error ${BASS.BASS_ErrorGetCode()}")
            BASS.BASS_StreamFree(handle)
            return 0
        }
        BASS.BASS_ChannelSetAttribute(handle, BASS.BASS_ATTRIB_SRC, SRC_QUALITY)
        BASS.BASS_ChannelSetAttribute(handle, BASS.BASS_ATTRIB_VOL, volume.coerceIn(0f, 1f))
        val sync = BASS.SYNCPROC { _, channel, _, _ -> onEnd(channel) }
        syncs[handle] = sync
        BASS.BASS_ChannelSetSync(handle, BASS.BASS_SYNC_END or BASS.BASS_SYNC_ONETIME, 0, sync, null)
        startedBeforeLastPlay = BASS.BASS_IsStarted()
        if (!BASS.BASS_ChannelPlay(handle, false)) {
            Log.e(TAG, "Prompt stream not started: BASS error ${BASS.BASS_ErrorGetCode()}")
            free(handle)
            return 0
        }
        return handle
    }

    /**
     * Starts to fade a playing prompt stream to silence over [ms]; it still has to be freed after that. False when it
     * does not play any more (it has ended, or was freed): there is nothing to fade.
     */
    fun fadeOut(handle: Int, ms: Int): Boolean {
        if (handle == 0 || !syncs.containsKey(handle)) return false
        if (BASS.BASS_ChannelIsActive(handle) != BASS.BASS_ACTIVE_PLAYING) return false
        return BASS.BASS_ChannelSlideAttribute(handle, BASS.BASS_ATTRIB_VOL, 0f, ms)
    }

    /** Stops and frees a prompt stream (also after its end). A stream that was freed already is left alone. */
    fun free(handle: Int) {
        if (handle == 0 || syncs.remove(handle) == null) return
        BASS.BASS_StreamFree(handle)
    }

    fun release() {
        syncs.keys.toList().forEach { free(it) }
        if (acquired) BassOutput.release()
        acquired = false
    }
}
