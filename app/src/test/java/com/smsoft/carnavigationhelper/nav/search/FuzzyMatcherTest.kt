package com.smsoft.carnavigationhelper.nav.search

import org.junit.Assert.assertEquals
import org.junit.Test

class FuzzyMatcherTest {
    private fun t(q: String, w: String) = FuzzyMatcher.wordTier(QueryBuilder.normalize(q), QueryBuilder.normalize(w))

    @Test fun distanceLimits() {
        assertEquals(0, FuzzyMatcher.maxDistance(3))
        assertEquals(1, FuzzyMatcher.maxDistance(4))
        assertEquals(1, FuzzyMatcher.maxDistance(6))
        assertEquals(2, FuzzyMatcher.maxDistance(7))
    }

    @Test fun damerauLevenshtein() {
        assertEquals(1, FuzzyMatcher.distance("abcd", "abdc", 2)) // swap
        assertEquals(1, FuzzyMatcher.distance("abc", "abcc", 2))
        assertEquals(3, FuzzyMatcher.distance("abcdef", "xyz", 2)) // over the bound
    }

    @Test fun tiers() {
        assertEquals(FuzzyMatcher.EXACT, t("Straße", "strasse"))
        assertEquals(FuzzyMatcher.EXACT, t("strase", "Straße"))
        assertEquals(FuzzyMatcher.EXACT, t("muenchen", "München"))
        assertEquals(FuzzyMatcher.EXACT, t("fotograph", "Fotograf"))
        assertEquals(FuzzyMatcher.PREFIX, t("schwand", "Schwandorf"))
        assertEquals(FuzzyMatcher.EXACT, t("schwandorff", "Schwandorf")) // doubled letters are folded
        assertEquals(FuzzyMatcher.EXACT, t("schwanndorf", "Schwandorf"))
        assertEquals(FuzzyMatcher.FUZZY, t("schwandrof", "Schwandorf")) // swapped letters
        assertEquals(FuzzyMatcher.FUZZY, t("maiestr", "Maienstraße"))
        assertEquals(FuzzyMatcher.NONE, t("abc", "abd")) // under 4 characters: exact only
        assertEquals(FuzzyMatcher.NONE, t("xxxxxx", "Schwandorf"))
    }

    @Test fun joinedSpacing() {
        assertEquals(FuzzyMatcher.PREFIX, FuzzyMatcher.tier(listOf("bmwmuseum"), listOf("bmw", "museum")))
        assertEquals(FuzzyMatcher.NONE, FuzzyMatcher.tier(listOf("audi"), listOf("bmw", "museum")))
    }

    @Test fun candidateMatchUsesThreeCharacterPrefixes() {
        assertEquals("mai* sch*", FuzzyMatcher.candidateMatch(listOf("maienstrasse", "schwandorf", "3")))
    }
}
