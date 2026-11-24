package com.smsoft.carnavigationhelper.nav

import org.junit.Assert.assertEquals
import org.junit.Test

class DistancePhrasesTest {
    private val en = NavLanguage.ENGLISH
    private val de = NavLanguage.GERMAN

    private fun en(m: Double) = DistancePhrases.inDistance(m, en)
    private fun de(m: Double) = DistancePhrases.inDistance(m, de)

    @Test
    fun englishExamples() {
        assertEquals("In 500 meters", en(500.0))
        assertEquals("In 1.5 kilometers", en(1500.0))
        assertEquals("In 2 kilometers", en(2000.0))
        assertEquals("Now", en(0.0))
    }

    @Test
    fun germanExamples() {
        assertEquals("In 500 Metern", de(500.0))
        assertEquals("In 1,5 Kilometern", de(1500.0))
        assertEquals("In 2 Kilometern", de(2000.0))
        assertEquals("Jetzt", de(0.0))
    }

    @Test
    fun underHundredToTens() {
        assertEquals("In 10 meters", en(12.0))
        assertEquals("In 20 meters", en(15.0))
        assertEquals("In 90 meters", en(94.0))
        assertEquals("In 100 meters", en(96.0))
        assertEquals("Now", en(4.0))
        assertEquals("Jetzt", de(-3.0))
    }

    @Test
    fun underThousandTo50And100() {
        assertEquals("In 100 meters", en(100.0))
        assertEquals("In 150 meters", en(140.0))
        assertEquals("In 450 meters", en(430.0))
        assertEquals("In 500 meters", en(499.0))
        assertEquals("In 500 meters", en(520.0))
        assertEquals("In 600 meters", en(560.0))
        assertEquals("In 900 meters", en(930.0))
        // Rounds up to a kilometer
        assertEquals("In 1 kilometer", en(960.0))
        assertEquals("In 1 Kilometer", de(999.0))
    }

    @Test
    fun kilometersToHalfAndWhole() {
        assertEquals("In 1 kilometer", en(1000.0))
        assertEquals("In 1 kilometer", en(1240.0))
        assertEquals("In 1.5 kilometers", en(1260.0))
        assertEquals("In 3 kilometers", en(2900.0))
        assertEquals("In 5 kilometers", en(5000.0))
        assertEquals("In 5 kilometers", en(5400.0))
        assertEquals("In 6 kilometers", en(5600.0))
        assertEquals("In 12 kilometers", en(12200.0))
        assertEquals("In 4,5 Kilometern", de(4600.0))
        assertEquals("In 12 Kilometern", de(12200.0))
    }

    @Test
    fun continueFor() {
        assertEquals("Continue for 12 kilometers.", DistancePhrases.continueFor(12000.0, en))
        assertEquals("Folgen Sie der Straße 12 Kilometer.", DistancePhrases.continueFor(12000.0, de))
        assertEquals("Continue for 800 meters.", DistancePhrases.continueFor(800.0, en))
        assertEquals("Folgen Sie der Straße 1,5 Kilometer.", DistancePhrases.continueFor(1500.0, de))
    }

    @Test
    fun nowWords() {
        assertEquals("Now", DistancePhrases.now(en))
        assertEquals("Jetzt", DistancePhrases.now(de))
    }
}
