package com.smsoft.carnavigationhelper.audio

import kotlin.math.PI
import kotlin.math.sin

/**
 * The "audio path test" (pure, unit-tested): [BEEPS] short beeps, their starts [SPACING_MS] apart, rising in pitch. The
 * user counts how many are heard: the onset lost by the audio path is about (10 - heard) x 100 ms. It is played after
 * an idle time to find out whether the loss depends on how long the path was quiet, with and without the keep-alive.
 */
object PathTestPlan {
    const val BEEPS = 10
    const val SPACING_MS = 100
    const val BEEP_MS = 50
    const val FADE_MS = 5
    const val AMPLITUDE = 0.35f

    /** The idle times offered before the beeps. */
    val IDLE_OPTIONS_MS: List<Long> = listOf(0L, 10_000L, 60_000L, 300_000L)

    /** Frequency of beep [i] (0-based), rising by 100 Hz from 700 Hz. */
    fun frequencyHz(i: Int): Double = 700.0 + 100.0 * i

    fun startMs(i: Int): Int = i * SPACING_MS

    /** Length of the whole signal: the last beep ends, then one spacing of silence. */
    fun totalMs(): Int = startMs(BEEPS - 1) + BEEP_MS + SPACING_MS

    /** What a listener who heard [heard] beeps lost at the start, in ms (the first ones are the ones that go missing). */
    fun lostMs(heard: Int): Int = (BEEPS - heard.coerceIn(0, BEEPS)) * SPACING_MS

    /**
     * [beeps] with [wakeMs] of the wake pre-roll ([WakeSignal]) before them, as a prompt has it after silence: with
     * it all 10 beeps should be heard, if the pre-roll is long enough for the audio path.
     */
    fun withWake(beeps: FloatArray, sampleRate: Int, wakeMs: Int): FloatArray {
        val lead = if (sampleRate <= 0) 0 else (wakeMs.coerceAtLeast(0).toLong() * sampleRate / 1000).toInt()
        if (lead == 0) return beeps
        val out = FloatArray(lead + beeps.size)
        WakeSignal.fill(out, 0, lead, sampleRate)
        System.arraycopy(beeps, 0, out, lead, beeps.size)
        return out
    }

    /** The beeps as mono floats at [sampleRate], with short raised-cosine fades so no click marks the start. */
    fun render(sampleRate: Int): FloatArray {
        val out = FloatArray(sampleRate * totalMs() / 1000)
        val beepSamples = sampleRate * BEEP_MS / 1000
        val fade = (sampleRate * FADE_MS / 1000).coerceAtLeast(1)
        for (i in 0 until BEEPS) {
            val start = sampleRate * startMs(i) / 1000
            val w = 2.0 * PI * frequencyHz(i) / sampleRate
            for (n in 0 until beepSamples) {
                val edge = minOf(n, beepSamples - 1 - n)
                val env = if (edge >= fade) 1.0 else 0.5 - 0.5 * kotlin.math.cos(PI * edge / fade)
                val idx = start + n
                if (idx < out.size) out[idx] = (AMPLITUDE * env * sin(w * n)).toFloat()
            }
        }
        return out
    }
}
