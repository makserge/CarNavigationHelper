package com.smsoft.carnavigationhelper.nav.search

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class QueryBuilderTest {
    @Test fun lowercases() = assertEquals("regensburg", QueryBuilder.normalize("Regensburg"))

    @Test fun umlautsAndSharpS() {
        assertEquals("munchen", QueryBuilder.normalize("München"))
        assertEquals("grossen", QueryBuilder.normalize("Großen"))
        assertEquals("a o u", QueryBuilder.normalize("Ä Ö Ü"))
    }

    @Test fun strAbbreviationExpands() {
        assertEquals("hauptstrasse 5", QueryBuilder.normalize("Hauptstr. 5"))
        assertEquals("hauptstrasse 5", QueryBuilder.normalize("Hauptstr 5"))
        assertEquals("strasse", QueryBuilder.normalize("Str."))
    }

    @Test fun sharpSStreetEqualsSsStreet() {
        assertEquals(QueryBuilder.normalize("Straße"), QueryBuilder.normalize("Strasse"))
    }

    @Test fun punctuationBecomesSpaces() = assertEquals("a b c", QueryBuilder.normalize("  a,,b---c  "))

    @Test fun buildsPrefixTerms() {
        assertEquals("hauptstrasse* 12*", QueryBuilder.build("Hauptstr. 12"))
        assertEquals("regensburg*", QueryBuilder.build("Regensburg"))
    }

    @Test fun numbersAreTokens() = assertEquals("93047*", QueryBuilder.build("93047"))

    @Test fun rejectsEmptyAndTooShort() {
        assertNull(QueryBuilder.build(""))
        assertNull(QueryBuilder.build("   "))
        assertNull(QueryBuilder.build("a"))
        assertNull(QueryBuilder.build("-*\""))
    }

    @Test fun twoCharsAreEnough() = assertEquals("ab*", QueryBuilder.build("ab"))

    @Test fun injectionCharactersAreRemoved() {
        assertEquals("abc* def*", QueryBuilder.build("\"abc\" -def*"))
        val q = QueryBuilder.build("foo\" OR \"bar* -baz:col NEAR/2 (x)")!!
        // only letters, digits, spaces and the trailing star of each term
        assertEquals(true, q.all { it.isLetterOrDigit() || it == ' ' || it == '*' })
        assertEquals(true, q.split(' ').all { it.endsWith("*") && it.count { c -> c == '*' } == 1 })
    }

    @Test fun limitsTokenCount() {
        val q = QueryBuilder.build((1..20).joinToString(" ") { "ab$it" })!!
        assertEquals(QueryBuilder.MAX_TOKENS, q.split(' ').size)
    }
}
