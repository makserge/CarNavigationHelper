package com.smsoft.carnavigationhelper.nav.search

import com.smsoft.carnavigationhelper.nav.RoutePoint

/** Orders raw rows of the place database for the result list. */
object Ranker {
    const val LIMIT = 20

    fun kindScore(kind: String): Double = when (kind) {
        "address" -> 12.0
        "street" -> 10.0
        "place" -> 8.0
        "poi" -> 5.0
        else -> 0.0
    }

    /**
     * Up to 40 points, 20 at 10 km, falling towards 0 far away. Without a position 0. Towns are searched far away
     * as often as near, so a "place" row only gets [PLACE_DISTANCE_FACTOR] of it (a street next to the car must not
     * beat the town the user typed).
     */
    fun distanceScore(row: PlaceRow, near: RoutePoint?): Double {
        if (near == null) return 0.0
        val km = near.distanceTo(RoutePoint(row.lat, row.lon)) / 1000.0
        val score = 40.0 / (1.0 + km / 10.0)
        return if (row.kind == "place") score * PLACE_DISTANCE_FACTOR else score
    }

    const val PLACE_DISTANCE_FACTOR = 0.3

    /** The name is exactly the typed words ("hamburg" for the row "Hamburg"). */
    fun isWholeName(name: String, queryTokens: List<String>): Boolean =
        queryTokens.isNotEmpty() && QueryBuilder.tokens(name) == queryTokens

    /** Extra points for a name that is exactly what was typed: a town +40, a POI +15, other rows 0. */
    fun wholeNameBonus(row: PlaceRow, queryTokens: List<String>): Double {
        if (!isWholeName(row.name, queryTokens)) return 0.0
        return when (row.kind) {
            "place" -> 40.0
            "poi" -> 15.0
            else -> 0.0
        }
    }

    fun nameScore(row: PlaceRow, queryTokens: List<String>): Double {
        val nameWords = QueryBuilder.tokens(row.name)
        var score = 0.0
        for (q in queryTokens) {
            score += when {
                nameWords.any { it == q } -> 30.0
                nameWords.any { it.startsWith(q) } -> 15.0
                else -> 0.0
            }
        }
        // The house number the user typed is the one of this address: it beats 5 vs 50, 51 ...
        val number = row.housenumber?.let { QueryBuilder.normalize(it) }
        if (!number.isNullOrEmpty() && queryTokens.any { it == number && it.first().isDigit() }) score += 25.0
        return score
    }

    fun score(row: PlaceRow, queryTokens: List<String>, near: RoutePoint?): Double =
        row.importance.toDouble() + nameScore(row, queryTokens) + wholeNameBonus(row, queryTokens) + kindScore(row.kind) +
            distanceScore(row, near)

    /** The [limit] best rows, best first. Equal scores keep the order of [rows] (stable sort). */
    fun rank(rows: List<PlaceRow>, query: String, near: RoutePoint?, limit: Int = LIMIT): List<PlaceResult> {
        val tokens = QueryBuilder.tokens(query)
        return rows.map { it to score(it, tokens, near) }
            .sortedByDescending { it.second }
            .take(limit)
            .map { toResult(it.first) }
    }

    fun toResult(row: PlaceRow): PlaceResult {
        val streetPart = listOfNotNull(
            row.street?.takeIf { it.isNotBlank() },
            row.housenumber?.takeIf { it.isNotBlank() },
        ).joinToString(" ")
        val cityPart = listOfNotNull(
            row.postcode?.takeIf { it.isNotBlank() },
            row.city?.takeIf { it.isNotBlank() },
        ).joinToString(" ")
        val subtitle = listOf(streetPart.takeIf { it != row.name }, cityPart)
            .filter { !it.isNullOrBlank() }.joinToString(", ")
        return PlaceResult(row.id, row.name, subtitle, row.kind, RoutePoint(row.lat, row.lon))
    }
}
