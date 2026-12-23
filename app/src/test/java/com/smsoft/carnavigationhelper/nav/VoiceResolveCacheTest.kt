package com.smsoft.carnavigationhelper.nav

import com.smsoft.carnavigationhelper.nav.VoiceInfo.Companion.QUALITY_HIGH
import com.smsoft.carnavigationhelper.nav.VoiceInfo.Companion.QUALITY_LOW
import com.smsoft.carnavigationhelper.nav.VoiceInfo.Companion.QUALITY_NORMAL
import com.smsoft.carnavigationhelper.nav.VoiceInfo.Companion.QUALITY_VERY_HIGH
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

class VoiceResolveCacheTest {

    private val tags = listOf("de-DE", "de_AT", "de-CH", "en-US", "en_GB", "en-IN", "deu-DEU", "eng-USA", "fr-FR", "de", "en", "", "xx-YY")
    private val qualities = listOf(QUALITY_LOW, QUALITY_NORMAL, QUALITY_HIGH, QUALITY_VERY_HIGH)

    private fun randomVoices(r: Random): List<VoiceInfo> = List(r.nextInt(0, 25)) { i ->
        VoiceInfo(
            name = "v$i-${r.nextInt(5)}",
            localeTag = tags[r.nextInt(tags.size)],
            quality = qualities[r.nextInt(qualities.size)],
            latency = listOf(200, 300, 400)[r.nextInt(3)],
            requiresNetwork = r.nextBoolean(),
            notInstalled = r.nextInt(5) == 0,
        )
    }

    @Test
    fun `cached resolution is the same voice as the direct ranking for varied voice lists`() {
        val r = Random(17)
        val cache = VoiceResolveCache()
        repeat(400) {
            val voices = randomVoices(r)
            cache.setVoices(voices)
            val names = voices.map { it.name } + listOf(null, "gone", "")
            repeat(6) {
                val stored = names[r.nextInt(names.size)]?.takeIf { it.isNotBlank() }
                val language = NavLanguage.values()[r.nextInt(NavLanguage.values().size)]
                val net = r.nextBoolean()
                val def = names[r.nextInt(names.size)]
                val expected = VoiceRanking.resolve(stored, voices, language, net, def)
                // Twice: the first computes, the second comes from the cache
                assertEquals(expected, cache.resolve(stored, language, net, def))
                assertEquals(expected, cache.resolve(stored, language, net, def))
            }
        }
    }

    @Test
    fun `ranking runs once per list and inputs and again after the list changed`() {
        val a = listOf(VoiceInfo("de-a", "de-DE", QUALITY_HIGH), VoiceInfo("de-b", "de-AT", QUALITY_VERY_HIGH))
        val cache = VoiceResolveCache()
        assertTrue(cache.setVoices(a))
        repeat(10) { assertEquals("de-a", cache.resolve(null, NavLanguage.GERMAN, true, null).voice?.name) }
        assertEquals(1, cache.computations)
        // Other inputs: computed once each
        cache.resolve(null, NavLanguage.GERMAN, false, null)
        cache.resolve("de-b", NavLanguage.GERMAN, true, null)
        cache.resolve("de-b", NavLanguage.GERMAN, true, null)
        assertEquals(3, cache.computations)
        // The same list again (a refresh that found nothing new) keeps the results
        assertFalse(cache.setVoices(a.toList()))
        cache.resolve(null, NavLanguage.GERMAN, true, null)
        assertEquals(3, cache.computations)
        // A voice was installed: computed anew, and the new voice wins
        assertTrue(cache.setVoices(a + VoiceInfo("de-c", "de-DE", QUALITY_VERY_HIGH)))
        assertEquals("de-c", cache.resolve(null, NavLanguage.GERMAN, true, null).voice?.name)
        assertEquals(4, cache.computations)
    }

    @Test
    fun `memoized iso3 equals the uncached parse`() {
        for (t in tags + listOf("de-de", "DE_de", "en-us-x-iol", "zz", "de-DEU", "de-123")) {
            assertEquals(t, VoiceRanking.iso3Uncached(t), VoiceRanking.iso3(t))
            assertEquals(t, VoiceRanking.iso3Uncached(t), VoiceRanking.iso3(t))
        }
    }

    @Test
    fun `setVoice is not repeated for the same voice on the same engine`() {
        val applier = VoiceApplier()
        val engine1 = Any()
        val engine2 = Any()
        var calls = 0
        val ok = { calls++; true }
        repeat(5) { assertTrue(applier.apply(engine1, "de-a", ok)) }
        assertEquals(1, calls)
        // Another voice: set
        assertTrue(applier.apply(engine1, "en-a", ok))
        assertEquals(2, calls)
        assertTrue(applier.apply(engine1, "en-a", ok))
        assertEquals(2, calls)
        // A new engine instance (restart): set again
        assertTrue(applier.apply(engine2, "en-a", ok))
        assertEquals(3, calls)
        // setLanguage happened (cleared): set again
        applier.clear()
        assertTrue(applier.apply(engine2, "en-a", ok))
        assertEquals(4, calls)
    }

    @Test
    fun `a refused or failing setVoice is tried again next time`() {
        val applier = VoiceApplier()
        val engine = Any()
        var calls = 0
        assertFalse(applier.apply(engine, "de-a") { calls++; false })
        assertFalse(applier.apply(engine, "de-a") { calls++; throw IllegalStateException("binder") })
        assertTrue(applier.apply(engine, "de-a") { calls++; true })
        assertTrue(applier.apply(engine, "de-a") { calls++; true })
        assertEquals(3, calls)
    }
}
