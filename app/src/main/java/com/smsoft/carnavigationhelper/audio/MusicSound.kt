package com.smsoft.carnavigationhelper.audio

import java.util.Locale
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.log10
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.math.tanh

/**
 * The sound settings of the app's own music player (pure): a preamp gain, the channel balance and a 10-band
 * equaliser. [MusicSoundProcessor] applies them to the decoded samples.
 */
data class MusicSound(
    val gainDb: Double = MusicSoundRules.DEFAULT_GAIN_DB,
    /** -1 = left only, 0 = centre, +1 = right only. */
    val balance: Double = 0.0,
    val eqEnabled: Boolean = true,
    /** One gain per band of [Equalizer.FREQUENCIES_HZ], in dB. */
    val bandsDb: List<Double> = Equalizer.FLAT,
)

/** Limits and defaults of the music sound settings (pure, unit-tested). */
object MusicSoundRules {
    const val MIN_GAIN_DB = 0.0
    const val MAX_GAIN_DB = 12.0
    const val DEFAULT_GAIN_DB = 9.0
    const val GAIN_STEP_DB = 0.5

    /** The balance is stored in percent: -100 (left) .. 100 (right). */
    const val BALANCE_MIN = -100
    const val BALANCE_MAX = 100
    const val BALANCE_STEP = 5

    fun clampGain(db: Double): Double =
        if (db.isNaN()) DEFAULT_GAIN_DB else (Math.round(db / GAIN_STEP_DB) * GAIN_STEP_DB).coerceIn(MIN_GAIN_DB, MAX_GAIN_DB)

    fun clampBalance(percent: Int): Int = percent.coerceIn(BALANCE_MIN, BALANCE_MAX)

    fun balanceOf(percent: Int): Double = clampBalance(percent) / 100.0
}

/** The 10-band graphic equaliser: bands, limits, presets and the stored text form (pure, unit-tested). */
object Equalizer {
    val FREQUENCIES_HZ: List<Double> = listOf(31.0, 62.0, 125.0, 250.0, 500.0, 1000.0, 2000.0, 4000.0, 8000.0, 16000.0)
    val BAND_COUNT: Int = FREQUENCIES_HZ.size
    const val MIN_DB = -12.0
    const val MAX_DB = 12.0
    const val STEP_DB = 0.5

    /** About one octave wide, so that neighbouring bands meet near their -3 dB points. */
    const val Q = 1.41

    val FLAT: List<Double> = List(FREQUENCIES_HZ.size) { 0.0 }

    enum class Preset(val bands: List<Double>) {
        FLAT(List(10) { 0.0 }),
        BASS_BOOST(listOf(6.0, 5.0, 4.0, 2.0, 0.5, 0.0, 0.0, 0.0, 0.0, 0.0)),
        VOCAL(listOf(-2.0, -2.0, -1.0, 0.0, 2.0, 4.0, 4.0, 2.5, 0.0, -1.0)),
        LOUDNESS(listOf(6.0, 4.5, 2.0, 0.0, -1.0, 0.0, 0.5, 2.5, 4.0, 5.0)),
    }

    /** The preset whose bands are exactly [bands], null for a custom setting. */
    fun presetOf(bands: List<Double>): Preset? = Preset.entries.firstOrNull { it.bands == bands.map(::clampBand) }

    /** Snapped to [STEP_DB] and kept inside [MIN_DB]..[MAX_DB]; NaN gives 0. */
    fun clampBand(db: Double): Double =
        if (db.isNaN()) 0.0 else (Math.round(db / STEP_DB) * STEP_DB).coerceIn(MIN_DB, MAX_DB) + 0.0

    /** The stored text: the ten gains, comma separated. */
    fun encode(bands: List<Double>): String =
        normalize(bands).joinToString(",") { String.format(Locale.ROOT, "%.1f", it) }

    /** Reads [encode]. Anything that is not ten numbers gives [FLAT]; each value is clamped. */
    fun decode(text: String?): List<Double> {
        val parts = text?.split(",")?.map { it.trim().toDoubleOrNull() } ?: return FLAT
        if (parts.size != BAND_COUNT || parts.any { it == null }) return FLAT
        return parts.map { clampBand(it!!) }
    }

    /** Exactly [BAND_COUNT] clamped values: missing ones are 0, extra ones are dropped. */
    fun normalize(bands: List<Double>): List<Double> = List(BAND_COUNT) { i -> clampBand(bands.getOrElse(i) { 0.0 }) }

    /** A gain as shown next to a slider: "0", "+3", "-4.5". */
    fun formatDb(db: Double): String {
        val v = clampBand(db)
        if (v == 0.0) return "0"
        val text = if (v % 1.0 == 0.0) v.toInt().toString().removePrefix("-") else String.format(Locale.ROOT, "%.1f", abs(v))
        return (if (v > 0) "+" else "-") + text
    }

    /** Short label of a band: "31", "500", "1k", "16k". */
    fun label(freqHz: Double): String =
        if (freqHz >= 1000) "${(freqHz / 1000).roundToInt()}k" else freqHz.roundToInt().toString()
}

/** Normalised biquad coefficients (a0 = 1). */
data class BiquadCoefficients(val b0: Double, val b1: Double, val b2: Double, val a1: Double, val a2: Double) {
    val isIdentity: Boolean get() = b0 == 1.0 && b1 == 0.0 && b2 == 0.0 && a1 == 0.0 && a2 == 0.0
}

/** Filter maths (pure, unit-tested): peaking filters after the RBJ audio EQ cookbook and their response. */
object Biquad {
    val IDENTITY = BiquadCoefficients(1.0, 0.0, 0.0, 0.0, 0.0)

    /** A band is only used well below the Nyquist frequency (a 16 kHz band needs at least 44.1 kHz). */
    fun usable(freqHz: Double, sampleRate: Int): Boolean = sampleRate > 0 && freqHz < 0.45 * sampleRate

    /** Peaking filter: [gainDb] at [freqHz], unity far from it. Unity (identity) for 0 dB or an unusable band. */
    fun peaking(freqHz: Double, gainDb: Double, q: Double, sampleRate: Int): BiquadCoefficients {
        if (gainDb == 0.0 || !usable(freqHz, sampleRate)) return IDENTITY
        val a = 10.0.pow(gainDb / 40.0)
        val w0 = 2.0 * PI * freqHz / sampleRate
        val alpha = sin(w0) / (2.0 * q)
        val cw = cos(w0)
        val a0 = 1.0 + alpha / a
        return BiquadCoefficients(
            b0 = (1.0 + alpha * a) / a0,
            b1 = (-2.0 * cw) / a0,
            b2 = (1.0 - alpha * a) / a0,
            a1 = (-2.0 * cw) / a0,
            a2 = (1.0 - alpha / a) / a0,
        )
    }

    /** Gain of the filter at [freqHz] in dB. */
    fun magnitudeDb(c: BiquadCoefficients, freqHz: Double, sampleRate: Int): Double {
        val w = 2.0 * PI * freqHz / sampleRate
        val c1 = cos(w); val s1 = sin(w); val c2 = cos(2 * w); val s2 = sin(2 * w)
        val nr = c.b0 + c.b1 * c1 + c.b2 * c2
        val ni = -(c.b1 * s1 + c.b2 * s2)
        val dr = 1.0 + c.a1 * c1 + c.a2 * c2
        val di = -(c.a1 * s1 + c.a2 * s2)
        val num = sqrt(nr * nr + ni * ni)
        val den = sqrt(dr * dr + di * di)
        return 20.0 * log10(num / den)
    }

    /** Gain of a whole equaliser setting at [freqHz] in dB (the bands in series). */
    fun responseDb(bandsDb: List<Double>, freqHz: Double, sampleRate: Int): Double =
        Equalizer.FREQUENCIES_HZ.indices.sumOf { i ->
            magnitudeDb(peaking(Equalizer.FREQUENCIES_HZ[i], bandsDb.getOrElse(i) { 0.0 }, Equalizer.Q, sampleRate), freqHz, sampleRate)
        }
}

/** Channel balance law (pure, unit-tested): the centre keeps both sides at full level, a side fades the other out. */
object Balance {
    /** Linear gains (left, right) for [balance] -1..1. Only the side away from the balance is lowered (cosine law). */
    fun gains(balance: Double): Pair<Double, Double> {
        val b = if (balance.isNaN()) 0.0 else balance.coerceIn(-1.0, 1.0)
        val left = if (b <= 0.0) 1.0 else cos(b * PI / 2.0).coerceAtLeast(0.0)
        val right = if (b >= 0.0) 1.0 else cos(-b * PI / 2.0).coerceAtLeast(0.0)
        return left to right
    }
}

/** Gain maths (pure, unit-tested). */
object Gain {
    fun linear(db: Double): Double = 10.0.pow(db / 20.0)
    fun db(linear: Double): Double = 20.0 * log10(linear)
}

/**
 * Peak limiter with a soft clip after it (pure, unit-tested): the gain drops at once when a frame would go above
 * [THRESHOLD] and recovers within [RELEASE_SECONDS]. Whatever comes in, nothing reaches full scale, so a boost never
 * clips hard.
 */
class PeakLimiter(sampleRate: Int) {
    companion object {
        /** About -0.5 dBFS. */
        const val THRESHOLD = 0.944
        const val RELEASE_SECONDS = 0.25

        /** Below this the soft clip leaves the signal untouched; above it bends towards (never reaching) 1.0. */
        const val KNEE = 0.95

        fun softClip(x: Double): Double {
            if (x.isNaN()) return 0.0
            val a = abs(x)
            if (a <= KNEE) return x
            val bent = KNEE + (1.0 - KNEE) * tanh((a - KNEE) / (1.0 - KNEE))
            // tanh reaches 1.0 in double precision for big inputs: stay just below full scale
            val y = minOf(bent, 0.9999)
            return if (x < 0) -y else y
        }
    }

    private val release = exp(-1.0 / (RELEASE_SECONDS * sampleRate.coerceAtLeast(1)))
    private var gain = 1.0

    /** The gain for a frame whose loudest sample is [peak] (absolute value). */
    fun gainFor(peak: Double): Double {
        val needed = if (peak > THRESHOLD) THRESHOLD / peak else 1.0
        gain = if (needed < gain) needed else needed - (needed - gain) * release
        return gain
    }

    fun reset() {
        gain = 1.0
    }
}

/**
 * Applies a [MusicSound] to interleaved float samples (pure Kotlin, unit-tested): equaliser, preamp, balance, then the
 * [PeakLimiter]. A new [target] is reached smoothly (the band gains move at most [BAND_DB_PER_SECOND], the preamp and
 * the balance glide over one block), so a changed setting never clicks. Call [process] from one thread only; [target]
 * may be set from any thread.
 */
class MusicSoundProcessor(private val sampleRate: Int, val channels: Int) {
    companion object {
        const val BAND_DB_PER_SECOND = 48.0
    }

    @Volatile
    var target: MusicSound = MusicSound()

    private val bandCount = Equalizer.BAND_COUNT
    private val bandsNow = DoubleArray(bandCount)
    private val coefficients = Array(bandCount) { Biquad.IDENTITY }
    // Transposed direct form II state per channel and band
    private val z1 = DoubleArray(channels * bandCount)
    private val z2 = DoubleArray(channels * bandCount)
    private var preampNow = Double.NaN
    private var leftNow = Double.NaN
    private var rightNow = Double.NaN
    private val limiter = PeakLimiter(sampleRate)
    private val frame = DoubleArray(channels.coerceAtLeast(1))
    private val activeBands = IntArray(bandCount)

    /** Processes [frames] frames of [buffer] (channels interleaved) in place. */
    fun process(buffer: FloatArray, frames: Int) {
        if (channels <= 0 || frames <= 0) return
        val t = target
        updateBands(t, frames)
        val preampTarget = Gain.linear(MusicSoundRules.clampGain(t.gainDb))
        val (leftTarget, rightTarget) = Balance.gains(t.balance)
        if (preampNow.isNaN()) {
            preampNow = preampTarget; leftNow = leftTarget; rightNow = rightTarget
        }
        val preampStep = (preampTarget - preampNow) / frames
        val leftStep = (leftTarget - leftNow) / frames
        val rightStep = (rightTarget - rightNow) / frames
        var activeCount = 0
        for (b in 0 until bandCount) if (!coefficients[b].isIdentity) activeBands[activeCount++] = b
        var index = 0
        for (f in 0 until frames) {
            preampNow += preampStep
            leftNow += leftStep
            rightNow += rightStep
            var peak = 0.0
            for (ch in 0 until channels) {
                var x = buffer[index + ch].toDouble()
                for (k in 0 until activeCount) {
                    val b = activeBands[k]
                    val c = coefficients[b]
                    val s = ch * bandCount + b
                    val y = c.b0 * x + z1[s]
                    z1[s] = c.b1 * x - c.a1 * y + z2[s]
                    z2[s] = c.b2 * x - c.a2 * y
                    x = y
                }
                x *= preampNow
                if (channels >= 2) {
                    if (ch == 0) x *= leftNow else if (ch == 1) x *= rightNow
                }
                frame[ch] = x
                val a = abs(x)
                if (a > peak) peak = a
            }
            val g = limiter.gainFor(peak)
            for (ch in 0 until channels) {
                buffer[index + ch] = PeakLimiter.softClip(frame[ch] * g).toFloat()
            }
            index += channels
        }
        preampNow = preampTarget; leftNow = leftTarget; rightNow = rightTarget
    }

    // The band gains move towards the target by at most BAND_DB_PER_SECOND; changed bands get new coefficients
    private fun updateBands(t: MusicSound, frames: Int) {
        val maxStep = BAND_DB_PER_SECOND * frames / sampleRate.coerceAtLeast(1)
        for (i in 0 until bandCount) {
            val want = if (t.eqEnabled) Equalizer.clampBand(t.bandsDb.getOrElse(i) { 0.0 }) else 0.0
            val now = bandsNow[i]
            if (now == want) continue
            val next = if (abs(want - now) <= maxStep) want else now + Math.copySign(maxStep, want - now)
            bandsNow[i] = next
            coefficients[i] = Biquad.peaking(Equalizer.FREQUENCIES_HZ[i], next, Equalizer.Q, sampleRate)
            if (coefficients[i].isIdentity) {
                // The band is off again: its filter state is dropped (it holds only decaying history)
                for (ch in 0 until channels) { z1[ch * bandCount + i] = 0.0; z2[ch * bandCount + i] = 0.0 }
            }
        }
    }
}
