package com.smsoft.carnavigationhelper.nav.search

import com.smsoft.carnavigationhelper.nav.RoutePoint

/** A raw row of the places table. */
data class PlaceRow(
    val id: Long,
    val name: String,
    val kind: String,
    val street: String?,
    val housenumber: String?,
    val postcode: String?,
    val city: String?,
    val lat: Double,
    val lon: Double,
    val importance: Int,
)

/** A found place, ready to show: [title] and [subtitle] are the two lines of a result row. */
data class PlaceResult(
    val id: Long,
    val title: String,
    val subtitle: String,
    val kind: String,
    val point: RoutePoint,
    /** Found by the online fallback, not in the offline data. */
    val online: Boolean = false,
    /** Found only by the tolerant matching (typo, other spelling); listed after the exact and prefix matches. */
    val fuzzy: Boolean = false,
)

/** What a search found; [onlineError] is set when the online fallback was tried and failed. */
data class SearchOutcome(val results: List<PlaceResult>, val onlineError: Boolean = false)

interface PlaceSearch {
    /** True when at least one address database is installed. */
    suspend fun hasData(): Boolean

    /** The best matches for [query], closer to [near] preferred. Empty without data or match. */
    suspend fun search(query: String, near: RoutePoint?): List<PlaceResult>

    /** Like [search], with the status of an online fallback. */
    suspend fun searchWithStatus(query: String, near: RoutePoint?): SearchOutcome = SearchOutcome(search(query, near))
}
