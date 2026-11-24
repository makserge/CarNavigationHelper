// Written from SPEC.md and public standards (W3C Web Audio API AnalyserNode, ISO 266 / IEC 61260-1 third-octave
// bands, MIDI note tuning); no third-party code.
package com.smsoft.carnavigationhelper.ui.viz

import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min

/** Receives the rectangles of the LED drawing (px, screen y downward). */
internal interface LedSink {
    fun rect(left: Float, top: Float, right: Float, bottom: Float, color: Int)
}

internal object LedGeometry {
    const val BLACK = 0xFF000000.toInt()
    const val GREEN = 0xFF00FF00.toInt()
    const val YELLOW = 0xFFFFFF00.toInt()
    const val RED = 0xFFFF0000.toInt()
    const val MAX_LEDS = 64

    /** Vertical gap between LEDs in px for a card [h] px high at density [d]. */
    fun gap(h: Float, d: Float): Float = min(6f * d, max(2f, floor(h / 90f + 0.1f)))

    /** Number of LEDs per column. */
    fun rows(h: Float, s: Float): Int = max(1, min(MAX_LEDS, floor((h + s) / (2f * s)).toInt()))

    fun colorOfRow(r: Int, rows: Int): Int {
        val level = (r + 1).toFloat() / rows.toFloat()
        return if (level > 0.85f) RED else if (level > 0.475f) YELLOW else GREEN
    }

    fun litRows(value: Float, rows: Int): Int = floor(value * rows).toInt().coerceIn(0, rows)

    /** Left edge of the bar of band [i] and its width: 75 % of the slot, centred. */
    fun barLeft(i: Int, slot: Float): Float = i * slot + 0.125f * slot
    fun barWidth(slot: Float): Float = 0.75f * slot

    /** Height of the frequency label row at the bottom of the card, in dp. */
    const val LABEL_ROW_DP = 14f

    /** Label texts and frequencies, in order of position. */
    val LABEL_TEXT = arrayOf("50", "100", "200", "500", "1k", "2k", "5k", "10k")
    val LABEL_HZ = doubleArrayOf(50.0, 100.0, 200.0, 500.0, 1000.0, 2000.0, 5000.0, 10000.0)

    /** Indices into LABEL_* from most to least important (10k, 1k, 100, 50, 200, 500, 2k, 5k). */
    val LABEL_IMPORTANCE = intArrayOf(7, 4, 1, 0, 2, 3, 5, 6)

    /**
     * Horizontal centre of the label for [freq]: the middle of the bar of the band whose edges contain the
     * frequency (the middle of a bar is also the middle of its slot, whatever the bar width and gap are).
     * NaN when no band contains it.
     */
    fun labelCentreX(freq: Double, lower: DoubleArray, upper: DoubleArray, n: Int, w: Float): Float {
        val slot = w / n
        for (i in 0 until n) {
            if (freq >= lower[i] && freq < upper[i]) return barLeft(i, slot) + barWidth(slot) / 2f
        }
        return Float.NaN
    }

    /**
     * Decides which labels are shown and where. [centres] are the wanted centres, [widths] the text widths.
     * A label is moved inwards so it is not clipped at the card edges; labels are accepted in order of
     * importance and one that would come closer than [minGap] to an accepted one is dropped.
     */
    fun layoutLabels(
        centres: FloatArray, widths: FloatArray, order: IntArray, w: Float, minGap: Float,
        outX: FloatArray, shown: BooleanArray,
    ) {
        val k = centres.size
        for (j in 0 until k) shown[j] = false
        for (o in order) {
            val c = centres[o]
            if (c.isNaN()) continue
            val half = widths[o] / 2f
            if (widths[o] > w) continue
            val x = c.coerceIn(half, w - half)
            var ok = true
            for (j in 0 until k) {
                if (shown[j] && kotlin.math.abs(outX[j] - x) < widths[j] / 2f + half + minGap) { ok = false; break }
            }
            if (ok) {
                outX[o] = x
                shown[o] = true
            }
        }
    }

    /** Draws everything except the black background into [sink]. */
    fun render(w: Float, h: Float, d: Float, n: Int, value: FloatArray, peak: FloatArray, sink: LedSink) {
        if (h <= 0f || w <= 0f || n <= 0) return
        val s = gap(h, d)
        val rows = rows(h, s)
        val pitch = (h + s) / rows
        val ledH = pitch - s
        val slot = w / n
        val bw = barWidth(slot)
        for (i in 0 until n) {
            val left = barLeft(i, slot)
            val right = left + bw
            val lit = litRows(value[i], rows)
            for (r in 0 until lit) {
                val bottom = h - r * pitch
                sink.rect(left, bottom - ledH, right, bottom, colorOfRow(r, rows))
            }
            val pr = floor(peak[i] * rows).toInt() - 1
            if (pr >= lit && pr < rows) {
                val bottom = h - pr * pitch
                sink.rect(left, bottom - ledH, right, bottom, colorOfRow(pr, rows))
            }
        }
    }
}
