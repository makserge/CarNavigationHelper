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
    /** 2026-12-09: 6 dB (was 9): at 9 dB nearly every song that is not a loud pop master was limited. */
    const val DEFAULT_GAIN_DB = 6.0

    /** The default of versions up to 2026-12-09f, migrated once to [DEFAULT_GAIN_DB] (see [migratedGain]). */
    const val OLD_DEFAULT_GAIN_DB = 9.0
    const val GAIN_STEP_DB = 0.5

    /** The balance is stored in percent: -100 (left) .. 100 (right). */
    const val BALANCE_MIN = -100
    const val BALANCE_MAX = 100
    const val BALANCE_STEP = 5

    fun clampGain(db: Double): Double =
        if (db.isNaN()) DEFAULT_GAIN_DB else (Math.round(db / GAIN_STEP_DB) * GAIN_STEP_DB).coerceIn(MIN_GAIN_DB, MAX_GAIN_DB)

    /**
     * The one-time migration of a stored preamp: the old default (9 dB) becomes the new default, anything else the owner
     * set stays. Null: nothing to change. The caller runs it only until its done-flag is set, so a 9 dB that the owner
     * chooses later is never touched again.
     */
    fun migratedGain(stored: Double?): Double? = if (stored == OLD_DEFAULT_GAIN_DB) DEFAULT_GAIN_DB else null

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

    /** The usual set of equaliser presets (as on Android and common players), as gains of the ten bands. */
    enum class Preset(val bands: List<Double>) {
        FLAT(List(10) { 0.0 }),
        CLASSICAL(listOf(5.0, 5.0, 4.0, 2.5, 0.5, -2.0, 1.0, 4.0, 4.0, 4.0)),
        DANCE(listOf(6.0, 6.0, 3.0, 0.0, 1.0, 2.0, 3.0, 4.0, 2.5, 1.0)),
        FOLK(listOf(3.0, 3.0, 1.5, 0.0, 0.0, 0.0, 1.0, 2.0, 0.5, -1.0)),
        HEAVY_METAL(listOf(4.0, 4.0, 2.0, 1.0, 5.0, 9.0, 6.0, 3.0, 1.5, 0.0)),
        HIP_HOP(listOf(5.0, 5.0, 4.0, 3.0, 1.5, 0.0, 0.5, 1.0, 2.0, 3.0)),
        JAZZ(listOf(4.0, 4.0, 3.0, 2.0, 0.0, -2.0, 0.0, 2.0, 3.5, 5.0)),
        POP(listOf(-1.0, -1.0, 0.5, 2.0, 3.5, 5.0, 3.0, 1.0, -0.5, -2.0)),
        ROCK(listOf(5.0, 5.0, 4.0, 3.0, 1.0, -1.0, 1.0, 3.0, 4.0, 5.0)),
        FULL_BASS(listOf(12.0, 12.0, 10.0, 8.0, 4.0, 0.0, 0.0, 0.0, 0.0, 0.0)),
        FULL_TREBLE(listOf(0.0, 0.0, 0.0, 0.0, 0.0, 1.0, 4.0, 8.0, 10.0, 12.0)),
        FULL_BASS_TREBLE(listOf(12.0, 12.0, 10.0, 7.0, 2.0, 0.0, 2.0, 7.0, 10.0, 12.0)),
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

/**
 * Safety against hard clipping (pure): below [THRESHOLD] the sample is untouched, above it a smooth knee approaches 1.0
 * and never reaches it. No state, no gain riding, so quiet passages and the sound of a track below the knee are not
 * changed (this is not the removed limiter); it only replaces the harsh square-off of the output stage.
 */
object SoftClip {
    const val THRESHOLD = 0.89

    fun apply(x: Double): Double {
        // A NaN must never reach the output (BASS would play it as noise, and every later filter state would stay NaN)
        if (x.isNaN()) return 0.0
        val a = abs(x)
        if (a <= THRESHOLD) return x
        // Infinity gives tanh = 1; the sum is capped so that rounding can never put the result above full scale
        val y = minOf(1.0, THRESHOLD + (1.0 - THRESHOLD) * tanh((a - THRESHOLD) / (1.0 - THRESHOLD)))
        return if (x < 0) -y else y
    }
}

/** Gain maths (pure, unit-tested). */
object Gain {
    fun linear(db: Double): Double = 10.0.pow(db / 20.0)
    fun db(linear: Double): Double = 20.0 * log10(linear)
}

/**
 * How much gain one song can take through the whole chain (pure, unit-tested). The normalisation limits only its own
 * gain by the song's peak; the track gain, the preamp and an equaliser boost come after it. This rule looks at all of
 * them together and gives the one static gain that is set in front of the equaliser:
 *
 *     wanted  = static gain (normalisation + track gain) + preamp
 *     allowed = max(-peak - highest equaliser boost, [MAX_PLAYED_LUFS] - loudness - equaliser loudness rise)
 *     total   = min(wanted, allowed)
 *
 * With normalisation on ("normalised") the equaliser's loudness rise is taken from every song equally
 * (min(wanted, allowed + rise) - rise), so the loudness matching between songs survives a boosting preset.
 * (Until 2026-12-21 the whole peak boost was taken from every song: FULL_TREBLE cut all music by 12.9 dB, though it
 * raises the loudness only by about 5 dB.)
 *
 * So a song is never raised above full scale, except while it plays no louder than [MAX_PLAYED_LUFS]: then only short
 * peaks reach the soft knee ([SoftClip]), as with the default preamp on a dynamic song. With the default settings and
 * a flat equaliser the result is the wanted gain, unchanged.
 */
object Headroom {
    /** The loudness up to which peaks may go into the soft knee: what the defaults give (-18 LUFS target + 6 dB preamp). */
    const val MAX_PLAYED_LUFS = -12.0

    private const val RESPONSE_RATE = 48_000

    // 1/6 octave from 20 Hz to 20 kHz, plus the band centres
    private val GRID_HZ: List<Double> =
        (0..60).map { 20.0 * 2.0.pow(it / 6.0) }.filter { it <= 20_000.0 } + Equalizer.FREQUENCIES_HZ

    /** The highest boost of the equaliser curve of [sound] in dB: 0 when it is off, flat or only cuts. */
    fun eqBoostDb(sound: MusicSound): Double {
        if (!sound.eqEnabled) return 0.0
        val bands = Equalizer.normalize(sound.bandsDb)
        if (bands.all { it <= 0.0 }) return 0.0
        return GRID_HZ.maxOf { Biquad.responseDb(bands, it, RESPONSE_RATE) }.coerceAtLeast(0.0)
    }

    // BS.1770 K-weighting at 48 kHz: the high shelf (+4 dB above ~1.5 kHz) and the RLB high-pass (~38 Hz)
    private val K_SHELF = BiquadCoefficients(1.53512485958697, -2.69169618940638, 1.19839281085285, -1.69065929318241, 0.73248077421585)
    private val K_HIGH_PASS = BiquadCoefficients(1.0, -2.0, 1.0, -1.99004745483398, 0.99007225036621)

    // 1/24 octave from 20 Hz to 20 kHz, each point with its K-weighted share of a pink spectrum (equal power per octave)
    private val LOUDNESS_GRID_HZ: List<Double> = (0..240).map { 20.0 * 2.0.pow(it / 24.0) }.filter { it <= 20_000.0 }
    private val LOUDNESS_WEIGHTS: List<Double> = LOUDNESS_GRID_HZ.map {
        Gain.linear(2.0 * (Biquad.magnitudeDb(K_SHELF, it, RESPONSE_RATE) + Biquad.magnitudeDb(K_HIGH_PASS, it, RESPONSE_RATE)))
    }

    /**
     * How much the equaliser of [sound] raises the loudness (K-weighted power, as LUFS measures it) of music with a pink
     * spectrum, in dB: 0 when it is off, flat or only cuts, never more than [eqBoostDb]. A narrow or treble boost raises
     * the peak a lot but the loudness far less (FULL_TREBLE: +12 dB peak, about +5 dB loudness).
     */
    fun eqLoudnessDb(sound: MusicSound): Double {
        if (!sound.eqEnabled) return 0.0
        val bands = Equalizer.normalize(sound.bandsDb)
        if (bands.all { it <= 0.0 }) return 0.0
        var weighted = 0.0
        var total = 0.0
        for (i in LOUDNESS_GRID_HZ.indices) {
            val w = LOUDNESS_WEIGHTS[i]
            weighted += w * Gain.linear(2.0 * Biquad.responseDb(bands, LOUDNESS_GRID_HZ[i], RESPONSE_RATE))
            total += w
        }
        return (10.0 * log10(weighted / total)).coerceIn(0.0, eqBoostDb(sound))
    }

    /**
     * The static gain to set in front of the chain, at most [wantedStaticDb] (normalisation + track gain).
     * [lufs] and [peak] (linear) are those of the song; a [peak] that is unknown counts as full scale.
     *
     * The room of a song is either its peaks after the highest equaliser boost staying at full scale, or its loudness
     * after the equaliser's loudness rise ([eqLoudnessDb], not the peak boost) staying at [MAX_PLAYED_LUFS].
     */
    fun staticGainDb(wantedStaticDb: Double, lufs: Double, peak: Double?, sound: MusicSound, normalised: Boolean = false): Double {
        val preampDb = MusicSoundRules.clampGain(sound.gainDb)
        val peakDb = if (peak != null && peak > 0.0) Gain.db(peak) else 0.0
        val boostDb = eqBoostDb(sound)
        val loudDb = eqLoudnessDb(sound)
        val roomDb = maxOf(-peakDb - boostDb, MAX_PLAYED_LUFS - lufs - loudDb)
        // Normalised: the loudness rise of the equaliser is taken from every song equally, so songs of different loudness
        // still play equally loud (room + loudDb is the flat room, except where the peak boost is the tighter bound).
        // Not normalised: only what does not fit into the room of the song is taken (a dynamic song keeps its level)
        return if (normalised) minOf(wantedStaticDb + preampDb, roomDb + loudDb) - loudDb - preampDb
        else minOf(wantedStaticDb + preampDb, roomDb) - preampDb
    }

    /**
     * How far (dB, 0 when it does not) the peaks of a song with [peak] would go over full scale at the end of the chain
     * for the static gain [staticDb] (as returned by [staticGainDb]), the preamp and the equaliser boost of [sound].
     * Where the soft knee ([SoftClip]) starts to work.
     */
    fun overDb(staticDb: Double, peak: Double?, sound: MusicSound): Double {
        val peakDb = if (peak != null && peak > 0.0) Gain.db(peak) else 0.0
        return (peakDb + staticDb + MusicSoundRules.clampGain(sound.gainDb) + eqBoostDb(sound)).coerceAtLeast(0.0)
    }
}

/**
 * Applies a [MusicSound] to interleaved float samples (pure Kotlin, unit-tested): equaliser, preamp, balance. A new [target] is reached smoothly (the band gains move at most [BAND_DB_PER_SECOND], the preamp and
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
    // The first block starts at the target bands (no fade-in of the equaliser at a song start, no per-block rebuild)
    private var seeded = false
    // Transposed direct form II state per channel and band
    private val z1 = DoubleArray(channels * bandCount)
    private val z2 = DoubleArray(channels * bandCount)
    private var preampNow = Double.NaN
    private var leftNow = Double.NaN
    private var rightNow = Double.NaN
    private val activeBands = IntArray(bandCount)

    /** Processes [frames] frames of [buffer] (channels interleaved) in place. */
    fun process(buffer: FloatArray, frames: Int) {
        if (channels <= 0 || frames <= 0) return
        val t = target
        if (!seeded) { seedBands(t); seeded = true }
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
            for (ch in 0 until channels) {
                var x = buffer[index + ch].toDouble()
                // A NaN or infinite sample (a broken decoder) must not enter the filters: their state would stay NaN and the music would stay silent
                if (!x.isFinite()) x = 0.0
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
                buffer[index + ch] = SoftClip.apply(x).toFloat()
            }
            index += channels
        }
        preampNow = preampTarget; leftNow = leftTarget; rightNow = rightTarget
    }

    private fun seedBands(t: MusicSound) {
        for (i in 0 until bandCount) {
            val want = if (t.eqEnabled) Equalizer.clampBand(t.bandsDb.getOrElse(i) { 0.0 }) else 0.0
            bandsNow[i] = want
            coefficients[i] = Biquad.peaking(Equalizer.FREQUENCIES_HZ[i], want, Equalizer.Q, sampleRate)
        }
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
