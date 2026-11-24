package com.smsoft.carnavigationhelper.evsync

import com.smsoft.carnavigationhelper.nav.ev.BatteryCapacity
import com.smsoft.carnavigationhelper.nav.ev.BatterySetting
import com.smsoft.carnavigationhelper.nav.ev.DefaultTariff
import com.smsoft.carnavigationhelper.nav.ev.EvVehicleChoice
import com.smsoft.carnavigationhelper.nav.ev.OperatorPrefsCodec
import com.smsoft.carnavigationhelper.nav.ev.OperatorPreferences
import com.smsoft.carnavigationhelper.nav.ev.OperatorSetting
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put

/** What the app keeps in sync: the EV settings in their stored form plus the time of the last change of each part. */
data class EvLocalSettings(
    val prefs: OperatorPreferences = OperatorPreferences.NONE,
    val battery: BatterySetting = BatterySetting(),
    /** Epoch ms per group ("cards", "default_tariff", "battery", "vehicle", "restrict") and "del:<operator>" for removed operators. */
    val stamps: Map<String, Long> = emptyMap(),
)

/**
 * The JSON document of the add-on's `/api/settings/ev` (docs/TRIPS_API.md, "EV settings"). [build] always produces the
 * canonical form (same content gives equal JSON), [normalize] brings any document into it. Pure Kotlin.
 */
object EvSettingsDoc {
    const val OPERATORS = "operators"
    const val CARDS = "cards"
    const val DEFAULT_TARIFF = "default_tariff"
    const val BATTERY = "battery"
    const val VEHICLE = "vehicle"
    const val RESTRICT = "restrict"
    const val UPDATED = "updated"
    const val DELETED_PREFIX = "del:"

    /** The groups that are replaced as a whole when two edits conflict. */
    val GROUPS = listOf(CARDS, DEFAULT_TARIFF, BATTERY, VEHICLE, RESTRICT)

    /** The document of an app that never saved anything. */
    val EMPTY: JsonObject = build(EvLocalSettings())

    fun build(l: EvLocalSettings): JsonObject = buildJsonObject {
        put(OPERATORS, buildJsonObject {
            for ((name, s) in l.prefs.settings.toSortedMap()) put(name, OperatorPrefsCodec.encodeEntry(s))
        })
        put(CARDS, JsonArray(l.prefs.ownedCards.sorted().map { JsonPrimitive(it) }))
        l.prefs.defaultTariff?.let { d ->
            put(DEFAULT_TARIFF, buildJsonObject {
                d.acPerKwh?.let { put("ac", it) }
                d.dcPerKwh?.let { put("dc", it) }
                put("fee", d.sessionFee)
            })
        }
        put(BATTERY, buildJsonObject {
            l.battery.customKwh?.takeIf { BatteryCapacity.isValid(it) }?.let { put("custom_kwh", it) }
        })
        put(VEHICLE, l.battery.choice.stored)
        put(RESTRICT, l.prefs.restrictToUsable)
        val known = l.stamps.filter { (k, v) -> v > 0L && (k in GROUPS || k.startsWith(DELETED_PREFIX)) }
        put(UPDATED, buildJsonObject { for ((k, v) in known.toSortedMap()) put(k, v) })
    }

    /** Reads a document tolerantly: unknown or broken parts are skipped. */
    fun parse(doc: JsonObject): EvLocalSettings {
        val settings = LinkedHashMap<String, OperatorSetting>()
        (doc[OPERATORS] as? JsonObject)?.forEach { (name, el) ->
            (el as? JsonObject)?.let { settings[name] = OperatorPrefsCodec.decodeEntry(it) }
        }
        val default = (doc[DEFAULT_TARIFF] as? JsonObject)?.let { d ->
            DefaultTariff(d["ac"].num(), d["dc"].num(), d["fee"].num() ?: 0.0)
        }
        val choice = EvVehicleChoice.fromStored(doc[VEHICLE].str())
        val custom = ((doc[BATTERY] as? JsonObject)?.get("custom_kwh")).num()?.takeIf { BatteryCapacity.isValid(it) }
        val stamps = HashMap<String, Long>()
        (doc[UPDATED] as? JsonObject)?.forEach { (k, v) ->
            val t = (v as? JsonPrimitive)?.let { it.longOrNull ?: it.doubleOrNull?.toLong() } ?: return@forEach
            if (t > 0L) stamps[k] = t
        }
        return EvLocalSettings(
            prefs = OperatorPreferences(
                settings = settings,
                ownedCards = (doc[CARDS] as? JsonArray)?.mapNotNull { it.str() }.orEmpty().toSet(),
                defaultTariff = default,
                restrictToUsable = (doc[RESTRICT] as? JsonPrimitive)?.booleanOrNull ?: false,
            ),
            battery = BatterySetting(choice, custom),
            stamps = stamps,
        )
    }

    fun normalize(doc: JsonObject): JsonObject = build(parse(doc))

    /** Operators of a normalized document. */
    fun operators(doc: JsonObject): Map<String, JsonObject> =
        (doc[OPERATORS] as? JsonObject)?.mapNotNull { (k, v) -> (v as? JsonObject)?.let { k to it } }?.toMap().orEmpty()

    /** The change stamps of a normalized document. */
    fun stamps(doc: JsonObject): Map<String, Long> = parse(doc).stamps

    /** Operator entry without its edit time, to compare the content of two entries. */
    fun content(entry: JsonObject?): JsonObject? = entry?.let { JsonObject(it - "updatedAt") }

    fun updatedAt(entry: JsonObject): Long = (entry["updatedAt"] as? JsonPrimitive)?.longOrNull ?: 0L

    fun parseText(text: String): JsonObject? = try {
        Json.parseToJsonElement(text) as? JsonObject
    } catch (e: Exception) {
        null
    }

    private fun JsonElement?.str(): String? = (this as? JsonPrimitive)?.takeIf { it !is JsonNull }?.contentOrNull
    private fun JsonElement?.num(): Double? = (this as? JsonPrimitive)?.doubleOrNull?.takeIf { it.isFinite() }
}

/**
 * Which operators and groups changed and when: used by the repository to stamp an edit. An operator whose content
 * did not change keeps its time; a removed operator leaves a "del:" stamp (so a remote edit older than the removal loses).
 */
object EvStamping {
    fun stamp(
        old: OperatorPreferences, new: OperatorPreferences, stamps: Map<String, Long>, now: Long,
    ): Pair<OperatorPreferences, Map<String, Long>> {
        val out = HashMap(stamps)
        val settings = LinkedHashMap<String, OperatorSetting>()
        for ((name, s) in new.settings) {
            val o = old.settings[name]
            settings[name] = if (o != null && o.copy(updatedAt = 0) == s.copy(updatedAt = 0)) s.copy(updatedAt = o.updatedAt)
            else s.copy(updatedAt = now)
            out.remove(EvSettingsDoc.DELETED_PREFIX + name)
        }
        for (name in old.settings.keys - new.settings.keys) out[EvSettingsDoc.DELETED_PREFIX + name] = now
        if (old.ownedCards != new.ownedCards) out[EvSettingsDoc.CARDS] = now
        if (old.defaultTariff != new.defaultTariff) out[EvSettingsDoc.DEFAULT_TARIFF] = now
        if (old.restrictToUsable != new.restrictToUsable) out[EvSettingsDoc.RESTRICT] = now
        return new.copy(settings = settings) to out
    }

    fun encodeStamps(stamps: Map<String, Long>): String =
        buildJsonObject { for ((k, v) in stamps.toSortedMap()) put(k, v) }.toString()

    fun decodeStamps(text: String?): Map<String, Long> {
        val o = text?.let { EvSettingsDoc.parseText(it) } ?: return emptyMap()
        return o.mapNotNull { (k, v) -> (v as? JsonPrimitive)?.longOrNull?.let { k to it } }.toMap()
    }
}
