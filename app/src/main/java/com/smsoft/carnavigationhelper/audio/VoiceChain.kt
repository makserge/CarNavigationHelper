package com.smsoft.carnavigationhelper.audio

import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

/** Mono samples (-1..1) at [sampleRate]. */
class Pcm(val samples: FloatArray, val sampleRate: Int) {
    val durationMs: Long get() = if (sampleRate <= 0) 0 else samples.size * 1000L / sampleRate
}

/**
 * The few WAV files the voice needs (pure, unit-tested): the speech engine writes 16-bit PCM (sometimes 8-bit or
 * float, sometimes stereo), the prompt cache stores 16-bit mono.
 */
object Wav {
    /** The samples of [bytes] mixed down to mono, or null when it is not a WAV file this can read. */
    fun parse(bytes: ByteArray): Pcm? {
        if (bytes.size < 12) return null
        val b = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        if (tag(bytes, 0) != "RIFF" || tag(bytes, 8) != "WAVE") return null
        var pos = 12
        var format = -1
        var channels = 0
        var rate = 0
        var bits = 0
        var dataStart = -1
        var dataSize = 0
        while (pos + 8 <= bytes.size) {
            val id = tag(bytes, pos)
            val size = b.getInt(pos + 4)
            val body = pos + 8
            if (id == "fmt " && body + 16 <= bytes.size) {
                format = b.getShort(body).toInt() and 0xffff
                channels = b.getShort(body + 2).toInt()
                rate = b.getInt(body + 4)
                bits = b.getShort(body + 14).toInt()
                // WAVE_FORMAT_EXTENSIBLE: the real format is the first two bytes of the sub-format GUID
                if (format == 0xFFFE && size >= 26 && body + 26 <= bytes.size) format = b.getShort(body + 24).toInt() and 0xffff
            } else if (id == "data") {
                dataStart = body
                // Engines that stream the file may leave the size at 0 or too big: the rest of the file is the data
                dataSize = if (size <= 0 || body.toLong() + size > bytes.size) bytes.size - body else size
                break
            }
            if (size < 0) return null
            pos = body + size + (size and 1)
        }
        if (dataStart < 0 || channels <= 0 || rate <= 0) return null
        val bytesPerSample = when {
            format == 1 && bits == 16 -> 2
            format == 1 && bits == 8 -> 1
            format == 1 && bits == 24 -> 3
            format == 3 && bits == 32 -> 4
            else -> return null
        }
        val frames = dataSize / (bytesPerSample * channels)
        val out = FloatArray(frames)
        var p = dataStart
        for (f in 0 until frames) {
            var sum = 0f
            for (c in 0 until channels) {
                sum += when (bytesPerSample) {
                    2 -> b.getShort(p) / 32768f
                    1 -> ((bytes[p].toInt() and 0xff) - 128) / 128f
                    3 -> ((bytes[p].toInt() and 0xff) or ((bytes[p + 1].toInt() and 0xff) shl 8) or (bytes[p + 2].toInt() shl 16)) / 8388608f
                    else -> b.getFloat(p)
                }
                p += bytesPerSample
            }
            out[f] = sum / channels
        }
        return Pcm(out, rate)
    }

    /** A 16-bit mono WAV file of [pcm] (clipped to full scale). */
    fun encode16(pcm: Pcm): ByteArray {
        val dataBytes = pcm.samples.size * 2
        val b = ByteBuffer.allocate(44 + dataBytes).order(ByteOrder.LITTLE_ENDIAN)
        b.put("RIFF".toByteArray(Charsets.US_ASCII)).putInt(36 + dataBytes).put("WAVE".toByteArray(Charsets.US_ASCII))
        b.put("fmt ".toByteArray(Charsets.US_ASCII)).putInt(16).putShort(1).putShort(1)
            .putInt(pcm.sampleRate).putInt(pcm.sampleRate * 2).putShort(2).putShort(16)
        b.put("data".toByteArray(Charsets.US_ASCII)).putInt(dataBytes)
        for (s in pcm.samples) {
            val v = if (s.isNaN()) 0f else s.coerceIn(-1f, 1f)
            b.putShort((v * 32767f).roundToInt().toShort())
        }
        return b.array()
    }

    private fun tag(bytes: ByteArray, at: Int): String =
        if (at + 4 > bytes.size) "" else String(bytes, at, 4, Charsets.US_ASCII)
}

/** Settings of the voice chain; changing any of them must change [VoiceChain.VERSION] (it is part of the cache key). */
data class VoiceChainParams(
    val highPassHz: Double = 80.0,
    val presenceHz: Double = 3000.0,
    val presenceDb: Double = 2.5,
    val presenceQ: Double = 0.8,
    /** Loudness of the spoken parts (RMS of the frames that are not pauses) the prompt is normalised to. */
    val targetActiveRmsDb: Double = -20.0,
    val compressorThresholdDb: Double = -26.0,
    val compressorRatio: Double = 3.0,
    val attackMs: Double = 5.0,
    val releaseMs: Double = 120.0,
    /** The most a quiet prompt is raised by the normalisation. */
    val maxBoostDb: Double = 24.0,
    /** Silence kept before the first and after the last word (the rest of the engine's padding is cut). */
    val keepLeadMs: Int = 20,
    val keepTailMs: Int = 120,
    /** Fade at the start (always: speech must not begin on a step) and at the cut end. */
    val fadeMs: Int = 5,
)

/**
 * The chain every rendered prompt goes through once, before it is cached (pure, unit-tested): the engine's padding is
 * trimmed, then a high-pass (rumble and the boom that masks words in a car), a gentle presence lift around 3 kHz
 * (consonants), a level normalisation of the spoken parts, a soft compressor (quiet words are not lost under the
 * music), a make-up to the target level and a peak limiter, so nothing clips. Cheap: a few multiplications per sample.
 * At playback only the user's gain and a limiter follow ([playback]).
 */
object VoiceChain {
    /** Raise this whenever the chain or [VoiceChainParams] change: cached prompts of the old chain are not used then. */
    const val VERSION = 4

    /** Frames for the level measurement. */
    private const val FRAME_MS = 20
    /** Frames this far below the loudest one are pauses and do not count for the level. */
    private const val ACTIVE_RANGE_DB = 30.0
    /** Samples this far below the peak count as silence for the trim. */
    private const val TRIM_RANGE_DB = 45.0

    /** What [processDetailed] measured (for the log of the render and the cache decision). */
    class Processed(val pcm: Pcm, val inputDb: Double, val gainDb: Double, val outputDb: Double) {
        /** The result is more than [LOW_LEVEL_DB] under the target: something fooled the normalisation, it is not cached. */
        fun levelLow(p: VoiceChainParams = VoiceChainParams()): Boolean = outputDb.isFinite() && outputDb < p.targetActiveRmsDb - LOW_LEVEL_DB
    }

    fun process(input: Pcm, p: VoiceChainParams = VoiceChainParams()): Pcm = processDetailed(input, p).pcm

    fun processDetailed(input: Pcm, p: VoiceChainParams = VoiceChainParams()): Processed {
        val rate = input.sampleRate
        if (rate <= 0 || input.samples.isEmpty()) return Processed(input, Double.NaN, 0.0, Double.NaN)
        var x = trim(input.samples, rate, p)
        if (x.isEmpty()) return Processed(Pcm(x, rate), Double.NaN, 0.0, Double.NaN)
        x = filter(x, VoiceFilters.highPass(p.highPassHz, 0.707, rate))
        x = filter(x, Biquad.peaking(p.presenceHz, p.presenceDb, p.presenceQ, rate))
        val level = activeRmsDb(x, rate)
        var applied = 0.0
        if (level.isFinite()) {
            applied = min(p.targetActiveRmsDb - level, p.maxBoostDb)
            scale(x, Gain.linear(applied))
        }
        compress(x, rate, p)
        val after = activeRmsDb(x, rate)
        if (after.isFinite()) {
            val g = min(p.targetActiveRmsDb - after, p.maxBoostDb)
            applied += g
            scale(x, Gain.linear(g))
        }
        limit(x, rate, 0.0)
        return Processed(Pcm(x, rate), level, applied, activeRmsDb(x, rate))
    }

    /** A render this far under the target level is not cached (dB). */
    const val LOW_LEVEL_DB = 3.0

    /**
     * What is played: [leadInMs] of silence, then the prompt raised by [gainDb] (the "voice gain" setting) with a
     * limiter after it, so even +12 dB never clips. The "voice volume" setting stays outside (the stream volume).
     * [wake]: the lead-in is the [WakeSignal] pre-roll instead of silence (it is not raised by [gainDb]); its tone is
     * multiplied by [wakeGain], which undoes a stream volume below 1 ([WakeSignal.gainFor]).
     */
    fun playback(prompt: Pcm, gainDb: Double, leadInMs: Int, wake: Boolean = false, wakeGain: Float = 1f): FloatArray {
        val rate = prompt.sampleRate
        val lead = if (rate <= 0) 0 else (leadInMs.coerceAtLeast(0).toLong() * rate / 1000).toInt()
        val out = FloatArray(lead + prompt.samples.size)
        System.arraycopy(prompt.samples, 0, out, lead, prompt.samples.size)
        if (rate > 0) limit(out, rate, gainDb)
        // Whatever the cache holds, the played prompt starts and ends on exactly 0 (no click at the first or last sample)
        if (rate > 0) PcmEdges.fade(out, lead, out.size, rate)
        if (wake && lead > 0) WakeSignal.fill(out, 0, lead, rate, wakeGain)
        return out
    }

    /** Level of the spoken parts in dBFS (pauses left out); -Infinity for silence. */
    fun activeRmsDb(x: FloatArray, rate: Int): Double {
        val frame = max(1, rate * FRAME_MS / 1000)
        val energies = ArrayList<Double>()
        var i = 0
        while (i < x.size) {
            val end = min(x.size, i + frame)
            var sum = 0.0
            for (k in i until end) sum += x[k].toDouble() * x[k]
            energies.add(sum / (end - i))
            i = end
        }
        if (energies.isEmpty()) return Double.NEGATIVE_INFINITY
        // The reference is the 95th percentile of the frame energies, not the loudest frame: one click in an engine
        // file must not make the speech count as "pause". Frames above the reference count with the reference only.
        val sorted = energies.sorted()
        val ref = sorted[((sorted.size - 1) * 0.95).toInt()]
        if (ref <= 0.0) return Double.NEGATIVE_INFINITY
        val floor = ref * 10.0.pow(-ACTIVE_RANGE_DB / 10.0)
        val active = energies.filter { it >= floor }.map { min(it, ref) }
        return 10.0 * log10(active.average())
    }

    fun peak(x: FloatArray): Float = x.maxOfOrNull { abs(it) } ?: 0f

    // Cuts the engine's silence down to keepLeadMs / keepTailMs and fades the cut ends
    internal fun trim(x: FloatArray, rate: Int, p: VoiceChainParams): FloatArray {
        val pk = peak(x)
        if (pk <= 0f) return FloatArray(0)
        val threshold = pk * 10.0.pow(-TRIM_RANGE_DB / 20.0).toFloat()
        val first = x.indexOfFirst { abs(it) >= threshold }
        val last = x.indexOfLast { abs(it) >= threshold }
        val from = max(0, first - p.keepLeadMs * rate / 1000)
        val to = min(x.size, last + 1 + p.keepTailMs * rate / 1000)
        val out = x.copyOfRange(from, to)
        val fade = min(out.size / 2, p.fadeMs * rate / 1000)
        for (k in 0 until fade) {
            val g = k.toFloat() / fade
            out[k] *= g
            if (to < x.size) out[out.size - 1 - k] *= g
        }
        return out
    }

    private fun filter(x: FloatArray, c: BiquadCoefficients): FloatArray {
        if (c.isIdentity) return x
        var z1 = 0.0
        var z2 = 0.0
        for (i in x.indices) {
            val v = x[i].toDouble()
            val y = c.b0 * v + z1
            z1 = c.b1 * v - c.a1 * y + z2
            z2 = c.b2 * v - c.a2 * y
            x[i] = y.toFloat()
        }
        return x
    }

    private fun scale(x: FloatArray, g: Double) {
        val f = g.toFloat()
        for (i in x.indices) x[i] *= f
    }

    // Feed-forward compressor on a peak envelope: above the threshold the level rises by 1/ratio only
    private fun compress(x: FloatArray, rate: Int, p: VoiceChainParams) {
        val attack = exp(-1.0 / (p.attackMs / 1000.0 * rate))
        val release = exp(-1.0 / (p.releaseMs / 1000.0 * rate))
        val slope = 1.0 - 1.0 / p.compressorRatio
        var env = 0.0
        for (i in x.indices) {
            val a = abs(x[i].toDouble())
            env = if (a > env) attack * env + (1 - attack) * a else release * env + (1 - release) * a
            if (env <= 1e-9) continue
            val over = 20.0 * log10(env) - p.compressorThresholdDb
            if (over > 0) x[i] = (x[i] * Gain.linear(-over * slope)).toFloat()
        }
    }

    /** Highest sample the chain writes (linear, -1 dBFS): headroom for the resampler overshoot and the 16-bit output. */
    const val CEILING = 0.891

    /** Look-ahead of the limiter: the gain comes down before a peak over this long (a ramp, no step). */
    private const val LOOKAHEAD_MS = 5

    /**
     * Release of the limiter: after a peak the gain returns to 1 over about this long. It must be much longer than a
     * pitch period (5-10 ms): a limiter that recovers within one period changes its gain on every glottal pulse and
     * turns the voice into a rough buzz. At the user's +6 dB default nearly every pulse of the voice reaches it.
     */
    private const val RELEASE_MS = 80
    /**
     * [gainDb], then a look-ahead limiter (offline: the whole prompt is at hand). The gain is the lowest gain any sample
     * within the look-ahead needs, smoothed by a moving average of the same length, so it moves in a ramp of a few ms
     * before the peak (no step, no distortion from an instant gain jump, no hard clip) and the peak stays under
     * [CEILING]. A prompt that never reaches the ceiling is only multiplied by the gain.
     */
    internal fun limit(x: FloatArray, rate: Int, gainDb: Double) {
        val g = Gain.linear(gainDb)
        var over = false
        for (i in x.indices) {
            val v = x[i] * g
            x[i] = if (v.isNaN()) 0f else v.toFloat()
            if (abs(x[i]) > CEILING) over = true
        }
        if (!over) return
        val n = max(1, rate * LOOKAHEAD_MS / 1000)
        val size = x.size
        val need = FloatArray(size) { val a = abs(x[it]); if (a > CEILING) (CEILING / a).toFloat() else 1f }
        // Lowest need within the look-ahead [i, i+n]
        val low = FloatArray(size)
        for (i in 0 until size) {
            var m = 1f
            val end = min(size - 1, i + n)
            for (k in i..end) if (need[k] < m) m = need[k]
            low[i] = m
        }
        // Moving average over [i-n, i] (the gain before the start is 1): never above the need of the sample i. The
        // slow release only ever keeps the gain lower than that average, so the ceiling still holds
        val prefix = DoubleArray(size + 1)
        for (i in 0 until size) prefix[i + 1] = prefix[i] + low[i]
        val relCoef = 1.0 - exp(-1.0 / (RELEASE_MS / 1000.0 * rate))
        var held = 1.0
        for (i in 0 until size) {
            val from = i - n
            val sum = prefix[i + 1] - (if (from > 0) prefix[from] else 0.0) + (if (from < 0) -from.toDouble() else 0.0)
            val average = sum / (n + 1)
            held = if (average < held) average else held + (1.0 - held) * relCoef
            if (held > 0.995) held = 1.0 // the last 0.04 dB are snapped: an untouched prompt stays untouched
            val gain = min(average, held).toFloat()
            x[i] = (x[i] * gain).coerceIn(-CEILING.toFloat(), CEILING.toFloat())
        }
    }
}

/** Filters of the voice chain that the music equaliser does not have (pure, unit-tested). */
object VoiceFilters {
    /** Second-order high-pass after the RBJ audio EQ cookbook; identity when [freqHz] is not usable at [sampleRate]. */
    fun highPass(freqHz: Double, q: Double, sampleRate: Int): BiquadCoefficients {
        if (freqHz <= 0 || !Biquad.usable(freqHz, sampleRate)) return Biquad.IDENTITY
        val w0 = 2.0 * PI * freqHz / sampleRate
        val alpha = sin(w0) / (2.0 * q)
        val cw = cos(w0)
        val a0 = 1.0 + alpha
        return BiquadCoefficients(
            b0 = (1.0 + cw) / 2.0 / a0,
            b1 = -(1.0 + cw) / a0,
            b2 = (1.0 + cw) / 2.0 / a0,
            a1 = -2.0 * cw / a0,
            a2 = (1.0 - alpha) / a0,
        )
    }

    /** RMS in dBFS of the whole buffer (for tests and the log). */
    fun rmsDb(x: FloatArray): Double {
        if (x.isEmpty()) return Double.NEGATIVE_INFINITY
        var sum = 0.0
        for (v in x) sum += v.toDouble() * v
        return 20.0 * log10(sqrt(sum / x.size))
    }
}

/**
 * Linear fade-in and fade-out of a sample range (pure, unit-tested): a prompt that starts or ends on a non-zero
 * sample is a step for the speaker and the head unit (a pop). The ramps are short, so no latency is added.
 */
object PcmEdges {
    const val FADE_IN_MS = 8
    const val FADE_OUT_MS = 10

    /**
     * In [x] over [from] until [to] (exclusive): the first sample becomes 0 and rises linearly to full level over
     * [fadeInMs], the last sample becomes 0 and the level falls linearly over [fadeOutMs]. Ramps are limited to half
     * of the range each; the rest of [x] is untouched.
     */
    fun fade(x: FloatArray, from: Int, to: Int, rate: Int, fadeInMs: Int = FADE_IN_MS, fadeOutMs: Int = FADE_OUT_MS) {
        val a = from.coerceIn(0, x.size)
        val b = to.coerceIn(a, x.size)
        val len = b - a
        if (len <= 0 || rate <= 0) return
        val inN = minOf(len / 2, (fadeInMs.coerceAtLeast(0).toLong() * rate / 1000).toInt())
        val outN = minOf(len / 2, (fadeOutMs.coerceAtLeast(0).toLong() * rate / 1000).toInt())
        for (k in 0 until inN) x[a + k] *= k.toFloat() / inN
        for (k in 0 until outN) x[b - 1 - k] *= k.toFloat() / outN
        if (inN == 0) x[a] = 0f
        if (outN == 0) x[b - 1] = 0f
    }
}
