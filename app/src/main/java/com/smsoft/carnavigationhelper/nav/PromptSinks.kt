package com.smsoft.carnavigationhelper.nav

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.os.Handler
import android.os.Process
import android.util.Log
import com.un4seen.bass.BASS
import com.un4seen.bass.BassPromptPlayer
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * One prompt as an [AudioTrack] in MODE_STREAM on the navigation guidance usage with speech content, the attributes a
 * navigation app plays its voice with. The samples (lead-in and voice gain are in them already, the voice volume
 * setting is the track volume) are written by a worker thread with blocking writes; the end is the playback head
 * reaching the last frame. A cut fades the track out (a few ms) before it is paused and flushed. The track is released
 * on the worker thread, always, whatever ended the prompt. Not unit-tested (Android): the pure parts are
 * [NavTrackFormat] and [PromptPlayer].
 */
class AudioTrackPromptSink : PromptSink {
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
                    playing = true
                    if (paused) t.pause()
                }
                if (r == 0 && !cancelled) Thread.sleep(5)
            }
            if (error == null && !cancelled) {
                if (!playing) {
                    playStarted = true
                    t.play()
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
        // A cut fades the track out first: its release waits for that
        if (cancelled) fadeDone?.await(FADE_WAIT_MS, TimeUnit.MILLISECONDS)
        releaseTrack(t)
        if (cancelled) return
        if (error != null) listener.onError(error, played) else listener.onCompleted()
    }

    private fun headFrames(t: AudioTrack): Long = try {
        t.playbackHeadPosition.toLong() and 0xFFFFFFFFL
    } catch (_: Exception) {
        0L
    }

    private fun releaseTrack(t: AudioTrack) {
        if (released) return
        released = true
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
        } catch (_: Exception) {
        }
    }

    override fun positionFrames(): Long {
        val t = track ?: return -1L
        if (released) return -1L
        val head = headFrames(t)
        // The worker released the track meanwhile (the prompt ended by itself): no position
        if (released) return -1L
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

        /** The attributes of the prompts: a navigation app's voice (Waze plays this way). */
        val ATTRIBUTES: AudioAttributes = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_ASSISTANCE_NAVIGATION_GUIDANCE)
            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
            .build()
    }
}

/** One prompt as a push stream of the app's BASS output (media usage, mixed with the music): the old output. */
class BassPromptSink(private val player: BassPromptPlayer, private val handler: Handler) : PromptSink {
    override val mode = PromptOutputMode.BASS

    private var handle = 0
    private var started: Int? = null
    override val startedBefore: Int? get() = started

    override fun start(samples: FloatArray, sampleRate: Int, volume: Float, listener: PromptSink.Listener): Boolean {
        handle = player.play(samples, sampleRate, volume) { listener.onCompleted() }
        started = if (handle != 0) player.startedBeforeLastPlay else null
        return handle != 0
    }

    // The old output never paused a prompt
    override fun pause() {
        if (handle != 0) BASS.BASS_ChannelPause(handle)
    }

    override fun resume() {
        if (handle != 0) BASS.BASS_ChannelPlay(handle, false)
    }

    override fun setVolume(volume: Float) {
        if (handle != 0) BASS.BASS_ChannelSetAttribute(handle, BASS.BASS_ATTRIB_VOL, volume.coerceIn(0f, 1f))
    }

    // BASS counts bytes of the mono float stream
    override fun positionFrames(): Long {
        if (handle == 0) return -1L
        val bytes = BASS.BASS_ChannelGetPosition(handle, BASS.BASS_POS_BYTE)
        return if (bytes < 0) -1L else bytes / 4
    }

    override fun cancel(fadeMs: Int) {
        val h = handle
        handle = 0
        if (h == 0) return
        if (!player.fadeOut(h, fadeMs)) {
            player.free(h)
            return
        }
        handler.postDelayed({ player.free(h) }, fadeMs + FREE_EXTRA_MS)
    }

    override fun release() {
        val h = handle
        handle = 0
        if (h != 0) player.free(h)
    }

    private companion object {
        const val FREE_EXTRA_MS = 30L
    }
}
