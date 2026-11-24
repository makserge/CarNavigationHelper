package com.smsoft.carnavigationhelper.nav.ev

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class OperatorPrefsCodecTest {

    private val sample = OperatorPreferences(
        settings = mapOf(
            "EnBW" to OperatorSetting(
                OperatorMode.PREFER, Tariff(acPerKwh = 0.49, dcPerKwh = 0.59, perMinute = 0.0, sessionFee = 1.0),
                setOf("EnBW mobility+", "Plugsurfing"), "needs the app",
            ),
            "Ionity" to OperatorSetting(OperatorMode.AVOID, Tariff(dcPerKwh = 0.79)),
            "Fastned" to OperatorSetting(OperatorMode.EXCLUDE),
        ),
        ownedCards = setOf("EnBW mobility+", "ADAC e-Charge"),
        defaultTariff = DefaultTariff(acPerKwh = 0.5, dcPerKwh = 0.6, sessionFee = 0.5),
        restrictToUsable = true,
    )

    @Test
    fun roundTrip() {
        assertEquals(sample, OperatorPrefsCodec.decode(OperatorPrefsCodec.encode(sample)))
    }

    @Test
    fun emptyRoundTrip() {
        assertEquals(OperatorPreferences.NONE, OperatorPrefsCodec.decode(OperatorPrefsCodec.encode(OperatorPreferences.NONE)))
    }

    @Test
    fun missingOrBrokenTextGivesNone() {
        assertEquals(OperatorPreferences.NONE, OperatorPrefsCodec.decode(null))
        assertEquals(OperatorPreferences.NONE, OperatorPrefsCodec.decode(""))
        assertEquals(OperatorPreferences.NONE, OperatorPrefsCodec.decode("not json {"))
        assertEquals(OperatorPreferences.NONE, OperatorPrefsCodec.decode("[1,2]"))
    }

    @Test
    fun unknownPartsAreSkipped() {
        val text = "{\"v\":9,\"restrict\":\"yes\",\"ops\":{\"A\":{\"mode\":\"WEIRD\",\"tariff\":{\"ac\":\"x\",\"dc\":0.4}}," +
            "\"B\":5,\"C\":{\"mode\":\"AVOID\"}},\"cards\":[\"x\",3,null]}"
        val p = OperatorPrefsCodec.decode(text)
        assertFalse(p.restrictToUsable)
        assertEquals(OperatorMode.NEUTRAL, p.settings["A"]!!.mode)
        assertNull(p.settings["A"]!!.tariff!!.acPerKwh)
        assertEquals(0.4, p.settings["A"]!!.tariff!!.dcPerKwh!!, 1e-9)
        assertFalse(p.settings.containsKey("B"))
        assertEquals(OperatorMode.AVOID, p.settings["C"]!!.mode)
        assertEquals(setOf("x", "3"), p.ownedCards)
    }

    @Test
    fun decodedPreferencesWorkInThePlanner() {
        val p = OperatorPrefsCodec.decode(OperatorPrefsCodec.encode(sample))
        assertEquals(OperatorMode.EXCLUDE, p.effectiveMode("fastned"))
        assertEquals(OperatorMode.PREFER, p.effectiveMode("EnBW"))
        // Restricted: Ionity has a tariff so it is usable, an unknown operator is not
        assertEquals(OperatorMode.AVOID, p.effectiveMode("Ionity"))
        assertEquals(OperatorMode.EXCLUDE, p.effectiveMode("Unknown"))
    }

    @Test
    fun editDropsDefaultSettings() {
        var p = OperatorPrefsEdit.withSetting(OperatorPreferences.NONE, "EnBW", OperatorSetting(OperatorMode.AVOID))
        assertEquals(OperatorMode.AVOID, p.setting("enbw")!!.mode)
        p = OperatorPrefsEdit.withSetting(p, "EnBW", OperatorSetting())
        assertTrue(p.settings.isEmpty())
    }

    @Test
    fun editReplacesTheSameOperatorWrittenDifferently() {
        val start = OperatorPreferences(settings = mapOf("En BW" to OperatorSetting(OperatorMode.AVOID)))
        val p = OperatorPrefsEdit.withSetting(start, "EnBW", OperatorSetting(OperatorMode.PREFER))
        assertEquals(1, p.settings.size)
        assertEquals(OperatorMode.PREFER, p.setting("EnBW")!!.mode)
    }

    @Test
    fun priceParsing() {
        assertEquals(OperatorPrefsEdit.Parsed.Value(null), OperatorPrefsEdit.parsePrice("  "))
        assertEquals(OperatorPrefsEdit.Parsed.Value(0.49), OperatorPrefsEdit.parsePrice("0,49"))
        assertEquals(OperatorPrefsEdit.Parsed.Value(1.0), OperatorPrefsEdit.parsePrice("1"))
        assertEquals(OperatorPrefsEdit.Parsed.Invalid, OperatorPrefsEdit.parsePrice("abc"))
        assertEquals(OperatorPrefsEdit.Parsed.Invalid, OperatorPrefsEdit.parsePrice("-1"))
        assertEquals(OperatorPrefsEdit.Parsed.Invalid, OperatorPrefsEdit.parsePrice("NaN"))
    }

    @Test
    fun vehicleChoice() {
        assertEquals(EvVehicleChoice.ID3_58, EvVehicleChoice.fromStored(null))
        assertEquals(EvVehicleChoice.ID3_58, EvVehicleChoice.fromStored("id3_58"))
        assertEquals(58.0, EvVehicleChoice.ID3_58.profile().usableKwh, 1e-9)
        assertEquals(77.0, EvVehicleChoice.ID3_77.profile().usableKwh, 1e-9)
    }

    @Test
    fun builtinListIsNotEmptyAndUnique() {
        val names = BuiltinOperators.list.map { OperatorPreferences.normalize(it.name) }
        assertTrue(names.isNotEmpty())
        assertEquals(names.size, names.toSet().size)
    }
}
