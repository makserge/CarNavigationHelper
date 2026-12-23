package com.smsoft.carnavigationhelper.nav

import android.media.AudioFormat
import android.media.AudioTrack
import android.os.Process
import android.os.SystemClock
import com.smsoft.carnavigationhelper.audio.KeepAliveSignal

/**
 * EXPERIMENT (setting off by default): an inaudible stream (the dither of [KeepAliveSignal], -72 dBFS or, as a test,
 * -50 dBFS) on the same AudioTrack attributes as the prompts (navigation guidance, speech), played during a navigation or
 * EV trip. The other keep-alive ([AudioPathKeeper]) plays on the media usage of the BASS output; the head unit may handle
 * the guidance channel apart from it, so a prompt after a long pause meets a channel that has to open and ramp first.
 * This stream keeps that channel open. It may also make the head unit treat the guidance channel as always in use (it
 * may duck the music all the time): that is what the drive has to show.
 *
 * It must not die silently (a test that cannot tell "alive" from "dead" proves nothing): start, stop, every write error,
 * every restart and a proof-of-life line about once a minute (playback head position and underruns) go to [onEvent]
 * (the audio diagnostics log); [status] is the short form for the per-prompt line (`ka=`). A failed track is built again
 * after [KeepAliveRetry.RETRY_MS], up to [KeepAliveRetry.MAX_FAILURES] times in a row, then it reports "gave up" and stops.
 * Main thread to start and stop; the writer thread is its own.
 */
class GuidanceKeepAlive(
    private val onEvent: (String) -> Unit = {},
    private val levelDb: () -> Double = { KeepAliveSignal.DEFAULT_LEVEL_DB },
) {
    @Volatile
    private var running = false
    @Volatile
    private var generation = 0
    @Volatile
    private var current = "off"

    val isRunning: Boolean get() = running

    /** "off", "starting", "alive", "restarting" or "dead(reason)": for the per-prompt line. */
    val status: String get() = current

    fun start() {
        if (running) return
        running = true
        current = "starting"
        val gen = ++generation
        val level = levelDb()
        val t = Thread({ loop(gen, level) }, "GuidanceKeepAlive")
        t.isDaemon = true
        t.start()
        onEvent("guidance keep-alive start level=${level}dBFS")
    }

    fun stop() {
        if (!running) return
        running = false
        generation++
        current = "off"
        onEvent("guidance keep-alive stop")
    }

    private fun alive(gen: Int) = running && generation == gen

    private fun loop(gen: Int, level: Double) {
        try {
            Process.setThreadPriority(Process.THREAD_PRIORITY_AUDIO)
        } catch (_: Exception) {
        }
        val signal = KeepAliveSignal(levelDb = level)
        val block = ShortArray(RATE / 10)
        var failures = 0
        while (alive(gen)) {
            val track = build()
            var error: String? = null
            var startedMs = 0L
            if (track == null) {
                error = "track not built"
            } else {
                startedMs = SystemClock.elapsedRealtime()
                var lastAliveMs = startedMs
                try {
                    track.play()
                    current = "alive"
                    while (alive(gen)) {
                        signal.fillPcm16(block)
                        val r = track.write(block, 0, block.size, AudioTrack.WRITE_BLOCKING)
                        if (r < 0) {
                            error = "write error $r"
                            break
                        }
                        val now = SystemClock.elapsedRealtime()
                        if (now - lastAliveMs >= ALIVE_EVERY_MS) {
                            lastAliveMs = now
                            onEvent("guidance keep-alive alive ${(now - startedMs) / 1000}s head=${head(track)} underruns=${underruns(track)}")
                        }
                    }
                } catch (e: Throwable) {
                    error = e.toString()
                } finally {
                    if (error != null) error += " (head=${head(track)} underruns=${underruns(track)})"
                    runCatching { track.stop() }
                    runCatching { track.release() }
                }
            }
            if (!alive(gen)) break
            val ranMs = if (startedMs == 0L) 0L else SystemClock.elapsedRealtime() - startedMs
            failures = KeepAliveRetry.failuresAfter(failures, ranMs)
            if (KeepAliveRetry.giveUp(failures)) {
                onEvent("guidance keep-alive gave up: $error ($failures failures in a row)")
                current = "dead($error)"
                if (generation == gen) running = false
                return
            }
            current = "restarting"
            onEvent("guidance keep-alive DIED after ${ranMs / 1000}s: $error; restart $failures/${KeepAliveRetry.MAX_FAILURES} in ${KeepAliveRetry.RETRY_MS}ms")
            try {
                Thread.sleep(KeepAliveRetry.RETRY_MS)
            } catch (_: InterruptedException) {
                return
            }
        }
    }

    private fun build(): AudioTrack? {
        val built = try {
            val min = AudioTrack.getMinBufferSize(RATE, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT)
            AudioTrack.Builder()
                .setAudioAttributes(AudioTrackPromptSink.ATTRIBUTES)
                .setAudioFormat(
                    AudioFormat.Builder().setEncoding(AudioFormat.ENCODING_PCM_16BIT).setSampleRate(RATE)
                        .setChannelMask(AudioFormat.CHANNEL_OUT_MONO).build(),
                )
                .setTransferMode(AudioTrack.MODE_STREAM)
                .setBufferSizeInBytes(maxOf(min * 2, RATE / 5 * 2))
                .build()
        } catch (e: Throwable) {
            onEvent("guidance keep-alive FAILED: $e")
            return null
        }
        if (built.state != AudioTrack.STATE_INITIALIZED) {
            runCatching { built.release() }
            onEvent("guidance keep-alive FAILED: track not initialised")
            return null
        }
        return built
    }

    private fun head(t: AudioTrack): String = try {
        (t.playbackHeadPosition.toLong() and 0xFFFFFFFFL).toString()
    } catch (_: Throwable) {
        "?"
    }

    private fun underruns(t: AudioTrack): String = try {
        t.underrunCount.toString()
    } catch (_: Throwable) {
        "?"
    }

    private companion object {
        const val RATE = 24_000
        const val ALIVE_EVERY_MS = 60_000L
    }
}

/** Restart rule of [GuidanceKeepAlive] (pure, unit-tested). */
object KeepAliveRetry {
    const val RETRY_MS = 2_000L
    const val MAX_FAILURES = 5

    /** A track that played for this long counts as healthy: the failures in a row start again. */
    const val HEALTHY_MS = 10_000L

    fun failuresAfter(previous: Int, ranMs: Long): Int = if (ranMs >= HEALTHY_MS) 1 else previous + 1

    fun giveUp(failures: Int): Boolean = failures > MAX_FAILURES
}
