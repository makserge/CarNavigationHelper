package com.smsoft.carnavigationhelper.nav

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class SpeakerLanguageTest {
    @Test
    fun requestedLanguageWinsWhenAvailable() {
        assertEquals(NavLanguage.GERMAN, SpeakerLanguage.pick(NavLanguage.GERMAN) { true })
    }

    @Test
    fun fallsBackToTheOtherLanguage() {
        assertEquals(NavLanguage.ENGLISH, SpeakerLanguage.pick(NavLanguage.GERMAN) { it == NavLanguage.ENGLISH })
        assertEquals(NavLanguage.GERMAN, SpeakerLanguage.pick(NavLanguage.ENGLISH) { it == NavLanguage.GERMAN })
    }

    @Test
    fun nullWhenNoVoiceExists() {
        assertNull(SpeakerLanguage.pick(NavLanguage.GERMAN) { false })
    }
}
