// Written from SPEC.md and public standards (W3C Web Audio API AnalyserNode, ISO 266 / IEC 61260-1 third-octave
// bands, MIDI note tuning); no third-party code.
package com.smsoft.carnavigationhelper.viz

import kotlin.math.pow

/**
 * Band levels and peak markers of the music, advanced once per drawn frame. Not thread safe (UI thread only).
 * The arrays may be replaced when [count] changes, so read them fresh every frame.
 */
class Spectrum(private val source: PcmSource) {
    private val analyser = AnalyserNode(FFT_SIZE).also { it.smoothingTimeConstant = SMOOTHING }
    private val samples = FloatArray(FFT_SIZE)
    private val db = FloatArray(analyser.frequencyBinCount)
    private var table = BandTable(44100, FFT_SIZE)
    private var hold = FloatArray(table.count)

    var count: Int = table.count
        private set
    var value: FloatArray = FloatArray(count)
        private set
    var peak: FloatArray = FloatArray(count)
        private set
    var playing: Boolean = false
        private set

    fun frame(dt: Float, heightDp: Float) {
        val rate = source.read(samples, FFT_SIZE)
        playing = rate > 0
        if (!playing) samples.fill(0f)
        analyser.smoothingTimeConstant = smoothingFor(dt)
        if (playing && rate != table.sampleRate) rebuild(rate)
        analyser.getFloatFrequencyData(samples, db)
        for (i in 0 until count) {
            val v = levelToUnit(table.levelDb(db, i))
            value[i] = v
            advancePeak(peak, hold, i, v, dt, heightDp)
        }
    }

    /** Lower and upper edge in Hz of every band of the current table (replaced when the band count changes). */
    val bandLower: DoubleArray get() = table.lower
    val bandUpper: DoubleArray get() = table.upper

    fun isIdle(): Boolean {
        if (playing) return false
        for (i in 0 until count) {
            if (value[i] > IDLE_LEVEL || peak[i] != 0f) return false
        }
        return true
    }

    private fun rebuild(rate: Int) {
        val t = BandTable(rate, FFT_SIZE)
        if (t.count != count) {
            count = t.count
            value = FloatArray(count)
            peak = FloatArray(count)
            hold = FloatArray(count)
        }
        table = t
    }

    companion object {
        const val FFT_SIZE = 8192
        const val SMOOTHING = 0.7f
        const val SMOOTHING_FPS = 60f
        const val MIN_DB = -85f
        const val MAX_DB = -25f
        const val HOLD_SECONDS = 0.5f
        const val GRAVITY_DP = 3800f
        const val IDLE_LEVEL = 0.002f

        /**
         * The analyser smooths once per call. SMOOTHING is the value for a frame of 1/60 s; this keeps the bars
         * as quick in time at any frame rate.
         */
        internal fun smoothingFor(dt: Float): Float =
            if (dt > 0f) SMOOTHING.toDouble().pow(dt * SMOOTHING_FPS.toDouble()).toFloat() else SMOOTHING

        /** dB to 0..1 over the MIN_DB .. MAX_DB range; NaN and -infinity give 0. */
        internal fun levelToUnit(d: Float): Float {
            if (d.isNaN()) return 0f
            return ((d - MIN_DB) / (MAX_DB - MIN_DB)).coerceIn(0f, 1f)
        }

        /**
         * One frame of the peak marker of band [i]: hold for HOLD_SECONDS, then fall with constant acceleration
         * (GRAVITY_DP in dp/s^2, scaled by the height so the fall looks the same on screen at any size), and
         * never below the new level [v].
         */
        internal fun advancePeak(peak: FloatArray, hold: FloatArray, i: Int, v: Float, dt: Float, heightDp: Float) {
            var p = peak[i]
            var h = hold[i]
            if (p > 0f) {
                h -= dt
                // small tolerance so float rounding of the timer does not start the fall a frame early
                if (h < -1e-5f && heightDp > 0f) p = maxOf(0f, p + h * dt * GRAVITY_DP / heightDp)
            }
            if (v >= p) {
                p = v
                h = HOLD_SECONDS
            }
            peak[i] = p
            hold[i] = h
        }
    }
}
