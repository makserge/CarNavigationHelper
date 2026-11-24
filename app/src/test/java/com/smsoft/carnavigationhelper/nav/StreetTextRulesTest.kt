package com.smsoft.carnavigationhelper.nav

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class StreetTextRulesTest {
    @Test fun shortNamesUseTheBigSize() {
        assertEquals(30, StreetTextRules.fontSizeSp("Hauptstraße"))
        assertEquals(30, StreetTextRules.fontSizeSp(""))
    }

    @Test fun longNamesUseTheSmallSize() {
        assertEquals(26, StreetTextRules.fontSizeSp("A".repeat(34)))
        assertEquals(26, StreetTextRules.fontSizeSp("A".repeat(80)))
    }

    @Test fun sizeShrinksMonotonicallyInBetween() {
        var last = 30
        for (n in 0..60) {
            val s = StreetTextRules.fontSizeSp("x".repeat(n))
            assertTrue(s <= last)
            assertTrue(s in 26..30)
            last = s
        }
        assertTrue(StreetTextRules.fontSizeSp("x".repeat(26)) in 27..29)
    }

    @Test fun breakOpportunitiesOnlyAfterHyphensInsideNames() {
        assertEquals("Dr.-​Gessler-​Straße", StreetTextRules.withBreakOpportunities("Dr.-Gessler-Straße"))
        assertEquals("Ost -", StreetTextRules.withBreakOpportunities("Ost -"))
        assertEquals("Hauptstraße", StreetTextRules.withBreakOpportunities("Hauptstraße"))
        assertEquals("A- B", StreetTextRules.withBreakOpportunities("A- B"))
    }
}
