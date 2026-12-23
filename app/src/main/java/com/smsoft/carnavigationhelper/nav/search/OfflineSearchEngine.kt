package com.smsoft.carnavigationhelper.nav.search

import com.smsoft.carnavigationhelper.nav.RoutePoint

/** The indexed queries the engine needs; the SQLite implementation is in [SqlitePlaceSearch], tests use a list. */
interface RowSource {
    /** Rows whose FTS text matches [match] (prefix terms, all must match), inside [box] when given. At most a few hundred. */
    fun strict(match: String, box: SearchArea.Box?): List<PlaceRow>

    /** Rows of kind "place" (towns, villages, districts) matching [match]. */
    fun places(match: String): List<PlaceRow>

    /** A loose candidate pool for the tolerant matching: rows matching [match] in [box]. A few thousand at most. */
    fun candidates(match: String, box: SearchArea.Box?): List<PlaceRow>
}

/**
 * The offline search in three steps, each only when the previous found fewer than [FEW] places:
 * 1. every token a prefix, in the surroundings of the car and then in the whole region (also ae/oe/ue spelling);
 * 2. a token that is a town ("schwandorf") is no text of the rows (street and POI rows carry no city or only the
 *    district): it becomes the anchor, the other tokens are searched around it (a house number the data lacks is dropped);
 * 3. tolerant matching ([FuzzyMatcher]) over a loose indexed prefix pool.
 * Exact and prefix matches always come before tolerant ones.
 */
class OfflineSearchEngine(private val source: RowSource) {
    fun search(query: String, near: RoutePoint?): List<PlaceResult> {
        val tokens = QueryBuilder.tokens(query).take(QueryBuilder.MAX_TOKENS)
        val match = QueryBuilder.build(query) ?: return emptyList()
        var rows = strict(match, near)
        if (rows.isEmpty()) QueryBuilder.alternate(query)?.let { rows = strict(it, near) }
        rows = withTowns(rows, match, tokens)
        val out = ArrayList<PlaceResult>(Ranker.rank(rows, query, near))
        if (rows.size >= FEW) return out
        val seen = rows.mapTo(HashSet()) { Triple(it.id, it.lat, it.lon) }

        val anchor = findAnchor(tokens, near)
        var restTokens = tokens
        var around = near
        if (anchor != null) {
            restTokens = tokens.filterIndexed { i, _ -> i != anchor.tokenIndex }
            around = RoutePoint(anchor.row.lat, anchor.row.lon)
            val rest = restTokens.joinToString(" ")
            val box = SearchArea.around(around, ANCHOR_HALF)
            var anchored = QueryBuilder.build(rest)?.let { source.strict(it, box) } ?: emptyList()
            if (anchored.isEmpty() && restTokens.any { it.first().isDigit() }) {
                // The house number is not in the data: the street near the town is still the right answer
                val noNumber = restTokens.filter { !it.first().isDigit() }
                QueryBuilder.build(noNumber.joinToString(" "))?.let { anchored = source.strict(it, box) }
            }
            anchored = anchored.filter { seen.add(Triple(it.id, it.lat, it.lon)) }
            out += Ranker.rank(anchored, rest, around)
            if (out.size >= FEW) return out.take(Ranker.LIMIT)
        }

        // Tolerant matching: the tokens left, the words of the name and the city
        val tolerant = restTokens.filter { it.any { c -> !c.isDigit() } }
        val loose = FuzzyMatcher.candidateMatch(tolerant) ?: return out.take(Ranker.LIMIT)
        val looseFolded = FuzzyMatcher.candidateMatch(tolerant, folded = true)
        val box = around?.let { SearchArea.around(it, if (anchor != null) ANCHOR_HALF else SearchArea.HALF_LAT) }
        var pool = source.candidates(loose, box)
        if (pool.isEmpty() && looseFolded != null && looseFolded != loose) pool = source.candidates(looseFolded, box)
        if (pool.isEmpty() && tolerant.size > 1) {
            FuzzyMatcher.candidateMatch(listOf(tolerant.maxByOrNull { it.length }!!))?.let { pool = source.candidates(it, box) }
        }
        val scored = ArrayList<Pair<PlaceRow, Int>>()
        for (row in pool) {
            if (!seen.add(Triple(row.id, row.lat, row.lon))) continue
            val words = QueryBuilder.tokens(row.name + " " + (row.city ?: ""))
            val tier = FuzzyMatcher.tier(tolerant, words)
            if (tier != FuzzyMatcher.NONE) scored += row to tier
        }
        val ranked = scored.sortedWith(
            compareByDescending<Pair<PlaceRow, Int>> { it.second }
                .thenByDescending { Ranker.score(it.first, tolerant, around) },
        )
        for ((row, tier) in ranked) {
            if (out.size >= Ranker.LIMIT) break
            out += Ranker.toResult(row).copy(fuzzy = tier == FuzzyMatcher.FUZZY)
        }
        return out
    }

    /**
     * The near-the-car step stops at 5 local rows (streets "Hamburger Straße"), so a town far away ("Hamburg") would
     * never be seen. For a short query the towns matching it are always added (a small near town does not replace the far one), region-wide (cheap kind="place" query).
     */
    private fun withTowns(rows: List<PlaceRow>, match: String, tokens: List<String>): List<PlaceRow> {
        if (tokens.size > MAX_TOWN_TOKENS || tokens.any { it.first().isDigit() }) return rows
        return ResultMerge.rows(rows, source.places(match))
    }

    private fun strict(match: String, near: RoutePoint?): List<PlaceRow> {
        if (near == null) return source.strict(match, null)
        val local = source.strict(match, SearchArea.around(near))
        if (local.size >= ENOUGH_LOCAL) return local
        return ResultMerge.rows(local, source.strict(match, null))
    }

    private class Anchor(val tokenIndex: Int, val row: PlaceRow)

    /** The town that one of the [tokens] names (typos allowed), the one next to [near] when there are several. */
    private fun findAnchor(tokens: List<String>, near: RoutePoint?): Anchor? {
        if (tokens.size < 2) return null
        val textual = tokens.indices.filter { tokens[it].length >= 4 && tokens[it].any { c -> !c.isDigit() } }
        for (i in textual.reversed()) {
            val token = tokens[i]
            val places = listOf(false, true).mapNotNull { FuzzyMatcher.candidateMatch(listOf(token), it) }.distinct()
                .flatMap { source.places(it) }
            var best: PlaceRow? = null
            var bestTier = FuzzyMatcher.NONE
            for (row in places) {
                val tier = FuzzyMatcher.tier(listOf(token), QueryBuilder.tokens(row.name))
                if (tier == FuzzyMatcher.NONE) continue
                if (best == null || tier > bestTier || (tier == bestTier && closer(row, best, near))) {
                    best = row
                    bestTier = tier
                }
            }
            if (best != null) return Anchor(i, best)
        }
        return null
    }

    private fun closer(a: PlaceRow, b: PlaceRow, near: RoutePoint?): Boolean {
        if (near == null) return a.importance > b.importance
        return near.distanceTo(RoutePoint(a.lat, a.lon)) < near.distanceTo(RoutePoint(b.lat, b.lon))
    }

    companion object {
        const val FEW = 5
        const val ENOUGH_LOCAL = 5
        const val ANCHOR_HALF = 0.25
        const val MAX_TOWN_TOKENS = 2
    }
}
