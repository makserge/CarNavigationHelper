package com.smsoft.carnavigationhelper.evsync

import com.smsoft.carnavigationhelper.nav.ev.BatterySetting
import com.smsoft.carnavigationhelper.nav.ev.DefaultTariff
import com.smsoft.carnavigationhelper.nav.ev.EvVehicleChoice
import com.smsoft.carnavigationhelper.nav.ev.OperatorMode
import com.smsoft.carnavigationhelper.nav.ev.OperatorPrefsCodec
import com.smsoft.carnavigationhelper.nav.ev.OperatorPreferences
import com.smsoft.carnavigationhelper.nav.ev.OperatorSetting
import com.smsoft.carnavigationhelper.nav.ev.Tariff
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class EvSettingsDocTest {
    private val sample = EvLocalSettings(
        OperatorPreferences(
            settings = mapOf(
                "EnBW" to OperatorSetting(OperatorMode.PREFER, Tariff(0.49, 0.59, 0.0, 1.0), setOf("EnBW mobility+"), "note", 1234L),
                "Fastned" to OperatorSetting(OperatorMode.EXCLUDE),
            ),
            ownedCards = setOf("B", "A"),
            defaultTariff = DefaultTariff(0.5, null, 0.25),
            restrictToUsable = true,
        ),
        BatterySetting(EvVehicleChoice.ID3_77, 70.5),
        mapOf("cards" to 5L, "del:Old" to 7L, "junk" to 9L),
    )

    @Test
    fun roundTripKeepsEverythingButUnknownStamps() {
        val back = EvSettingsDoc.parse(EvSettingsDoc.build(sample))
        assertEquals(sample.prefs, back.prefs)
        assertEquals(sample.battery, back.battery)
        assertEquals(mapOf("cards" to 5L, "del:Old" to 7L), back.stamps)
    }

    @Test
    fun buildIsCanonical() {
        val shuffled = sample.copy(prefs = sample.prefs.copy(settings = sample.prefs.settings.entries.reversed().associate { it.key to it.value }))
        assertEquals(EvSettingsDoc.build(sample), EvSettingsDoc.build(shuffled))
        assertEquals(EvSettingsDoc.build(sample), EvSettingsDoc.normalize(EvSettingsDoc.build(sample)))
    }

    @Test
    fun anInvalidCustomCapacityIsDropped() {
        val doc = EvSettingsDoc.parseText("""{"battery":{"custom_kwh":0},"vehicle":"id3_77"}""")!!
        val p = EvSettingsDoc.parse(doc)
        assertEquals(null, p.battery.customKwh)
        assertEquals(EvVehicleChoice.ID3_77, p.battery.choice)
    }

    @Test
    fun codecWritesUpdatedAtAndReadsOldTextsAsZero() {
        val p = OperatorPreferences(settings = mapOf("A" to OperatorSetting(OperatorMode.AVOID, updatedAt = 99L)))
        assertEquals(99L, OperatorPrefsCodec.decode(OperatorPrefsCodec.encode(p)).settings.getValue("A").updatedAt)
        val old = """{"v":1,"ops":{"A":{"mode":"AVOID"}}}"""
        assertEquals(0L, OperatorPrefsCodec.decode(old).settings.getValue("A").updatedAt)
        assertFalse(OperatorPrefsCodec.encode(OperatorPreferences(settings = mapOf("A" to OperatorSetting(OperatorMode.AVOID)))).contains("updatedAt"))
    }

    @Test
    fun stampingMarksOnlyWhatChanged() {
        val old = OperatorPreferences(
            settings = mapOf("A" to OperatorSetting(OperatorMode.AVOID, updatedAt = 10L), "B" to OperatorSetting(OperatorMode.PREFER, updatedAt = 10L)),
            ownedCards = setOf("X"),
        )
        val new = old.copy(
            // A: same content with a lost stamp, B: removed, C: new
            settings = mapOf("A" to OperatorSetting(OperatorMode.AVOID), "C" to OperatorSetting(OperatorMode.EXCLUDE)),
            ownedCards = setOf("X", "Y"),
        )
        val (stamped, stamps) = EvStamping.stamp(old, new, mapOf("del:C" to 3L), now = 500L)
        assertEquals(10L, stamped.settings.getValue("A").updatedAt)
        assertEquals(500L, stamped.settings.getValue("C").updatedAt)
        assertEquals(500L, stamps["del:B"])
        assertEquals(500L, stamps["cards"])
        assertFalse("del:C" in stamps)
        assertFalse("restrict" in stamps)
        assertTrue("default_tariff" !in stamps)
    }

    @Test
    fun stampsSurviveTheirTextForm() {
        val s = mapOf("cards" to 5L, "del:A b" to 6L)
        assertEquals(s, EvStamping.decodeStamps(EvStamping.encodeStamps(s)))
        assertEquals(emptyMap<String, Long>(), EvStamping.decodeStamps("broken"))
        assertEquals(emptyMap<String, Long>(), EvStamping.decodeStamps(null))
    }
}
