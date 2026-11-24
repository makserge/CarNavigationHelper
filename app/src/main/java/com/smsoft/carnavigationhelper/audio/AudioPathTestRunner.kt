package com.smsoft.carnavigationhelper.audio

import android.content.Context
import com.smsoft.carnavigationhelper.diag.AnnounceDiag
import com.smsoft.carnavigationhelper.diag.AnnounceDiagLog
import com.un4seen.bass.BassKeepAlive
import com.un4seen.bass.BassPromptPlayer
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Runs the "audio path test" from Settings: waits the chosen idle time (nothing of the test plays, or only the
 * keep-alive when [withKeeper]), then plays the beeps of [PathTestPlan] at once, with no lead-in. How many of the 10
 * beeps the user hears tells how much of the start the audio path loses. The run is written to the diagnostics log.
 * Do not run it during a navigation: the keep-alive of the trip would hold the path awake in both variants.
 */
class AudioPathTestRunner(context: Context) {
    private val diag = AnnounceDiagLog.get(context)

    sealed interface Status {
        data class Waiting(val secondsLeft: Int) : Status
        object Playing : Status
        object Done : Status
        object Failed : Status
    }

    suspend fun run(idleMs: Long, withKeeper: Boolean, onStatus: (Status) -> Unit) {
        val player = BassPromptPlayer()
        val keeper = BassKeepAlive()
        var started: Int? = null
        try {
            if (!player.ensureOutput()) {
                onStatus(Status.Failed)
                return
            }
            if (withKeeper && !keeper.start()) {
                onStatus(Status.Failed)
                return
            }
            var left = idleMs
            while (left > 0) {
                onStatus(Status.Waiting(((left + 999) / 1000).toInt()))
                val step = minOf(left, 1000L)
                delay(step)
                left -= step
            }
            onStatus(Status.Playing)
            val done = CompletableDeferred<Unit>()
            val rate = SAMPLE_RATE
            val handle = player.play(PathTestPlan.render(rate), rate, 1f) { done.complete(Unit) }
            started = player.startedBeforeLastPlay
            if (handle == 0) {
                onStatus(Status.Failed)
                return
            }
            withTimeoutOrNull(PathTestPlan.totalMs() + 2000L) { done.await() }
            player.free(handle)
            diag.write(AnnounceDiag.pathTest(diag.timeText(), idleMs, withKeeper, started, diag.devicesText()))
            onStatus(Status.Done)
        } finally {
            keeper.stop()
            player.release()
        }
    }

    private companion object {
        const val SAMPLE_RATE = 44100
    }
}
