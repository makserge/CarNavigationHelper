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
    val targetActiveRmsDb: Double = -16.0,
    val compressorThresholdDb: Double = -22.0,
    val compressorRatio: Double = 3.0,
    val attackMs: Double = 5.0,
    val releaseMs: Double = 120.0,
    /** The most a quiet prompt is raised by the normalisation. */
    val maxBoostDb: Double = 24.0,
    /** Silence kept before the first and after the last word (the rest of the engine's padding is cut). */
    val keepLeadMs: Int = 20,
    val keepTailMs: Int = 120,
    /** Fade at both cut ends, so the cut never clicks. */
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
    const val VERSION = 1

    /** Frames for the level measurement. */
    private const val FRAME_MS = 20
    /** Frames this far below the loudest one are pauses and do not count for the level. */
    private const val ACTIVE_RANGE_DB = 30.0
    /** Samples this far below the peak count as silence for the trim. */
    private const val TRIM_RANGE_DB = 45.0

    fun process(input: Pcm, p: VoiceChainParams = VoiceChainParams()): Pcm {
        val rate = input.sampleRate
        if (rate <= 0 || input.samples.isEmpty()) return input
        var x = trim(input.samples, rate, p)
        if (x.isEmpty()) return Pcm(x, rate)
        x = filter(x, VoiceFilters.highPass(p.highPassHz, 0.707, rate))
        x = filter(x, Biquad.peaking(p.presenceHz, p.presenceDb, p.presenceQ, rate))
        val level = activeRmsDb(x, rate)
        if (level.isFinite()) scale(x, Gain.linear(min(p.targetActiveRmsDb - level, p.maxBoostDb)))
        compress(x, rate, p)
        val after = activeRmsDb(x, rate)
        if (after.isFinite()) scale(x, Gain.linear(min(p.targetActiveRmsDb - after, p.maxBoostDb)))
        limit(x, rate, 0.0)
        return Pcm(x, rate)
    }

    /**
     * What is played: [leadInMs] of silence, then the prompt raised by [gainDb] (the "voice gain" setting) with a
     * limiter after it, so even +12 dB never clips. The "voice volume" setting stays outside (the stream volume).
     */
    fun playback(prompt: Pcm, gainDb: Double, leadInMs: Int): FloatArray {
        val rate = prompt.sampleRate
        val lead = if (rate <= 0) 0 else (leadInMs.coerceAtLeast(0).toLong() * rate / 1000).toInt()
        val out = FloatArray(lead + prompt.samples.size)
        System.arraycopy(prompt.samples, 0, out, lead, prompt.samples.size)
        if (rate > 0) limit(out, rate, gainDb)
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
        val loudest = energies.maxOrNull() ?: return Double.NEGATIVE_INFINITY
        if (loudest <= 0.0) return Double.NEGATIVE_INFINITY
        val floor = loudest * 10.0.pow(-ACTIVE_RANGE_DB / 10.0)
        val active = energies.filter { it >= floor }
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
            if (from > 0) out[k] *= g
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

    // gainDb, then the music player's peak limiter and soft clip: nothing reaches full scale
    private fun limit(x: FloatArray, rate: Int, gainDb: Double) {
        val g = Gain.linear(gainDb)
        val limiter = PeakLimiter(rate)
        for (i in x.indices) {
            val v = x[i] * g
            val gl = limiter.gainFor(abs(v))
            x[i] = PeakLimiter.softClip(v * gl).toFloat()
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
