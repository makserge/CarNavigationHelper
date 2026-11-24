package com.smsoft.carnavigationhelper.ui

import com.smsoft.carnavigationhelper.ui.screen.about.AboutCredits
import com.smsoft.carnavigationhelper.ui.screen.about.CreditKey
import com.smsoft.carnavigationhelper.ui.screen.about.CreditSection
import com.smsoft.carnavigationhelper.ui.screen.about.LicenseKind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AboutCreditsTest {
    private fun credit(k: CreditKey) = AboutCredits.all.single { it.key == k }

    @Test
    fun everyKeyHasExactlyOneEntry() {
        assertEquals(CreditKey.entries.toSet(), AboutCredits.all.map { it.key }.toSet())
        assertEquals(CreditKey.entries.size, AboutCredits.all.size)
    }

    @Test
    fun everySectionHasEntries() {
        for (s in CreditSection.entries) assertTrue(s.name, AboutCredits.inSection(s).isNotEmpty())
    }

    @Test
    fun bundesnetzagenturCreditIsRequiredTextAndCcBy() {
        val c = credit(CreditKey.BNETZA)
        assertEquals("Bundesnetzagentur.de", c.attribution)
        assertEquals("CC BY 4.0", c.license)
    }

    @Test
    fun osmIsOdblWithAttribution() {
        val c = credit(CreditKey.OSM)
        assertEquals("ODbL 1.0", c.license)
        assertEquals("OpenStreetMap contributors", c.attribution)
    }

    @Test
    fun licenseIsSetExactlyWhenNamed() {
        for (c in AboutCredits.all) {
            if (c.kind == LicenseKind.NAMED) assertNotNull(c.key.name, c.license) else assertNull(c.key.name, c.license)
        }
    }

    @Test
    fun entriesMarkedVerifyClaimNoLicense() {
        for (k in listOf(CreditKey.AUTOBAHN, CreditKey.PHOTON, CreditKey.OPENMAPTILES, CreditKey.MEDIA3)) {
            assertEquals(k.name, LicenseKind.UNVERIFIED, credit(k).kind)
        }
    }
}
