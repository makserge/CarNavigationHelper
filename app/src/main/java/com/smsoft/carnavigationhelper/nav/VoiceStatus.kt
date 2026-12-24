package com.smsoft.carnavigationhelper.nav

/**
 * Whether the voice guidance can speak, as the speech engine itself reports it. The app leaves it in its no_backup
 * folder for the box's installer (setup-pi.sh --check), which cannot ask an engine. Pure, unit-tested.
 */
data class VoiceStatus(val language: NavLanguage, val verdict: Verdict, val engine: String?, val voice: String?) {
    enum class Verdict(val tag: String) {
        /** An installed voice speaks without a network. */
        OFFLINE("offline"),

        /** The engine accepts the language but lists no voices, so nothing is known about the network. */
        LANGUAGE_ONLY("language_only"),

        /** Only a network voice: silent, or in another language, without a connection. */
        NETWORK("network"),
        MISSING("missing"),
        NO_ENGINE("no_engine"),
    }

    fun text(epochSeconds: Long): String =
        "language=${language.tag}\nverdict=${verdict.tag}\nengine=${engine.orEmpty()}\nvoice=${voice.orEmpty()}\ntime=$epochSeconds\n"

    companion object {
        const val FILE_NAME = "voice_status"

        fun of(
            language: NavLanguage,
            engineReady: Boolean,
            engine: String?,
            voices: List<VoiceInfo>,
            stored: String?,
            languageAvailable: Boolean,
        ): VoiceStatus {
            if (!engineReady) return VoiceStatus(language, Verdict.NO_ENGINE, engine, null)
            VoiceRanking.resolve(stored, voices, language, networkUp = false).voice
                ?.let { return VoiceStatus(language, Verdict.OFFLINE, engine, it.name) }
            VoiceRanking.resolve(stored, voices, language, networkUp = true).voice
                ?.let { return VoiceStatus(language, Verdict.NETWORK, engine, it.name) }
            val verdict = if (voices.isEmpty() && languageAvailable) Verdict.LANGUAGE_ONLY else Verdict.MISSING
            return VoiceStatus(language, verdict, engine, null)
        }
    }
}
