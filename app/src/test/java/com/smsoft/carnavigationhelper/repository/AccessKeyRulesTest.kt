package com.smsoft.carnavigationhelper.repository

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AccessKeyRulesTest {

    @Test
    fun serverKey() {
        assertTrue(AccessKeyRules.isValidServerKey("0123456789abcdef"))
        assertTrue(AccessKeyRules.isValidServerKey("  A!b#c\$d%e&f'g(h)~  "))
        assertFalse(AccessKeyRules.isValidServerKey("short"))
        assertFalse(AccessKeyRules.isValidServerKey("0123456789abcde"))
        // Non-ASCII: the server compares header bytes, which such a key can never match
        assertFalse(AccessKeyRules.isValidServerKey("ключ-для-машины-2026"))
        assertFalse(AccessKeyRules.isValidServerKey("0123456789 abcdef"))
        assertFalse(AccessKeyRules.isValidServerKey("0123456789abcdef\t1"))
    }

    @Test
    fun syncToken() {
        assertTrue(AccessKeyRules.isValidSyncToken(""))
        assertTrue(AccessKeyRules.isValidSyncToken(" secret-token_123 "))
        assertFalse(AccessKeyRules.isValidSyncToken("geheimä"))
        assertFalse(AccessKeyRules.isValidSyncToken("two words"))
    }
}

class SyncAddressRulesTest {
    @Test
    fun emptyIsNotConfigured() {
        org.junit.Assert.assertEquals("", SyncAddressRules.normalize("  "))
    }

    @Test
    fun keepsAndCleansFullAddresses() {
        org.junit.Assert.assertEquals("http://192.168.8.233:8100", SyncAddressRules.normalize(" http://192.168.8.233:8100/ "))
        org.junit.Assert.assertEquals("https://ha.local/sync", SyncAddressRules.normalize("HTTPS://ha.local/sync//"))
    }

    @Test
    fun addsMissingScheme() {
        org.junit.Assert.assertEquals("http://192.168.8.233:8100", SyncAddressRules.normalize("192.168.8.233:8100"))
        org.junit.Assert.assertEquals("http://homeassistant.local", SyncAddressRules.normalize("homeassistant.local"))
    }

    @Test
    fun refusesNonAddresses() {
        org.junit.Assert.assertNull(SyncAddressRules.normalize("ftp://host"))
        org.junit.Assert.assertNull(SyncAddressRules.normalize("http://"))
        org.junit.Assert.assertNull(SyncAddressRules.normalize("http://my host"))
        org.junit.Assert.assertNull(SyncAddressRules.normalize("http:///x"))
    }
}
