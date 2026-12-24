package com.smsoft.carnavigationhelper.nav

import com.smsoft.carnavigationhelper.nav.VoiceStatus.Verdict
import org.junit.Assert.assertEquals
import org.junit.Test

class VoiceStatusTest {
    private val german = VoiceInfo("de-local", "de-DE")
    private val germanNet = VoiceInfo("de-net", "de-DE", requiresNetwork = true)
    private val english = VoiceInfo("en-local", "en-US")

    private fun of(vararg voices: VoiceInfo, ready: Boolean = true, stored: String? = null, language: Boolean = true) =
        VoiceStatus.of(NavLanguage.GERMAN, ready, "engine", voices.toList(), stored, language)

    @Test
    fun verdicts() {
        assertEquals(Verdict.OFFLINE, of(german, germanNet).verdict)
        // A chosen network voice has an offline stand-in
        assertEquals("de-local", of(german, germanNet, stored = "de-net").voice)
        assertEquals(Verdict.NETWORK, of(germanNet, english).verdict)
        assertEquals(Verdict.MISSING, of(german.copy(notInstalled = true), english).verdict)
        assertEquals(Verdict.LANGUAGE_ONLY, of().verdict)
        assertEquals(Verdict.MISSING, of(language = false).verdict)
        assertEquals(Verdict.NO_ENGINE, of(ready = false).verdict)
    }

    @Test
    fun textForTheInstaller() {
        assertEquals("language=de\nverdict=offline\nengine=engine\nvoice=de-local\ntime=5\n", of(german).text(5))
    }
}
