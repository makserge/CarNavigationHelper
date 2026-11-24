// Written from SPEC.md and public standards (W3C Web Audio API AnalyserNode, ISO 266 / IEC 61260-1 third-octave
// bands, MIDI note tuning); no third-party code.
package com.smsoft.carnavigationhelper.ui.viz

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class LedGeometryTest {
    private class Rec : LedSink {
        class R(val l: Float, val t: Float, val r: Float, val b: Float, val c: Int)
        val list = ArrayList<R>()
        override fun rect(left: Float, top: Float, right: Float, bottom: Float, color: Int) {
            list += R(left, top, right, bottom, color)
        }
    }

    private fun render(h: Float, d: Float, w: Float, n: Int, v: Float, p: Float): Rec {
        val rec = Rec()
        LedGeometry.render(w, h, d, n, FloatArray(n) { v }, FloatArray(n) { p }, rec)
        return rec
    }

    @Test fun t21_wideCard() {
        val s = LedGeometry.gap(214f, 1.4875f)
        val l = LedGeometry.rows(214f, s)
        assertEquals(2f, s, 0f)
        assertEquals(54, l)
        val rec = render(214f, 1.4875f, 540f, 1, 1f, 0f)
        assertEquals(54, rec.list.size)
        assertEquals(214f, rec.list[0].b, 1e-3f)
        assertEquals(4f, rec.list[0].b - rec.list[1].b, 1e-3f)
        assertEquals(2f, rec.list[0].b - rec.list[0].t, 1e-3f)
        assertEquals(0f, rec.list[53].t, 1e-3f)
        for (r in 0 until 54) {
            val exp = if (r <= 24) LedGeometry.GREEN else if (r <= 44) LedGeometry.YELLOW else LedGeometry.RED
            assertEquals("row $r", exp, rec.list[r].c)
        }
    }

    @Test fun t22_otherHeights() {
        // h, d, s, L, green, yellow, red
        val cases = listOf(
            doubleArrayOf(252.0, 2.625, 2.0, 63.0, 29.0, 24.0, 10.0),
            doubleArrayOf(100.0, 1.0, 2.0, 25.0, 11.0, 10.0, 4.0),
            doubleArrayOf(1000.0, 1.0, 6.0, 64.0, 30.0, 24.0, 10.0),
            doubleArrayOf(450.0, 2.0, 5.0, 45.0, 21.0, 17.0, 7.0),
            doubleArrayOf(1.0, 1.0, 2.0, 1.0, 0.0, 0.0, 1.0),
        )
        for (c in cases) {
            val h = c[0].toFloat()
            val s = LedGeometry.gap(h, c[1].toFloat())
            val l = LedGeometry.rows(h, s)
            assertEquals("s for h=$h", c[2].toFloat(), s, 0f)
            assertEquals("L for h=$h", c[3].toInt(), l)
            val cols = (0 until l).map { LedGeometry.colorOfRow(it, l) }
            assertEquals(c[4].toInt(), cols.count { it == LedGeometry.GREEN })
            assertEquals(c[5].toInt(), cols.count { it == LedGeometry.YELLOW })
            assertEquals(c[6].toInt(), cols.count { it == LedGeometry.RED })
        }
    }

    @Test fun t23_litRows() {
        val v = floatArrayOf(0f, 0.0185f, 0.5f, 0.7793f, 0.9535f, 1f)
        val e = intArrayOf(0, 0, 27, 42, 51, 54)
        for (i in v.indices) assertEquals(e[i], LedGeometry.litRows(v[i], 54))
    }

    @Test fun t24_peakLed() {
        val a = render(214f, 1.4875f, 100f, 1, 0.7793f, 0.9535f)
        assertEquals(43, a.list.size)
        assertEquals(LedGeometry.RED, a.list.last().c)
        assertEquals(214f - 50 * 4f, a.list.last().b, 1e-3f)
        assertEquals(42, render(214f, 1.4875f, 100f, 1, 0.7793f, 0.7793f).list.size)
        assertTrue(render(214f, 1.4875f, 100f, 1, 0f, 0f).list.isEmpty())
    }

    @Test fun t25_colourTies() {
        assertEquals(LedGeometry.YELLOW, LedGeometry.colorOfRow(33, 40))
        assertEquals(LedGeometry.YELLOW, LedGeometry.colorOfRow(19, 40))
        assertEquals(LedGeometry.GREEN, LedGeometry.colorOfRow(18, 40))
    }

    private val lower = doubleArrayOf(
        20.00, 23.12, 29.14, 36.71, 46.25, 58.27, 73.42, 92.50, 116.54, 146.83, 185.00, 233.08, 293.66, 369.99,
        466.16, 587.33, 739.99, 932.33, 1174.66, 1479.98, 1864.66, 2349.32, 2959.96, 3729.31, 4698.64, 5919.91,
        7458.62, 9397.27, 11839.82,
    )
    private val upper = DoubleArray(29) { if (it < 28) lower[it + 1] else 14917.24 }

    @Test fun a1_labelCentres() {
        val w = 580f // 29 bands, slot 20
        // 50 Hz is in band 4 (46.25 - 58.27), 10 kHz in band 27 (9397.27 - 11839.82), 1 kHz in band 17
        assertEquals(20f * 4 + 10f, LedGeometry.labelCentreX(50.0, lower, upper, 29, w), 1e-3f)
        assertEquals(20f * 27 + 10f, LedGeometry.labelCentreX(10000.0, lower, upper, 29, w), 1e-3f)
        assertEquals(20f * 17 + 10f, LedGeometry.labelCentreX(1000.0, lower, upper, 29, w), 1e-3f)
        assertEquals(20f * 6 + 10f, LedGeometry.labelCentreX(80.0, lower, upper, 29, w), 1e-3f)
        assertTrue(LedGeometry.labelCentreX(18000.0, lower, upper, 29, w).isNaN())
    }

    private fun layout(w: Float, textW: Float): BooleanArray {
        val k = LedGeometry.LABEL_HZ.size
        val c = FloatArray(k) { LedGeometry.labelCentreX(LedGeometry.LABEL_HZ[it], lower, upper, 29, w) }
        val x = FloatArray(k)
        val shown = BooleanArray(k)
        LedGeometry.layoutLabels(c, FloatArray(k) { textW }, LedGeometry.LABEL_IMPORTANCE, w, 2f, x, shown)
        for (a in 0 until k) for (b in a + 1 until k) if (shown[a] && shown[b]) {
            assertTrue(kotlin.math.abs(x[a] - x[b]) >= textW + 2f)
        }
        for (a in 0 until k) if (shown[a]) assertTrue(x[a] - textW / 2 >= 0f && x[a] + textW / 2 <= w)
        return shown
    }

    @Test fun a2_labelsWideNoneDropped() {
        assertTrue(layout(580f, 14f).all { it })
    }

    @Test fun a3_labelsNarrowDropByImportance() {
        val shown = layout(290f, 40f) // slot 10 px, 40 px labels: octave neighbours (30 px) collide
        assertTrue(shown[7]) // 10k always kept
        assertTrue(shown[4]) // 1k
        assertTrue(shown.count { it } < 8)
        // 100 (idx 1) is more important than 200 (idx 2) and 50 (idx 0) beats 200 (idx 2)
        assertTrue(shown[1] || !shown[2])
    }

    @Test fun a4_labelNotClipped() {
        // a very narrow card with the 10k label near the right edge: moved inwards
        val x = FloatArray(1)
        val s = BooleanArray(1)
        LedGeometry.layoutLabels(floatArrayOf(98f), floatArrayOf(20f), intArrayOf(0), 100f, 2f, x, s)
        assertTrue(s[0])
        assertEquals(90f, x[0], 1e-3f)
    }

    @Test fun t26_barExtents() {
        val slot = 540f / 27
        for (i in listOf(0, 5, 26)) {
            assertEquals(20f * i + 2.5f, LedGeometry.barLeft(i, slot), 1e-3f)
            assertEquals(20f * i + 17.5f, LedGeometry.barLeft(i, slot) + LedGeometry.barWidth(slot), 1e-3f)
        }
    }
}
