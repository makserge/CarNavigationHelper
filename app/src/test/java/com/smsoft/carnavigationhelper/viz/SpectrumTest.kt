// Written from SPEC.md and public standards (W3C Web Audio API AnalyserNode, ISO 266 / IEC 61260-1 third-octave
// bands, MIDI note tuning); no third-party code.
package com.smsoft.carnavigationhelper.viz

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.sin

class SpectrumTest {
    private val dt = 1f / 60f
    private val tol = 0.003f

    private class Tone(var amp: Double, var freq: Double, var rate: Int) : PcmSource {
        var on = true
        override fun read(out: FloatArray, count: Int): Int {
            if (!on) return 0
            for (i in 0 until count) out[i] = (amp * sin(2 * PI * freq * i / rate)).toFloat()
            return rate
        }
    }

    private fun run(s: Spectrum, frames: Int, h: Float = 300f) = repeat(frames) { s.frame(dt, h) }

    private fun tone(a: Double, f: Double, fs: Int = 44100, frames: Int = 60): Spectrum {
        val s = Spectrum(Tone(a, f, fs))
        run(s, frames)
        return s
    }

    private fun assertOthersZero(s: Spectrum, except: Set<Int>) {
        for (i in 0 until s.count) if (i !in except) assertEquals("band $i", 0f, s.value[i], 0.001f)
    }

    @Test fun t01_bandCounts() {
        for ((fs, n) in listOf(44100 to 29, 48000 to 29, 96000 to 29, 22050 to 28, 8000 to 23)) {
            assertEquals("fs $fs", n, BandTable(fs, 8192).count)
        }
        assertEquals(29, Spectrum(Tone(0.0, 1.0, 44100)).count)
    }

    @Test fun t02_bandTable() {
        val t = BandTable(44100, 8192)
        val exp = listOf(
            Triple(0, 20.60, 20.00 to 23.12),
            Triple(17, 1046.50, 932.33 to 1174.66),
            Triple(28, 13289.75, 11839.82 to 14917.24),
        )
        for ((i, c, e) in exp) {
            assertEquals(c, t.centre[i], 0.01)
            assertEquals(e.first, t.lower[i], 0.01)
            assertEquals(e.second, t.upper[i], 0.01)
        }
    }

    @Test fun t03_silence() {
        val s = Spectrum(Tone(1.0, 1.0, 44100).also { it.on = false })
        s.frame(dt, 300f)
        assertTrue(s.value.all { it == 0f })
        assertTrue(s.peak.all { it == 0f })
        assertFalse(s.playing)
        assertTrue(s.isIdle())
    }

    @Test fun t04_zeroSamplesWithRate() {
        val s = Spectrum(Tone(0.0, 1000.0, 44100))
        s.frame(dt, 300f)
        assertTrue(s.value.all { it == 0f })
        assertTrue(s.peak.all { it == 0f })
        assertTrue(s.playing)
        assertFalse(s.isIdle())
    }

    @Test fun t05_oneFrame() {
        val s = tone(0.2, 1000.0, frames = 1)
        assertEquals(0.7793f, s.value[17], tol)
        assertOthersZero(s, setOf(17))
    }

    @Test fun t06_sixtyFrames() {
        val s = tone(0.2, 1000.0)
        assertEquals(0.9535f, s.value[17], tol)
        assertEquals(0.9535f, s.peak[17], tol)
        assertOthersZero(s, setOf(17))
    }

    @Test fun t07_fullScale() {
        for (n in listOf(1, 60)) {
            val s = tone(1.0, 1000.0, frames = n)
            assertEquals(1f, s.value[17], tol)
            assertOthersZero(s, setOf(17))
        }
    }

    @Test fun t08_t09_quiet() {
        assertEquals(0.520f, tone(0.01, 1000.0).value[17], tol)
        assertEquals(0.187f, tone(0.001, 1000.0).value[17], tol)
    }

    @Test fun t10_otherRates() {
        val a = tone(0.2, 1000.0, 48000)
        assertEquals(0.950f, a.value[17], tol)
        assertEquals(17, a.value.indices.maxByOrNull { a.value[it] })
        val b = tone(0.2, 1000.0, 22050)
        assertEquals(28, b.count)
        assertEquals(0.941f, b.value[17], tol)
        assertEquals(17, b.value.indices.maxByOrNull { b.value[it] })
    }

    @Test fun t11_tenKilohertz() {
        val s = tone(0.2, 10000.0)
        assertEquals(27, s.value.indices.maxByOrNull { s.value[it] })
        assertEquals(0.946f, s.value[27], tol)
        assertOthersZero(s, setOf(27))
    }

    @Test fun t12_lowTone() {
        val s = tone(0.01, 22.0)
        assertEquals(0.504f, s.value[0], tol)
        assertEquals(0.504f, s.value[1], tol)
        assertEquals(0.356f, s.value[2], tol)
        for (i in 3 until s.count) assertTrue(s.value[i] < 0.001f)
    }

    @Test fun t13_t14_hundredHz() {
        val a = tone(0.01, 100.0)
        assertEquals(0.359f, a.value[6], tol)
        assertEquals(0.511f, a.value[7], tol)
        assertOthersZero(a, setOf(6, 7))
        val b = tone(0.5, 100.0)
        assertEquals(0.067f, b.value[5], tol)
        assertEquals(0.925f, b.value[6], tol)
        assertEquals(1.0f, b.value[7], tol)
        assertEquals(0.253f, b.value[8], tol)
    }

    private fun decayRun(h: Float, check: (frame: Int, s: Spectrum) -> Unit, frames: Int) {
        val src = Tone(0.2, 1000.0, 44100)
        val s = Spectrum(src)
        run(s, 60, h)
        src.on = false
        for (f in 1..frames) {
            s.frame(dt, h)
            check(f, s)
        }
    }

    @Test fun t15_decay() {
        val expected = mapOf(1 to 0.9019f, 2 to 0.8503f, 5 to 0.6954f, 10 to 0.4372f)
        decayRun(300f, { f, s ->
            expected[f]?.let { assertEquals("frame $f", it, s.value[17], tol) }
            if (f == 19) assertTrue(s.value.max() <= 0.002f)
            if (f >= 20) assertEquals(0f, s.value[17], 0f)
        }, 25)
    }

    @Test fun t16_peakFallH300() {
        val expected = mapOf(31 to 0.9500f, 36 to 0.8797f, 42 to 0.6791f)
        decayRun(300f, { f, s ->
            if (f in 1..29) assertEquals("frame $f", 0.9535f, s.peak[17], tol)
            expected[f]?.let { assertEquals("frame $f", it, s.peak[17], tol) }
            if (f == 52) assertFalse(s.isIdle())
            if (f >= 53) assertEquals("frame $f", 0f, s.peak[17], 0f)
            if (f == 53) assertTrue(s.isIdle())
        }, 56)
    }

    @Test fun t17_peakFallH96() {
        val expected = mapOf(31 to 0.9425f, 36 to 0.7226f, 42 to 0.0959f)
        decayRun(96f, { f, s ->
            expected[f]?.let { assertEquals("frame $f", it, s.peak[17], tol) }
            if (f >= 43) assertEquals("frame $f", 0f, s.peak[17], 0f)
        }, 46)
    }

    private fun peakLaw(dtSec: Float, h: Float, seconds: Float): (Float) -> Float {
        val p = floatArrayOf(0f)
        val hold = floatArrayOf(0f)
        Spectrum.advancePeak(p, hold, 0, 1f, 0f, h)
        var t = 0f
        return { target ->
            while (t < target - dtSec / 2) {
                Spectrum.advancePeak(p, hold, 0, 0f, dtSec, h)
                t += dtSec
            }
            p[0]
        }
    }

    @Test fun t18_peakLaw() {
        val step = peakLaw(dt, 300f, 0f)
        assertEquals(1f, step(30 * dt), tol)
        assertEquals(0.99648f, step(31 * dt), tol)
        assertEquals(0.9261f, step(36 * dt), tol)
        assertEquals(0.7256f, step(42 * dt), tol)
        assertEquals(0f, step(54 * dt), tol)
    }

    @Test fun t19_peakLawSlowFrames() {
        val d = 1f / 30f
        val step = peakLaw(d, 300f, 0f)
        assertEquals(0.9156f, step(0.6f), tol)
        assertEquals(0.7044f, step(0.7f), tol)
        assertEquals(0f, step(0.9f), tol)
    }

    @Test fun t20_noHeight() {
        val step = peakLaw(dt, 0f, 0f)
        assertEquals(1f, step(3f), 0f)
    }

    @Test fun t27_analyserOnBin() {
        val a = AnalyserNode(8192)
        a.smoothingTimeConstant = 0f
        val f = 186.0 * 44100 / 8192
        val x = FloatArray(8192) { sin(2 * PI * f * it / 44100).toFloat() }
        val out = FloatArray(4096)
        a.getFloatFrequencyData(x, out)
        assertEquals(-13.56f, out[186], 0.1f)
    }
}
