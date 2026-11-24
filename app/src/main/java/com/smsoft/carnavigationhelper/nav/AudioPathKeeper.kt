package com.smsoft.carnavigationhelper.nav

import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import com.smsoft.carnavigationhelper.audio.PathReadiness
import com.un4seen.bass.BassKeepAlive

/**
 * Keeps the audio path awake: plays the permanent keep-alive stream ([BassKeepAlive]) for the whole navigation or EV
 * trip and [AudioPathPolicy.GRACE_MS] after it (the setting "keep audio path awake during navigation"), and while a
 * prompt is open (the primer of a cold prompt); with the setting on also a few seconds after a prompt, so that prompts
 * after the first find the path awake. What runs when is decided by [KeeperState] / [AudioPathPolicy]; this class only
 * applies it. Switching the setting off applies at once. Main thread only.
 */
class AudioPathKeeper(
    private val onEvent: (String) -> Unit = {},
    private val clock: () -> Long = { SystemClock.elapsedRealtime() },
    /** Called right before the stream starts: the moment `isMusicActive` and the player list are still truthful. */
    private val beforeStart: () -> Unit = {},
) {
    private val handler = Handler(Looper.getMainLooper())
    private val stream = BassKeepAlive()
    private val state = KeeperState(clock)
    private var startedAtMs = 0L
    private var released = false
    private val recheck = Runnable { evaluate() }

    /** The keep-alive plays now. */
    val running: Boolean get() = stream.isRunning

    /** How long it plays, null when it does not. */
    fun runningMs(): Long? = if (stream.isRunning) clock() - startedAtMs else null

    fun setEnabled(value: Boolean) {
        if (released || state.enabled == value) return
        state.setEnabled(value)
        evaluate()
    }

    /** A navigation or EV trip ([source]) begins or ends. */
    fun setTripActive(source: String, active: Boolean) {
        if (released) return
        state.setTripActive(source, active)
        evaluate()
    }

    /** A prompt extends the keep-alive: it runs until [endPrompt] (and, with the setting on, [AudioPathPolicy.PROMPT_HOLD_MS] more). */
    fun holdForPrompt() {
        if (released) return
        state.holdAfterPrompt()
        evaluate()
    }

    /** A burst of prompts is over: nothing needs the primer any more. */
    fun endPrompt() {
        if (released) return
        state.endPrompt()
        evaluate()
    }

    /** Starts the keep-alive now whatever the policy says (a prompt that has to wait for the path); it plays until [endPrompt]. */
    fun ensureRunning(): Boolean {
        if (released) return false
        state.beginPrompt()
        evaluate()
        return stream.isRunning
    }

    /** Position of the stream in bytes for a [PathReadiness], 0 when it does not run. */
    fun positionBytes(): Long = stream.positionBytes()

    fun newReadiness(): PathReadiness = PathReadiness(BassKeepAlive.BYTES_PER_MS)

    private fun evaluate() {
        handler.removeCallbacks(recheck)
        val d = state.decide()
        if (d.keepAlive && !stream.isRunning) {
            beforeStart()
            if (stream.start()) {
                startedAtMs = clock()
                onEvent("keeper start (trip=${state.tripActive} enabled=${state.enabled} prompt=${state.promptActive})")
            } else {
                onEvent("keeper start FAILED")
            }
        } else if (!d.keepAlive && stream.isRunning) {
            stream.stop()
            onEvent("keeper stop")
        }
        d.recheckInMs?.let { handler.postDelayed(recheck, it + 20L) }
    }

    fun release() {
        if (released) return
        released = true
        handler.removeCallbacks(recheck)
        if (stream.isRunning) {
            stream.stop()
            onEvent("keeper stop (release)")
        }
    }
}
