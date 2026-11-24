package com.smsoft.carnavigationhelper.viz

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.log10
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * The frequency analysis of a browser's AnalyserNode, written after the Web Audio API specification
 * of the AnalyserNode (https://webaudio.github.io/web-audio-api/#fft-windowing-and-smoothing-over-time), so the
 * numbers are the same as in a browser: the last [fftSize] samples times a Blackman window
 * (alpha 0.16), a Fourier transform scaled by 1 / fftSize, smoothing over time of the magnitudes
 * (X = tau * X_before + (1 - tau) * |X|) and the conversion to dB (20 * log10).
 * Nothing is allocated after the constructor.
 */
class AnalyserNode(val fftSize: Int) {
    init {
        require(fftSize >= 32 && fftSize and (fftSize - 1) == 0) { "fftSize must be a power of two" }
    }

    val frequencyBinCount: Int = fftSize / 2

    /** 0 = no averaging with the frame before, towards 1 = slow. */
    var smoothingTimeConstant: Float = 0.5f
        set(value) {
            field = value.coerceIn(0f, 0.99f)
        }

    private val window = FloatArray(fftSize)
    private val re = FloatArray(fftSize)
    private val im = FloatArray(fftSize)
    private val cosTable = FloatArray(fftSize / 2)
    private val sinTable = FloatArray(fftSize / 2)
    private val reverse = IntArray(fftSize)
    private val smoothed = FloatArray(frequencyBinCount)

    init {
        val alpha = 0.16
        val a0 = (1 - alpha) / 2
        val a1 = 0.5
        val a2 = alpha / 2
        for (n in 0 until fftSize) {
            val x = n.toDouble() / fftSize
            window[n] = (a0 - a1 * cos(2 * PI * x) + a2 * cos(4 * PI * x)).toFloat()
        }
        for (k in 0 until fftSize / 2) {
            val angle = -2 * PI * k / fftSize
            cosTable[k] = cos(angle).toFloat()
            sinTable[k] = sin(angle).toFloat()
        }
        var bits = 0
        while (1 shl bits < fftSize) bits++
        for (i in 0 until fftSize) {
            var r = 0
            var v = i
            for (b in 0 until bits) {
                r = (r shl 1) or (v and 1)
                v = v shr 1
            }
            reverse[i] = r
        }
    }

    /**
     * Analyses [timeDomain] ([fftSize] mono samples, the newest last) and writes the smoothed level of every bin in
     * dB to [outDb] ([frequencyBinCount] values; silence gives negative infinity). One call per drawn frame.
     */
    fun getFloatFrequencyData(timeDomain: FloatArray, outDb: FloatArray) {
        val n = fftSize
        for (i in 0 until n) {
            val j = reverse[i]
            re[j] = timeDomain[i] * window[i]
            im[j] = 0f
        }
        var size = 2
        while (size <= n) {
            val half = size shr 1
            val step = n / size
            var start = 0
            while (start < n) {
                var k = 0
                for (j in start until start + half) {
                    val wr = cosTable[k]
                    val wi = sinTable[k]
                    val xr = re[j + half] * wr - im[j + half] * wi
                    val xi = re[j + half] * wi + im[j + half] * wr
                    re[j + half] = re[j] - xr
                    im[j + half] = im[j] - xi
                    re[j] += xr
                    im[j] += xi
                    k += step
                }
                start += size
            }
            size = size shl 1
        }
        val tau = smoothingTimeConstant
        val scale = 1f / n
        for (k in 0 until frequencyBinCount) {
            val magnitude = sqrt(re[k] * re[k] + im[k] * im[k]) * scale
            val s = tau * smoothed[k] + (1f - tau) * magnitude
            // A value that is not a number must not stay in the average for ever, and one far below anything audible
            // (-400 dB) is taken as silence, so a pause ends at exactly zero
            smoothed[k] = if (!(s >= 1e-20f) || s.isInfinite()) 0f else s
            outDb[k] = 20f * log10(smoothed[k])
        }
    }

    /** Forgets the frames before (after a pause, or a change of the song's sample rate). */
    fun reset() {
        smoothed.fill(0f)
    }
}
