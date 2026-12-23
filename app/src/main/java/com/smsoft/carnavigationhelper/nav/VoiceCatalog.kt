package com.smsoft.carnavigationhelper.nav

import java.util.Locale
import java.util.MissingResourceException

/**
 * A voice of a speech engine, as plain data (android.speech.tts.Voice cannot be built in unit tests). [quality] and
 * [latency] use the Voice.QUALITY_* / LATENCY_* numbers; [notInstalled] is the engine's "notInstalled" feature.
 */
data class VoiceInfo(
    val name: String,
    val localeTag: String,
    val quality: Int = QUALITY_NORMAL,
    val latency: Int = LATENCY_NORMAL,
    val requiresNetwork: Boolean = false,
    val notInstalled: Boolean = false,
) {
    companion object {
        // Same numbers as android.speech.tts.Voice
        const val QUALITY_VERY_LOW = 100
        const val QUALITY_LOW = 200
        const val QUALITY_NORMAL = 300
        const val QUALITY_HIGH = 400
        const val QUALITY_VERY_HIGH = 500
        const val LATENCY_NORMAL = 300
    }
}

/** The voice choice of the user: engine package (null = system default), voice per language (null = automatic). */
data class VoiceSelection(
    val engine: String? = null,
    val voiceEnglish: String? = null,
    val voiceGerman: String? = null,
) {
    fun voiceFor(language: NavLanguage): String? = when (language) {
        NavLanguage.ENGLISH -> voiceEnglish
        NavLanguage.GERMAN -> voiceGerman
    }
}

/** Which voice speaks a language (pure, unit-tested). */
object VoiceRanking {
    /** The locale the prompts of [language] are written for. */
    fun targetTag(language: NavLanguage): String = when (language) {
        NavLanguage.ENGLISH -> "en-US"
        NavLanguage.GERMAN -> "de-DE"
    }

    // iso3 is a pure function of the tag, and slow on the box (Locale + ICU lookups, string case mapping): computed once
    // per tag. The tags are the few locales of the installed voices, so the map stays small
    private val iso3Memo = java.util.concurrent.ConcurrentHashMap<String, Pair<String, String>>()

    /** ISO-3 language and country of [tag] ("de-DE", "de_DE", "deu-DEU" all give deu/DEU); empty when unknown. */
    fun iso3(tag: String): Pair<String, String> = iso3Memo[tag] ?: iso3Uncached(tag).also { if (iso3Memo.size < ISO3_MEMO_MAX) iso3Memo[tag] = it }

    private const val ISO3_MEMO_MAX = 4096

    internal fun iso3Uncached(tag: String): Pair<String, String> {
        // Parsed by hand: a three-letter country ("DEU") is no valid language tag region
        val parts = tag.split('-', '_').filter { it.isNotEmpty() }
        val rawLang = parts.getOrNull(0).orEmpty().lowercase(Locale.ROOT)
        val rawCountry = parts.drop(1).firstOrNull { it.length == 2 || it.length == 3 && it.all(Char::isLetter) }.orEmpty().uppercase(Locale.ROOT)
        val lang = if (rawLang.length == 2) try { Locale(rawLang).isO3Language } catch (_: MissingResourceException) { rawLang } else rawLang
        val country = if (rawCountry.length == 2) try { Locale("", rawCountry).isO3Country } catch (_: MissingResourceException) { rawCountry } else rawCountry
        return lang.lowercase(Locale.ROOT) to country.uppercase(Locale.ROOT)
    }

    fun sameLanguage(voice: VoiceInfo, language: NavLanguage): Boolean {
        val l = iso3(voice.localeTag).first
        return l.isNotEmpty() && l == iso3(targetTag(language)).first
    }

    fun exactLocale(voice: VoiceInfo, language: NavLanguage): Boolean = iso3(voice.localeTag) == iso3(targetTag(language))

    /** Whether [voice] can render now: installed, and offline or the network is up. */
    fun usable(voice: VoiceInfo, networkUp: Boolean): Boolean = !voice.notInstalled && (!voice.requiresNetwork || networkUp)

    /**
     * The best voice for [language]: the exact locale (de-DE, en-US) before others of the language, an offline voice
     * before a network one (a network voice only when the network is up, and it is not reliable while driving), then
     * the higher quality, the lower latency, the engine's own default for the language, the name. Null when the
     * engine has no usable voice for the language.
     */
    fun best(voices: List<VoiceInfo>, language: NavLanguage, networkUp: Boolean, engineDefault: String? = null): VoiceInfo? =
        voices.filter { sameLanguage(it, language) && usable(it, networkUp) }
            .sortedWith(
                compareByDescending<VoiceInfo> { exactLocale(it, language) }
                    .thenBy { it.requiresNetwork }
                    .thenByDescending { it.quality }
                    .thenBy { it.latency }
                    .thenByDescending { it.name == engineDefault }
                    .thenBy { it.name }
            )
            .firstOrNull()

    /** The voice that speaks: [stored] when it still exists and works, else [best]. */
    data class Resolution(val voice: VoiceInfo?, val storedMissing: Boolean)

    fun resolve(stored: String?, voices: List<VoiceInfo>, language: NavLanguage, networkUp: Boolean, engineDefault: String? = null): Resolution {
        if (!stored.isNullOrBlank()) {
            val v = voices.firstOrNull { it.name == stored }
            if (v != null && !v.notInstalled && sameLanguage(v, language)) {
                // A chosen network voice while offline: the best offline one speaks meanwhile, the choice stays
                if (usable(v, networkUp)) return Resolution(v, storedMissing = false)
                return Resolution(best(voices, language, networkUp, engineDefault), storedMissing = false)
            }
            return Resolution(best(voices, language, networkUp, engineDefault), storedMissing = true)
        }
        return Resolution(best(voices, language, networkUp, engineDefault), storedMissing = false)
    }
}

/**
 * [VoiceRanking.resolve] computed once per voice list and inputs (stored choice, language, network, engine default) and
 * kept until the voice list changes ([setVoices] with a different list clears it). Gives the same voice as calling
 * [VoiceRanking.resolve] each time; only the ranking work is saved. Not thread-safe: the speaker uses it on the main thread.
 */
class VoiceResolveCache {
    private data class Key(val stored: String?, val language: NavLanguage, val networkUp: Boolean, val engineDefault: String?)

    var voices: List<VoiceInfo> = emptyList()
        private set
    private val memo = HashMap<Key, VoiceRanking.Resolution>()

    /** How many times the ranking really ran (for the tests and the diagnostics). */
    var computations = 0
        private set

    /** A new voice list; true when it differs from the one before (the cached results are dropped then). */
    fun setVoices(list: List<VoiceInfo>): Boolean {
        if (list == voices) return false
        voices = list
        memo.clear()
        return true
    }

    fun resolve(stored: String?, language: NavLanguage, networkUp: Boolean, engineDefault: String?): VoiceRanking.Resolution =
        memo.getOrPut(Key(stored, language, networkUp, engineDefault)) {
            computations++
            VoiceRanking.resolve(stored, voices, language, networkUp, engineDefault)
        }
}

/**
 * Which voice is set on which engine instance: TextToSpeech.setVoice is a binder call into the speech service that loads
 * the voice (200-400 ms on the box) and the engine keeps the voice until it is changed, so it is only asked for when
 * the voice or the engine instance changed. [clear] when something else (setLanguage, a failed setVoice) changed the
 * engine's voice.
 */
class VoiceApplier {
    private var engine: Any? = null
    private var name: String? = null

    /** True when [voiceName] is on [engine]: already set before, or [set] (the real setVoice) succeeded now. */
    fun apply(engine: Any, voiceName: String, set: () -> Boolean): Boolean {
        if (this.engine === engine && name == voiceName) return true
        val ok = try { set() } catch (_: Exception) { false }
        if (ok) {
            this.engine = engine
            name = voiceName
        } else {
            clear()
        }
        return ok
    }

    fun clear() {
        engine = null
        name = null
    }
}

/** How a voice is shown in the list (pure, unit-tested); the words come from the string resources. */
object VoiceLabels {
    enum class Quality { VERY_HIGH, HIGH, NORMAL, LOW }

    fun quality(q: Int): Quality = when {
        q >= VoiceInfo.QUALITY_VERY_HIGH -> Quality.VERY_HIGH
        q >= VoiceInfo.QUALITY_HIGH -> Quality.HIGH
        q >= VoiceInfo.QUALITY_NORMAL -> Quality.NORMAL
        else -> Quality.LOW
    }

    /** One row: [number] counts the voices of the same locale (1, 2, ...), in the order of the list. */
    data class Row(val voice: VoiceInfo, val localeTag: String, val number: Int, val quality: Quality)

    /**
     * The voices of [language] for the list: the exact locale first, then the other countries; inside a locale the
     * offline voices first, then by name. Voices that are not installed are left out (the install button gets them).
     */
    fun rows(voices: List<VoiceInfo>, language: NavLanguage): List<Row> {
        val sorted = voices.filter { VoiceRanking.sameLanguage(it, language) && !it.notInstalled }
            .sortedWith(
                compareByDescending<VoiceInfo> { VoiceRanking.exactLocale(it, language) }
                    .thenBy { normalTag(it.localeTag) }
                    .thenBy { it.requiresNetwork }
                    .thenBy { it.name }
            )
        val counters = HashMap<String, Int>()
        return sorted.map { v ->
            val tag = normalTag(v.localeTag)
            val n = (counters[tag] ?: 0) + 1
            counters[tag] = n
            Row(v, tag, n, quality(v.quality))
        }
    }

    enum class Gender { FEMALE, MALE, UNKNOWN }

    // Google speech engine voices end in a code ("en-us-x-iol-local"); the engine publishes no gender, these codes are known
    private val FEMALE_CODES = setOf("iob", "iog", "tpc", "tpf", "sfg", "enb", "dea", "deb")
    private val MALE_CODES = setOf("iol", "iom", "tpd", "nfh", "dee")

    /** Woman / man from the voice name when it says so ("female", "male", a known engine code); else unknown. */
    fun genderOf(v: VoiceInfo): Gender {
        val n = v.name.lowercase(Locale.ROOT)
        val parts = n.split('-', '_', '#', ' ')
        return when {
            parts.any { it == "female" } || n.contains("female") -> Gender.FEMALE
            parts.any { it == "male" } -> Gender.MALE
            parts.any { it in FEMALE_CODES } -> Gender.FEMALE
            parts.any { it in MALE_CODES } -> Gender.MALE
            else -> Gender.UNKNOWN
        }
    }

    /**
     * The short list: the best installed voice of [language] for a woman and for a man (exact locale, offline, quality,
     * latency); when one of them cannot be told, the best remaining voice stands in. At most two voices.
     */
    fun shortlist(voices: List<VoiceInfo>, language: NavLanguage): List<VoiceInfo> {
        val ranked = voices.filter { VoiceRanking.sameLanguage(it, language) && !it.notInstalled }
            .sortedWith(
                compareByDescending<VoiceInfo> { VoiceRanking.exactLocale(it, language) }
                    .thenBy { it.requiresNetwork }
                    .thenByDescending { it.quality }
                    .thenBy { it.latency }
                    .thenBy { it.name }
            )
        val woman = ranked.firstOrNull { genderOf(it) == Gender.FEMALE }
        val man = ranked.firstOrNull { genderOf(it) == Gender.MALE }
        val picked = listOfNotNull(woman, man).toMutableList()
        for (v in ranked) { if (picked.size >= 2) break; if (v !in picked) picked += v }
        return picked
    }

    /** "de" + "DE" gives "de-DE", "de" + "" gives "de". */
    fun tagOf(language: String, country: String): String = listOf(language, country).filter { it.isNotEmpty() }.joinToString("-")

    /** "de_DE" and "de-de" both give "de-DE". */
    fun normalTag(tag: String): String {
        val parts = tag.split('-', '_').filter { it.isNotEmpty() }
        return tagOf(parts.getOrNull(0).orEmpty().lowercase(Locale.ROOT), parts.getOrNull(1).orEmpty().uppercase(Locale.ROOT))
    }

    /** "German (Germany)" in [display]'s language. */
    fun localeName(tag: String, display: Locale): String {
        val parts = normalTag(tag).split('-')
        val locale = Locale(parts[0], parts.getOrNull(1).orEmpty())
        return locale.getDisplayName(display).replaceFirstChar { if (it.isLowerCase()) it.titlecase(display) else it.toString() }
    }
}
