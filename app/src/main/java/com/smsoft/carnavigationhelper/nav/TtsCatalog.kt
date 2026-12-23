package com.smsoft.carnavigationhelper.nav

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.speech.tts.TextToSpeech
import android.speech.tts.TextToSpeech.Engine.KEY_FEATURE_NOT_INSTALLED

/** An installed speech engine: [name] is its package, [label] what the system shows. */
data class TtsEngineEntry(val name: String, val label: String)

/** The engine selector is only worth showing when there is a real choice: more than one engine installed. */
fun showEngineChoice(engines: List<TtsEngineEntry>): Boolean = engines.size > 1

/** What the settings show: the installed engines, the default one, and the voices of [engine]. */
data class TtsCatalogData(
    val engines: List<TtsEngineEntry>,
    val defaultEngine: String?,
    val engine: String?,
    val voices: List<VoiceInfo>,
    val engineDefaultVoice: String?,
    val ok: Boolean,
)

/**
 * Reads the engines and the voices of one engine for the settings screen: starts the engine ([enginePackage], null =
 * system default), reads everything, shuts it down and calls [onLoaded] once on the main thread. [release] cancels.
 */
class TtsCatalog(context: Context, enginePackage: String?, private val onLoaded: (TtsCatalogData) -> Unit) {
    private val main = Handler(Looper.getMainLooper())
    private var tts: TextToSpeech? = null
    private var done = false

    init {
        val listener = TextToSpeech.OnInitListener { status -> main.post { loaded(status, enginePackage) } }
        tts = try {
            if (enginePackage.isNullOrBlank()) TextToSpeech(context.applicationContext, listener)
            else TextToSpeech(context.applicationContext, listener, enginePackage)
        } catch (e: Exception) {
            main.post { finish(TtsCatalogData(emptyList(), null, enginePackage, emptyList(), null, ok = false)) }
            null
        }
    }

    // The voice list is a large parcel (0.4-1 s on the box): read on a thread of its own, the result comes on the main thread
    private fun loaded(status: Int, enginePackage: String?) {
        val engine = tts ?: return
        if (done) return
        Thread({
            val data = read(engine, status, enginePackage)
            main.post { if (tts === engine) finish(data) }
        }, "TtsCatalog").apply { isDaemon = true }.start()
    }

    private fun read(engine: TextToSpeech, status: Int, enginePackage: String?): TtsCatalogData {
        return try {
            val engines = engine.engines.orEmpty().map { TtsEngineEntry(it.name, it.label ?: it.name) }
            val voices = if (status == TextToSpeech.SUCCESS) engine.voices.orEmpty().map { v ->
                VoiceInfo(
                    name = v.name,
                    localeTag = v.locale?.let { VoiceLabels.tagOf(it.language, it.country) } ?: "",
                    quality = v.quality,
                    latency = v.latency,
                    requiresNetwork = v.isNetworkConnectionRequired,
                    notInstalled = v.features?.contains(KEY_FEATURE_NOT_INSTALLED) == true,
                )
            } else emptyList()
            val defaultVoice = if (status == TextToSpeech.SUCCESS) try {
                engine.defaultVoice?.name
            } catch (_: Exception) {
                null
            } else null
            TtsCatalogData(engines, engine.defaultEngine, enginePackage, voices, defaultVoice, ok = status == TextToSpeech.SUCCESS)
        } catch (e: Exception) {
            TtsCatalogData(emptyList(), null, enginePackage, emptyList(), null, ok = false)
        }
    }

    private fun finish(data: TtsCatalogData) {
        if (done) return
        done = true
        shutdown()
        onLoaded(data)
    }

    fun release() {
        done = true
        shutdown()
    }

    private fun shutdown() {
        try {
            tts?.shutdown()
        } catch (_: Exception) {
        }
        tts = null
    }
}
