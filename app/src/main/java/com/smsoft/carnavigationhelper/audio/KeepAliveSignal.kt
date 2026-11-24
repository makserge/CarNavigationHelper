package com.smsoft.carnavigationhelper.audio

import kotlin.math.abs
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * The signal of the permanent keep-alive stream that holds the audio path awake (pure, unit-tested): either exact
 * zeros, or TPDF dither at [levelDb] (RMS, dB full scale). Zeros keep Android's side running, but an adapter, a head
 * unit or an amplifier that detects activity by level treats them as "no audio" and wakes only with the first word;
 * the dither is non-zero, yet far below anything audible in a car (default -72 dBFS, about 1 LSB of a 12-bit signal).
 *
 * TPDF = difference of two uniform numbers: peak is [peak] = rms * sqrt(6) (about 6e-4 at -72 dBFS), so it never clips
 * and the mean is 0. The generator is deterministic (xorshift64*) for a given seed. Not thread safe: one reader.
 */
class KeepAliveSignal(
    val levelDb: Double = DEFAULT_LEVEL_DB,
    val mode: Mode = Mode.DITHER,
    seed: Long = DEFAULT_SEED,
) {
    enum class Mode { ZEROS, DITHER }

    private var state: Long = if (seed == 0L) DEFAULT_SEED else seed

    /** RMS of the dither as a linear factor of full scale. */
    val rms: Double get() = 10.0.pow(levelDb / 20.0)

    /** The largest absolute value the dither can have (linear). */
    val peak: Double get() = rms * sqrt(6.0)

    private fun nextUnit(): Double {
        var x = state
        x = x xor (x ushr 12)
        x = x xor (x shl 25)
        x = x xor (x ushr 27)
        state = x
        val r = (x * 2685821657736338717L) ushr 11
        return r.toDouble() / (1L shl 53).toDouble()
    }

    private fun nextTpdf(): Double = (nextUnit() - nextUnit()) * peak

    /** Fills [count] float samples from [offset] (interleaved channels are filled independently). */
    fun fill(buffer: FloatArray, offset: Int = 0, count: Int = buffer.size - offset) {
        val end = (offset + count).coerceAtMost(buffer.size)
        if (mode == Mode.ZEROS) {
            for (i in offset until end) buffer[i] = 0f
        } else {
            for (i in offset until end) buffer[i] = nextTpdf().toFloat()
        }
    }

    /** Fills [count] 16-bit samples (rounded; at -72 dBFS the dither is about +-20 steps). */
    fun fillPcm16(buffer: ShortArray, offset: Int = 0, count: Int = buffer.size - offset) {
        val end = (offset + count).coerceAtMost(buffer.size)
        for (i in offset until end) {
            buffer[i] = if (mode == Mode.ZEROS) 0 else (nextTpdf() * 32767.0).roundToInt().coerceIn(-32768, 32767).toShort()
        }
    }

    companion object {
        /**
         * The level of the dither: a constant, not a setting. Unchanged at -72 dBFS: there is no evidence from the box
         * yet for another value. Robustness note: the signal is generated before the Android media volume, an A2DP/adapter
         * codec and the 16-bit HAL, so at a low volume index (+-20 steps of 16 bit fall below half a step) or with a
         * perceptual codec it can arrive as exact zeros; then only the "awake" part of the keep-alive works, not a level
         * gate. For a diagnostics build only: `BassKeepAlive(KeepAliveSignal(levelDb = -60.0))` (or -84) changes the level
         * of the keep-alive, [Mode.ZEROS] sends zeros; nothing in the app selects them.
         */
        const val DEFAULT_LEVEL_DB = -72.0
        const val DEFAULT_SEED = 0x2545F4914F6CDD1DL

        /** The largest absolute sample of a buffer (test helper and sanity check). */
        fun peakOf(buffer: FloatArray): Float {
            var p = 0f
            for (v in buffer) p = maxOf(p, abs(v))
            return p
        }
    }
}
