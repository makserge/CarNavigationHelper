// Written from SPEC.md and public standards (W3C Web Audio API AnalyserNode, ISO 266 / IEC 61260-1 third-octave
// bands, MIDI note tuning); no third-party code.
package com.smsoft.carnavigationhelper.viz

import kotlin.math.floor
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow

/**
 * Third-octave band table for one sample rate: centres on the equal-tempered grid C-1 * 2^(k/3), edges half a band
 * (ratio 2^(1/6)) away, limited to LOW_HZ .. min(HIGH_HZ, fs / 2). For every edge the FFT bin and the position
 * between that bin and the next on a logarithmic frequency axis are precomputed.
 */
internal class BandTable(val sampleRate: Int, val fftSize: Int) {
    val count: Int
    val centre: DoubleArray
    val lower: DoubleArray
    val upper: DoubleArray
    val lowerBin: IntArray
    val upperBin: IntArray
    val lowerPos: FloatArray
    val upperPos: FloatArray

    init {
        val top = min(HIGH_HZ, sampleRate / 2.0)
        var n = 0
        while (centreOf(n) <= top) n++
        var first = 0
        while (centreOf(first) < LOW_HZ) first++
        count = max(0, n - first)
        centre = DoubleArray(count)
        lower = DoubleArray(count)
        upper = DoubleArray(count)
        lowerBin = IntArray(count)
        upperBin = IntArray(count)
        lowerPos = FloatArray(count)
        upperPos = FloatArray(count)
        for (i in 0 until count) {
            val c = centreOf(first + i)
            centre[i] = c
            lower[i] = max(c / HALF_BAND, LOW_HZ)
            upper[i] = min(c * HALF_BAND, top)
            lowerBin[i] = binOf(lower[i])
            upperBin[i] = binOf(upper[i])
            lowerPos[i] = positionOf(lower[i]).toFloat()
            upperPos[i] = positionOf(upper[i]).toFloat()
        }
    }

    private fun binOf(f: Double): Int = floor(f * fftSize / sampleRate).toInt().coerceIn(0, fftSize / 2 - 1)

    private fun positionOf(f: Double): Double {
        val b = binOf(f)
        if (b == 0) return 0.0
        val fb = b.toDouble() * sampleRate / fftSize
        val fn = (b + 1).toDouble() * sampleRate / fftSize
        return (ln(f / fb) / ln(fn / fb)).coerceIn(0.0, 1.0)
    }

    /** Level in dB at an edge: linear in dB between two bins, the fraction on a log frequency axis. */
    private fun edgeDb(db: FloatArray, bin: Int, pos: Float): Float {
        val a = max(db[bin], FLOOR_DB)
        if (bin >= fftSize / 2 - 1) return a
        val b = max(db[bin + 1], FLOOR_DB)
        return a + (b - a) * pos
    }

    /** Loudest of the two edge levels and every bin strictly between the edge bins, in dB. */
    fun levelDb(db: FloatArray, i: Int): Float {
        var best = max(edgeDb(db, lowerBin[i], lowerPos[i]), edgeDb(db, upperBin[i], upperPos[i]))
        for (j in lowerBin[i] + 1 until upperBin[i]) {
            val d = db[j]
            if (d > best) best = d
        }
        return best
    }

    companion object {
        const val LOW_HZ = 20.0
        const val HIGH_HZ = 16000.0
        const val FLOOR_DB = -200f
        val BASE_HZ = 440.0 * 2.0.pow(-69.0 / 12.0)
        val HALF_BAND = 2.0.pow(1.0 / 6.0)
        fun centreOf(k: Int): Double = BASE_HZ * 2.0.pow(k / 3.0)
    }
}
