package com.smsoft.carnavigationhelper.nav.search

import com.smsoft.carnavigationhelper.nav.RoutePoint
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import kotlin.math.abs

/** A destination the user chose before. */
@Serializable
data class HistoryEntry(
    val name: String,
    val address: String,
    val lat: Double,
    val lon: Double,
    val timestampMs: Long,
) {
    val point: RoutePoint get() = RoutePoint(lat, lon)

    /** The entry in the form of a search result, for the steps that follow a tap on a result. */
    fun toPlaceResult(): PlaceResult = PlaceResult(id = 0L, title = name, subtitle = address, kind = "", point = point)

    companion object {
        fun from(result: PlaceResult, nowMs: Long) =
            HistoryEntry(result.title, result.subtitle, result.point.lat, result.point.lon, nowMs)
    }
}

/** The list of recent destinations: newest first, no duplicates, at most [LIMIT] (pure, unit-tested). */
object SearchHistoryRules {
    const val LIMIT = 30

    // About 11 m: two results this close are the same place
    private const val SAME_PLACE_DEGREES = 0.0001

    private val json = Json { ignoreUnknownKeys = true }

    /** Same place: same name and address, or (almost) the same position. */
    fun samePlace(a: HistoryEntry, b: HistoryEntry): Boolean =
        (a.name.trim().equals(b.name.trim(), ignoreCase = true) && a.address.trim().equals(b.address.trim(), ignoreCase = true)) ||
            (abs(a.lat - b.lat) < SAME_PLACE_DEGREES && abs(a.lon - b.lon) < SAME_PLACE_DEGREES)

    /** [entry] goes first; an older entry of the same place is dropped; the list is cut to [limit]. */
    fun add(list: List<HistoryEntry>, entry: HistoryEntry, limit: Int = LIMIT): List<HistoryEntry> {
        if (entry.name.isBlank() && entry.address.isBlank()) return list
        return (listOf(entry) + list.filterNot { samePlace(it, entry) }).take(limit)
    }

    fun remove(list: List<HistoryEntry>, entry: HistoryEntry): List<HistoryEntry> = list.filterNot { samePlace(it, entry) }

    fun encode(list: List<HistoryEntry>): String = json.encodeToString(ListSerializer(HistoryEntry.serializer()), list)

    /** Unreadable or missing text is an empty list. */
    fun decode(text: String?): List<HistoryEntry> {
        if (text.isNullOrBlank()) return emptyList()
        return runCatching { json.decodeFromString(ListSerializer(HistoryEntry.serializer()), text) }
            .getOrDefault(emptyList())
            .filter { it.lat in -90.0..90.0 && it.lon in -180.0..180.0 }
            .take(LIMIT)
    }
}
