package com.smsoft.carnavigationhelper.nav

import com.smsoft.carnavigationhelper.nav.VoiceInfo.Companion.QUALITY_HIGH
import com.smsoft.carnavigationhelper.nav.VoiceInfo.Companion.QUALITY_LOW
import com.smsoft.carnavigationhelper.nav.VoiceInfo.Companion.QUALITY_NORMAL
import com.smsoft.carnavigationhelper.nav.VoiceInfo.Companion.QUALITY_VERY_HIGH
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Locale

class VoiceCatalogTest {

    // Like the Google engine: local and network variants, other countries, one not installed
    private val voices = listOf(
        VoiceInfo("de-de-x-deb-network", "de-DE", QUALITY_VERY_HIGH, requiresNetwork = true),
        VoiceInfo("de-de-x-deb-local", "de-DE", QUALITY_HIGH),
        VoiceInfo("de-de-x-nfh-local", "de-DE", QUALITY_NORMAL),
        VoiceInfo("de-de-language", "de-DE", QUALITY_LOW),
        VoiceInfo("de-at-x-aaa-local", "de-AT", QUALITY_VERY_HIGH),
        VoiceInfo("de-de-x-new-local", "de-DE", QUALITY_VERY_HIGH, notInstalled = true),
        VoiceInfo("en-us-x-iol-local", "en-US", QUALITY_HIGH),
        VoiceInfo("en-gb-x-gba-local", "en-GB", QUALITY_VERY_HIGH),
        VoiceInfo("en-us-x-tpf-network", "en-US", QUALITY_VERY_HIGH, requiresNetwork = true),
    )

    @Test
    fun theBestVoiceIsTheExactLocaleOfflineAndOfTheHighestQuality() {
        assertEquals("de-de-x-deb-local", VoiceRanking.best(voices, NavLanguage.GERMAN, networkUp = false)?.name)
        // Offline stays first even with the network up: a network voice is not reliable while driving
        assertEquals("de-de-x-deb-local", VoiceRanking.best(voices, NavLanguage.GERMAN, networkUp = true)?.name)
        assertEquals("en-us-x-iol-local", VoiceRanking.best(voices, NavLanguage.ENGLISH, networkUp = false)?.name)
    }

    @Test
    fun aNetworkVoiceOnlyWhenNothingOfflineAndTheNetworkIsUp() {
        val onlyNetwork = listOf(VoiceInfo("de-net", "de-DE", QUALITY_VERY_HIGH, requiresNetwork = true))
        assertEquals("de-net", VoiceRanking.best(onlyNetwork, NavLanguage.GERMAN, networkUp = true)?.name)
        assertNull(VoiceRanking.best(onlyNetwork, NavLanguage.GERMAN, networkUp = false))
    }

    @Test
    fun anotherCountryOfTheLanguageIsTheFallbackAndNotInstalledNeverCounts() {
        val austrianOnly = listOf(
            VoiceInfo("de-at-x-aaa-local", "de-AT", QUALITY_HIGH),
            VoiceInfo("de-de-x-new-local", "de-DE", QUALITY_VERY_HIGH, notInstalled = true),
        )
        assertEquals("de-at-x-aaa-local", VoiceRanking.best(austrianOnly, NavLanguage.GERMAN, false)?.name)
        assertNull(VoiceRanking.best(voices.filter { it.localeTag.startsWith("fr") }, NavLanguage.GERMAN, true))
        assertNull(VoiceRanking.best(emptyList(), NavLanguage.ENGLISH, true))
    }

    @Test
    fun tiesGoToTheEngineDefaultThenTheName() {
        val twins = listOf(VoiceInfo("b", "en-US", QUALITY_HIGH), VoiceInfo("a", "en-US", QUALITY_HIGH))
        assertEquals("a", VoiceRanking.best(twins, NavLanguage.ENGLISH, false)?.name)
        assertEquals("b", VoiceRanking.best(twins, NavLanguage.ENGLISH, false, engineDefault = "b")?.name)
    }

    @Test
    fun localeTagsInOtherSpellingsMatch() {
        val odd = listOf(VoiceInfo("x", "deu-DEU"), VoiceInfo("y", "de_DE"))
        assertTrue(VoiceRanking.exactLocale(odd[0], NavLanguage.GERMAN))
        assertTrue(VoiceRanking.exactLocale(odd[1], NavLanguage.GERMAN))
        assertFalse(VoiceRanking.sameLanguage(odd[0], NavLanguage.ENGLISH))
    }

    @Test
    fun aStoredVoiceIsUsedWhileItExistsElseAutomaticAndReported() {
        val kept = VoiceRanking.resolve("de-de-x-nfh-local", voices, NavLanguage.GERMAN, false)
        assertEquals("de-de-x-nfh-local", kept.voice?.name)
        assertFalse(kept.storedMissing)

        val gone = VoiceRanking.resolve("de-de-x-removed", voices, NavLanguage.GERMAN, false)
        assertEquals("de-de-x-deb-local", gone.voice?.name)
        assertTrue(gone.storedMissing)

        // A voice of the other language is no choice for this one
        val wrong = VoiceRanking.resolve("en-us-x-iol-local", voices, NavLanguage.GERMAN, false)
        assertEquals("de-de-x-deb-local", wrong.voice?.name)
        assertTrue(wrong.storedMissing)

        val auto = VoiceRanking.resolve(null, voices, NavLanguage.ENGLISH, false)
        assertEquals("en-us-x-iol-local", auto.voice?.name)
        assertFalse(auto.storedMissing)
    }

    @Test
    fun aChosenNetworkVoiceWaitsOfflineWithoutBeingForgotten() {
        val r = VoiceRanking.resolve("de-de-x-deb-network", voices, NavLanguage.GERMAN, networkUp = false)
        assertEquals("de-de-x-deb-local", r.voice?.name)
        assertFalse(r.storedMissing)
        assertEquals("de-de-x-deb-network", VoiceRanking.resolve("de-de-x-deb-network", voices, NavLanguage.GERMAN, true).voice?.name)
    }

    @Test
    fun theListNumbersTheVoicesPerLocaleExactLocaleFirst() {
        val rows = VoiceLabels.rows(voices, NavLanguage.GERMAN)
        assertEquals(
            listOf("de-de-language", "de-de-x-deb-local", "de-de-x-nfh-local", "de-de-x-deb-network", "de-at-x-aaa-local"),
            rows.map { it.voice.name },
        )
        assertEquals(listOf(1, 2, 3, 4, 1), rows.map { it.number })
        assertEquals("de-DE", rows.first().localeTag)
        assertEquals(VoiceLabels.Quality.LOW, rows.first().quality)
        assertEquals(VoiceLabels.Quality.VERY_HIGH, rows[3].quality)
        // Not installed voices are not listed
        assertTrue(rows.none { it.voice.notInstalled })
    }

    @Test
    fun localeNamesAreReadable() {
        assertEquals("German (Germany)", VoiceLabels.localeName("de-DE", Locale.ENGLISH))
        assertEquals("Deutsch (Deutschland)", VoiceLabels.localeName("de_DE", Locale.GERMAN))
        assertEquals("de-DE", VoiceLabels.normalTag("de_de"))
    }

    @Test
    fun theSelectionGivesTheVoiceOfEachLanguage() {
        val s = VoiceSelection(voiceEnglish = "e", voiceGerman = "g")
        assertEquals("e", s.voiceFor(NavLanguage.ENGLISH))
        assertEquals("g", s.voiceFor(NavLanguage.GERMAN))
        assertNull(VoiceSelection().voiceFor(NavLanguage.GERMAN))
    }
}
