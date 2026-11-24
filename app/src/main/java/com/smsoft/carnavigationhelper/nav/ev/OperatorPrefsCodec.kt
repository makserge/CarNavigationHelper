package com.smsoft.carnavigationhelper.nav.ev

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put

/**
 * JSON form of [OperatorPreferences] (stored as one string in DataStore). Pure Kotlin so that the mapping is unit tested.
 * Reading is tolerant: unknown or broken parts are skipped, an unreadable text gives [OperatorPreferences.NONE].
 */
object OperatorPrefsCodec {
    private const val VERSION = 1

    fun encode(p: OperatorPreferences): String {
        val obj = buildJsonObject {
            put("v", VERSION)
            put("restrict", p.restrictToUsable)
            put("cards", JsonArray(p.ownedCards.sorted().map { JsonPrimitive(it) }))
            p.defaultTariff?.let { d ->
                put("default", buildJsonObject {
                    d.acPerKwh?.let { put("ac", it) }
                    d.dcPerKwh?.let { put("dc", it) }
                    put("fee", d.sessionFee)
                })
            }
            put("ops", buildJsonObject {
                for ((name, s) in p.settings.toSortedMap()) put(name, encodeEntry(s))
            })
        }
        return obj.toString()
    }

    /** The JSON form of one operator entry (also the form that is synced with the add-on). */
    fun encodeEntry(s: OperatorSetting): JsonObject = buildJsonObject {
        put("mode", s.mode.name)
        s.tariff?.let { t ->
            put("tariff", buildJsonObject {
                t.acPerKwh?.let { put("ac", it) }
                t.dcPerKwh?.let { put("dc", it) }
                put("min", t.perMinute)
                put("fee", t.sessionFee)
            })
        }
        if (s.requiredCards.isNotEmpty()) {
            put("cards", buildJsonArray { s.requiredCards.sorted().forEach { add(JsonPrimitive(it)) } })
        }
        s.note?.let { put("note", it) }
        if (s.updatedAt > 0L) put("updatedAt", s.updatedAt)
    }

    /** Reads one operator entry; a missing or broken part gives its default (a missing updatedAt is 0). */
    fun decodeEntry(o: JsonObject): OperatorSetting {
        val mode = o["mode"].str()?.let { m -> OperatorMode.entries.firstOrNull { it.name == m } } ?: OperatorMode.NEUTRAL
        val tariff = (o["tariff"] as? JsonObject)?.let { t ->
            Tariff(t["ac"].num(), t["dc"].num(), t["min"].num() ?: 0.0, t["fee"].num() ?: 0.0)
        }
        val at = (o["updatedAt"] as? JsonPrimitive)?.let { it.longOrNull ?: it.doubleOrNull?.toLong() } ?: 0L
        return OperatorSetting(mode, tariff, o["cards"].strings().toSet(), o["note"].str(), at.coerceAtLeast(0L))
    }

    fun decode(text: String?): OperatorPreferences {
        if (text.isNullOrBlank()) return OperatorPreferences.NONE
        val root = try {
            Json.parseToJsonElement(text) as? JsonObject
        } catch (e: Exception) {
            null
        } ?: return OperatorPreferences.NONE
        val settings = LinkedHashMap<String, OperatorSetting>()
        (root["ops"] as? JsonObject)?.forEach { (name, el) ->
            val o = el as? JsonObject ?: return@forEach
            settings[name] = decodeEntry(o)
        }
        val default = (root["default"] as? JsonObject)?.let { d ->
            DefaultTariff(d["ac"].num(), d["dc"].num(), d["fee"].num() ?: 0.0)
        }
        return OperatorPreferences(
            settings = settings,
            ownedCards = root["cards"].strings().toSet(),
            defaultTariff = default,
            restrictToUsable = (root["restrict"] as? JsonPrimitive)?.booleanOrNull ?: false,
        )
    }

    private fun JsonElement?.str(): String? = (this as? JsonPrimitive)?.takeIf { it !is JsonNull }?.contentOrNull
    private fun JsonElement?.num(): Double? = (this as? JsonPrimitive)?.doubleOrNull
    private fun JsonElement?.strings(): List<String> =
        (this as? JsonArray)?.mapNotNull { it.str() }.orEmpty()
}

/** The vehicle choices of the settings row. */
enum class EvVehicleChoice(val stored: String) {
    // The stored names stay as they were (the old "ID.3 Pro" is id3_58 and keeps meaning 58 (62) kWh)
    ID3_45("id3_45"), ID3_58("id3_58"), ID3_77("id3_77");

    fun profile(): VehicleProfile = when (this) {
        ID3_45 -> VehicleProfile.id3Pure45()
        ID3_58 -> VehicleProfile.id3Pure58()
        ID3_77 -> VehicleProfile.id3Pro77()
    }

    companion object {
        fun fromStored(s: String?): EvVehicleChoice = entries.firstOrNull { it.stored == s } ?: ID3_58
    }
}

/** An operator in the list of the preferences screen. [points] is null for the built-in fallback list. */
data class OperatorInfo(val name: String, val points: Int? = null)

/** Fallback when no charger database is installed (the screen labels it as built in). */
object BuiltinOperators {
    val list: List<OperatorInfo> = listOf(
        "EnBW", "Ionity", "Tesla", "Aral pulse", "Allego", "Fastned", "Shell Recharge", "E.ON", "Elli", "Lidl",
        "Kaufland", "Mer", "Pfalzwerke", "Stadtwerke", "Vattenfall", "Maingau",
    ).map { OperatorInfo(it) }
}

/** Source of the operator list. */
interface OperatorCatalog {
    /** Operators in the installed charger data, most charge points first. Empty when there is no data. */
    fun operators(): List<OperatorInfo>
}

/** Edits that keep the stored settings small: an operator whose setting is the default is dropped. */
object OperatorPrefsEdit {
    fun withSetting(p: OperatorPreferences, operator: String, s: OperatorSetting): OperatorPreferences {
        val isDefault = s.mode == OperatorMode.NEUTRAL && s.tariff == null && s.requiredCards.isEmpty() && s.note == null
        val map = LinkedHashMap(p.settings)
        map.keys.filter { OperatorPreferences.normalize(it) == OperatorPreferences.normalize(operator) }.forEach { map.remove(it) }
        if (!isDefault) map[operator] = s
        return p.copy(settings = map)
    }

    /** Result of parsing a typed price. */
    sealed interface Parsed {
        data class Value(val v: Double?) : Parsed
        data object Invalid : Parsed
    }

    /** Blank means "not entered" (null); a comma is accepted as decimal separator; invalid gives [Parsed.Invalid]. */
    fun parsePrice(text: String): Parsed {
        val t = text.trim().replace(',', '.')
        if (t.isEmpty()) return Parsed.Value(null)
        val d = t.toDoubleOrNull() ?: return Parsed.Invalid
        return if (d >= 0.0 && d.isFinite()) Parsed.Value(d) else Parsed.Invalid
    }
}

/** Validation of the usable battery capacity the user can type (kWh). */
object BatteryCapacity {
    const val DEFAULT_KWH = 58.0
    const val MIN_KWH = 1.0
    const val MAX_KWH = 999.0
    const val MAX_DIGITS = 3

    fun isValid(kwh: Double?): Boolean = kwh != null && kwh.isFinite() && kwh in MIN_KWH..MAX_KWH

    /** Keeps only the digits of what was typed or pasted, at most [MAX_DIGITS] of them. */
    fun filterDigits(text: String): String = text.filter { it in '0'..'9' }.take(MAX_DIGITS)

    /** The whole kWh number of [text] (digits only, 1..999), else null. */
    fun parse(text: String): Double? {
        val t = text.trim()
        if (t.isEmpty() || t.length > MAX_DIGITS || !t.all { it in '0'..'9' }) return null
        return t.toDouble().takeIf { isValid(it) }
    }

    /** What the custom field shows for a stored value: whole kWh (an older decimal value is rounded). */
    fun displayText(kwh: Double?): String =
        if (kwh == null || !isValid(kwh)) "" else Math.round(kwh).coerceIn(MIN_KWH.toLong(), MAX_KWH.toLong()).toString()
}

/** The ID.3 presets as shown in the settings: net (gross) kWh, for example "58 (62) kWh". */
object BatteryPresets {
    data class Preset(val choice: EvVehicleChoice, val netKwh: Int, val grossKwh: Int)

    val ALL = listOf(
        Preset(EvVehicleChoice.ID3_45, 45, 48),
        Preset(EvVehicleChoice.ID3_58, 58, 62),
        Preset(EvVehicleChoice.ID3_77, 77, 82),
    )

    fun of(choice: EvVehicleChoice): Preset = ALL.first { it.choice == choice }
}

/**
 * THE battery capacity setting: a preset (45, 58 or 77 kWh net) and an optional custom usable capacity (the "Custom" choice). The trip recorder and
 * the EV planner both read [usableKwh] / [profile] from this one value.
 */
data class BatterySetting(val choice: EvVehicleChoice = EvVehicleChoice.ID3_58, val customKwh: Double? = null) {
    /** True when the "Custom" choice is active (a valid custom capacity is stored). */
    val isCustom: Boolean get() = customKwh != null && BatteryCapacity.isValid(customKwh)

    /** The custom value when it is valid, else the preset's capacity. */
    val usableKwh: Double get() = customKwh?.takeIf { BatteryCapacity.isValid(it) } ?: choice.profile().usableKwh

    /** The preset's profile with the capacity replaced: the charge curve keeps its shape. */
    fun profile(): VehicleProfile {
        val base = choice.profile()
        return if (usableKwh == base.usableKwh) base else base.copy(usableKwh = usableKwh)
    }
}
