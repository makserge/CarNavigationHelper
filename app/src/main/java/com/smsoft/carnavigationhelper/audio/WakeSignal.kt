package com.smsoft.carnavigationhelper.audio

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * The pre-roll that wakes the audio path before a prompt (pure, unit-tested): faint broadband noise at [NOISE_DB]
 * (RMS, dB full scale) with a raised-cosine fade at its start and end, a short silent guard before the first word, plus
 * the dither of the keep-alive ([KeepAliveSignal]).
 *
 * Why not silence: exact zeros and the keep-alive dither at -72 dBFS keep Android's output running, but an adapter, a
 * head unit or an amplifier that mutes or closes its channel when the LEVEL is too low sleeps through both and wakes
 * only with the first word, which is then lost.
 *
 * Why not a low tone (the previous 25 Hz sine): level detectors of such paths and the coupling stages in front of them
 * work above a few tens of Hz, so a 25 Hz tone is attenuated or filtered away exactly where it should be detected, a
 * speaker that does reproduce it makes a faint thump with the fades, and a head unit with loudness/AGC reacts to it
 * with a gain change that is still on when the words come. Broadband noise has energy in every band any detector
 * looks at, has no DC and no pitch, and at this level (-44 dBFS, 30 dB under the speech) it is a hiss that road noise
 * masks. The guard keeps the last [GUARD_MS] before the words free of it, so it neither masks the first consonant nor
 * leaves the path with a gain change that is still settling.
 */
object WakeSignal {
    /** RMS level of the noise, dB full scale (uniform noise: peak is sqrt(3) times the RMS, -39 dBFS). */
    const val NOISE_DB = -44.0

    /** Fade in and fade out of the noise (shortened for a pre-roll that is short). */
    const val FADE_MS = 80

    /** Silence (dither only) right before the first word. */
    const val GUARD_MS = 40

    /** The noise is never written higher than this (linear), however low the volume of its stream is ([gainFor]). */
    const val MAX_PEAK = 0.5

    /** RMS of the noise as a linear factor of full scale. */
    val noiseRms: Double get() = 10.0.pow(NOISE_DB / 20.0)

    /** Largest absolute sample of the noise (linear). */
    val noisePeak: Double get() = noiseRms * sqrt(3.0)

    /**
     * The factor for noise that is played in a stream with the volume [streamVolume] (0..1, the "voice volume" setting
     * of the prompt stream): the noise leaves the output at [NOISE_DB] whatever that volume is, as long as the samples
     * stay below [MAX_PEAK] (down to a volume of about 6 %).
     */
    fun gainFor(streamVolume: Float): Float {
        if (streamVolume.isNaN() || streamVolume <= 0f) return 1f
        return (1.0 / streamVolume).coerceIn(1.0, MAX_PEAK / noisePeak).toFloat()
    }

    // Deterministic uniform noise in -1..1 (xorshift64*)
    private class Noise(seed: Long = 0x9E3779B97F4A7C15uL.toLong()) {
        private var state = seed
        fun next(): Double {
            var x = state
            x = x xor (x ushr 12)
            x = x xor (x shl 25)
            x = x xor (x ushr 27)
            state = x
            return ((x * 2685821657736338717L) ushr 11).toDouble() / (1L shl 52).toDouble() - 1.0
        }
    }

    /**
     * Writes [count] mono samples at [sampleRate] into [out] from [offset]: the whole pre-roll in one call. The noise
     * is multiplied by [gain] ([gainFor]); the dither is not.
     */
    fun fill(
        out: FloatArray,
        offset: Int,
        count: Int,
        sampleRate: Int,
        gain: Float = 1f,
        dither: KeepAliveSignal = KeepAliveSignal(),
    ) {
        val n = min(count, out.size - offset)
        if (n <= 0 || sampleRate <= 0) return
        dither.fill(out, offset, n)
        val guard = min(GUARD_MS * sampleRate / 1000, n / 4)
        val body = n - guard
        val fade = min(body / 2, FADE_MS * sampleRate / 1000)
        val amp = noisePeak * gain
        val noise = Noise()
        for (i in 0 until body) {
            val edge = min(i, body - 1 - i)
            val envelope = if (edge >= fade) 1.0 else 0.5 - 0.5 * cos(PI * edge / fade)
            out[offset + i] += (amp * envelope * noise.next()).toFloat()
        }
    }

    /**
     * Fills [buffer] (16 bit, [channels] interleaved, the same noise on each) with the noise and the dither for a track
     * that plays it in a loop: the primer of the system voice. No fades and no guard: it plays until the engine starts.
     * Noise has no period, so the loop seam is just more noise.
     */
    fun fillLoopPcm16(buffer: ShortArray, channels: Int, sampleRate: Int, dither: KeepAliveSignal = KeepAliveSignal()) {
        if (channels <= 0 || sampleRate <= 0) return
        dither.fillPcm16(buffer)
        val amp = noisePeak * 32767.0
        val noise = Noise()
        for (frame in 0 until buffer.size / channels) {
            val v = (amp * noise.next()).roundToInt()
            for (c in 0 until channels) {
                val i = frame * channels + c
                buffer[i] = (buffer[i] + v).coerceIn(-32768, 32767).toShort()
            }
        }
    }
}
