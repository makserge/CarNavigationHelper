package com.smsoft.carnavigationhelper.nav

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.media.audiofx.LoudnessEnhancer
import android.os.Process
import android.util.Log
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * One prompt as an [AudioTrack] in MODE_STREAM on the navigation guidance usage with speech content, the attributes a
 * navigation app plays its voice with. The samples (lead-in and voice gain are in them already, the voice volume
 * setting is the track volume) are written by a worker thread with blocking writes; the end is the playback head
 * reaching the last frame. A cut fades the track out (a few ms) before it is paused and flushed. The track is released
 * on the worker thread, always, whatever ended the prompt. Not unit-tested (Android): the pure parts are
 * [NavTrackFormat] and [PromptPlayer]. The only output of the prompts (the BASS push stream that
 * was the other one until 2026-12-08 is gone).
 */
class AudioTrackPromptSink(private val useEnhancer: Boolean = true) : PromptSink {
    override val mode = PromptOutputMode.NAV

    private var track: AudioTrack? = null
    private var worker: Thread? = null
    @Volatile
    private var cancelled = false
    @Volatile
    private var paused = false
    @Volatile
    private var released = false
    @Volatile
    private var playStarted = false
    private var enhancer: LoudnessEnhancer? = null
    // What became of the loudness boost of this prompt (for the per-prompt log line)
    @Volatile
    private var boost: String? = null
    override val boostInfo: String? get() = boost
    @Volatile
    private var routed: String? = null
    override val routedDevice: String? get() = routed
    // Test fields of the per-prompt line: play() to the first moved playback head, the effect state again after
    // [ENH2_AFTER_MS], underruns of the track (last value before release)
    @Volatile
    private var playedAtMs = 0L
    @Volatile
    private var firstMoveMs = 0L
    @Volatile
    private var enhAfter: String? = null
    @Volatile
    private var underrunCount = -1
    override val startLagMs: Long? get() = if (playedAtMs != 0L && firstMoveMs != 0L) firstMoveMs - playedAtMs else null
    override val enhancerLater: String? get() = enhAfter
    override val underruns: Int? get() = underrunCount.takeIf { it >= 0 }
    private var fadeDone: CountDownLatch? = null
    @Volatile
    private var volume = 1f
    private var sampleRate = 0
    private var totalFrames = 0

    override fun start(samples: FloatArray, sampleRate: Int, volume: Float, listener: PromptSink.Listener): Boolean {
        if (samples.isEmpty() || sampleRate <= 0) return false
        val (built, float) = build(sampleRate) ?: return false
        this.track = built.first
        this.sampleRate = sampleRate
        this.totalFrames = samples.size
        this.volume = volume.coerceIn(0f, 1f)
        try {
            built.first.setVolume(this.volume)
        } catch (_: Exception) {
        }
        if (useEnhancer) attachEnhancer(built.first, this.volume, sampleRate) else boost = "samples"
        val slice = NavTrackFormat.sliceFrames(built.second, if (float) 4 else 2)
        val thread = Thread({ run(built.first, samples, float, slice, listener) }, "PromptTrack")
        worker = thread
        try {
            thread.start()
        } catch (e: Throwable) {
            worker = null
            releaseTrack(built.first)
            return false
        }
        return true
    }

    // Float first, 16 bit when the device refuses it. Null when no track can be made
    private fun build(rate: Int): Pair<Pair<AudioTrack, Int>, Boolean>? {
        for (float in booleanArrayOf(true, false)) {
            val encoding = if (float) AudioFormat.ENCODING_PCM_FLOAT else AudioFormat.ENCODING_PCM_16BIT
            val bytesPerFrame = if (float) 4 else 2
            var made: AudioTrack? = null
            try {
                val min = AudioTrack.getMinBufferSize(rate, AudioFormat.CHANNEL_OUT_MONO, encoding)
                val buffer = NavTrackFormat.bufferBytes(min, rate, bytesPerFrame)
                val t = AudioTrack.Builder()
                    .setAudioAttributes(ATTRIBUTES)
                    .setAudioFormat(
                        AudioFormat.Builder()
                            .setEncoding(encoding)
                            .setSampleRate(rate)
                            .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                            .build(),
                    )
                    .setTransferMode(AudioTrack.MODE_STREAM)
                    .setBufferSizeInBytes(buffer)
                    .build()
                made = t
                if (t.state != AudioTrack.STATE_INITIALIZED) {
                    t.release()
                    made = null
                    Log.w(TAG, "AudioTrack not initialised ($encoding)")
                    continue
                }
                return Pair(Pair(t, buffer), float)
            } catch (e: Exception) {
                Log.w(TAG, "AudioTrack ($encoding) not available: $e")
                try {
                    made?.release()
                } catch (_: Exception) {
                }
            }
        }
        return null
    }

    private fun run(t: AudioTrack, samples: FloatArray, float: Boolean, slice: Int, listener: PromptSink.Listener) {
        try {
            Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
        } catch (_: Exception) {
        }
        var error: String? = null
        var written = 0
        try {
            val shorts = if (float) null else ShortArray(slice)
            // The first slices go in before play(): the track starts with data at hand
            var playing = false
            while (written < samples.size && !cancelled) {
                val n = minOf(slice, samples.size - written)
                val r = if (float) {
                    t.write(samples, written, n, AudioTrack.WRITE_BLOCKING)
                } else {
                    NavTrackFormat.toPcm16(samples, written, n, shorts!!)
                    t.write(shorts, 0, n, AudioTrack.WRITE_BLOCKING)
                }
                if (r < 0) {
                    error = "write error $r"
                    break
                }
                written += r
                if (!playing && !cancelled && (written >= slice * PRIME_SLICES || written >= samples.size)) {
                    playStarted = true
                    t.play()
                    playedAtMs = android.os.SystemClock.elapsedRealtime()
                    playing = true
                    noteRouting(t)
                    if (paused) t.pause()
                }
                if (r == 0 && !cancelled) Thread.sleep(5)
            }
            if (error == null && !cancelled) {
                if (!playing) {
                    playStarted = true
                    t.play()
                    playedAtMs = android.os.SystemClock.elapsedRealtime()
                    if (paused) t.pause()
                }
                // The rest of the buffer plays out; the playback head reaching the last frame is the end
                t.stop()
                val deadline = System.nanoTime() + (samples.size * 1000L / sampleRate + DRAIN_EXTRA_MS) * 1_000_000L
                while (!cancelled && headFrames(t) < samples.size && System.nanoTime() < deadline) Thread.sleep(POLL_MS)
            }
        } catch (e: Exception) {
            if (!cancelled) error = e.toString()
        }
        val played = if (error != null) headFrames(t) else 0L
        noteUnderruns(t)
        // A cut fades the track out first: its release waits for that
        if (cancelled) fadeDone?.await(FADE_WAIT_MS, TimeUnit.MILLISECONDS)
        releaseTrack(t)
        if (cancelled) return
        if (error != null) listener.onError(error, played) else listener.onCompleted()
    }

    // The device Android routed the track to (the box may send the guidance usage to another output than the media)
    private fun noteRouting(t: AudioTrack) {
        routed = try {
            t.routedDevice?.let { com.smsoft.carnavigationhelper.diag.AnnounceDiag.deviceTypeName(it.type) }
        } catch (_: Exception) {
            null
        }
    }

    private fun noteUnderruns(t: AudioTrack) {
        try {
            if (!released) underrunCount = t.underrunCount
        } catch (_: Throwable) {
        }
    }

    // Polled by the diagnostics (positionFrames): the first moved head and, a moment after play(), the effect state again
    private fun notePoll(t: AudioTrack, head: Long) {
        val now = android.os.SystemClock.elapsedRealtime()
        if (playedAtMs == 0L) return
        if (firstMoveMs == 0L && head > 0) firstMoveMs = now
        if (enhAfter == null && now - playedAtMs >= ENH2_AFTER_MS) {
            val e = enhancer
            enhAfter = when {
                !useEnhancer -> "samples"
                e == null -> "none"
                released -> null
                else -> try {
                    "enabled=${e.enabled},control=${e.hasControl()}"
                } catch (x: Throwable) {
                    "error"
                }
            }
        }
        noteUnderruns(t)
    }

    private fun headFrames(t: AudioTrack): Long = try {
        t.playbackHeadPosition.toLong() and 0xFFFFFFFFL
    } catch (_: Exception) {
        0L
    }

    // +6 dB at the top of the volume setting on this track's session only (the music is another session). Whether it
    // attached is logged (adb logcat -s PromptTrack) and goes into the prompt's AnnounceAudio line ([boostInfo])
    private fun attachEnhancer(t: AudioTrack, vol: Float, rate: Int) {
        val mb = PromptLevel.boostMb(vol)
        try {
            val e = LoudnessEnhancer(t.audioSessionId)
            e.setTargetGain(mb)
            e.enabled = true
            enhancer = e
            boost = if (e.enabled) "on(+${mb}mB)" else "off"
            Log.i(TAG, "LoudnessEnhancer attached: enabled=${e.enabled} gain=+${mb}mB session=${t.audioSessionId} rate=${rate}Hz")
        } catch (e: Throwable) {
            boost = "failed"
            Log.w(TAG, "LoudnessEnhancer NOT attached (the prompt plays without the +${mb}mB boost): $e")
        }
    }

    private fun releaseTrack(t: AudioTrack) {
        if (released) return
        released = true
        try {
            enhancer?.release()
        } catch (_: Exception) {
        }
        try {
            t.release()
        } catch (_: Exception) {
        }
    }

    override fun pause() {
        paused = true
        try {
            track?.takeIf { !released }?.pause()
        } catch (_: Exception) {
        }
    }

    override fun resume() {
        paused = false
        try {
            track?.takeIf { !released && playStarted }?.play()
        } catch (_: Exception) {
        }
    }

    override fun setVolume(volume: Float) {
        this.volume = volume.coerceIn(0f, 1f)
        try {
            track?.takeIf { !released }?.setVolume(this.volume)
            enhancer?.takeIf { !released }?.setTargetGain(PromptLevel.boostMb(this.volume))
        } catch (_: Exception) {
        }
    }

    override fun positionFrames(): Long {
        val t = track ?: return -1L
        if (released) return -1L
        val head = headFrames(t)
        // The worker released the track meanwhile (the prompt ended by itself): no position
        if (released) return -1L
        notePoll(t, head)
        return head.coerceAtMost(totalFrames.toLong())
    }

    override fun cancel(fadeMs: Int) {
        if (cancelled) return
        val t = track
        if (t == null || worker == null) {
            cancelled = true
            return
        }
        val latch = CountDownLatch(1)
        fadeDone = latch
        cancelled = true
        // The fade and the cut run on their own thread: the caller (main thread) does not wait for them
        Thread({
            try {
                val steps = (fadeMs / FADE_STEP_MS).coerceIn(0, 10)
                val from = volume
                for (i in 1..steps) {
                    if (released) break
                    t.setVolume(from * (1f - i / steps.toFloat()))
                    Thread.sleep(FADE_STEP_MS.toLong())
                }
                if (!released) {
                    t.pause()
                    t.flush()
                }
            } catch (_: Exception) {
            } finally {
                latch.countDown()
            }
        }, "PromptTrackCut").start()
    }

    override fun release() {
        // After the end of the prompt the worker has released the track; a track that never got a worker goes here
        if (worker == null) track?.let { releaseTrack(it) }
    }

    companion object {
        private const val TAG = "PromptTrack"
        // play() starts after this many slices are in the buffer (half of it)
        private const val PRIME_SLICES = 2
        private const val POLL_MS = 10L
        private const val DRAIN_EXTRA_MS = 1500L
        private const val FADE_STEP_MS = 10
        private const val FADE_WAIT_MS = 300L
        private const val ENH2_AFTER_MS = 300L

        /** The attributes of the prompts: a navigation app's voice (Waze plays this way). */
        val ATTRIBUTES: AudioAttributes = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_ASSISTANCE_NAVIGATION_GUIDANCE)
            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
            .build()
    }
}
