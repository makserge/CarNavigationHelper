package com.smsoft.carnavigationhelper.nav.search

import com.smsoft.carnavigationhelper.data.maps.MapServerUrl
import com.smsoft.carnavigationhelper.nav.RoutePoint
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import kotlin.coroutines.resume

/** The result of an online search: [error] is set when the server could not be asked or gave no usable answer. */
data class OnlineOutcome(val results: List<PlaceResult>, val error: Boolean = false)

interface OnlineSearch {
    /** Never throws except for cancellation. */
    suspend fun search(query: String, near: RoutePoint?): OnlineOutcome
}

object OnlineSearchUrl {
    const val DEFAULT = "https://photon.komoot.io"

    /** "" for an empty text, the address without trailing slash, or null when it is not an http(s) address. */
    fun normalize(input: String): String? = MapServerUrl.normalize(input)
}

/** Pure request building and response parsing of the Photon geocoder (https://photon.komoot.io). */
object PhotonParser {
    const val LIMIT = 10
    private val json = Json { ignoreUnknownKeys = true }

    /** [lang] is "de", anything else is English. The position is only a bias and is left out when unknown. */
    fun requestUrl(baseUrl: String, query: String, lang: String, near: RoutePoint?, osmTag: String? = null): String {
        val sb = StringBuilder(baseUrl.trim().trimEnd('/'))
        sb.append("/api/?q=").append(URLEncoder.encode(query.trim(), "UTF-8"))
        if (osmTag != null) sb.append("&osm_tag=").append(URLEncoder.encode(osmTag, "UTF-8"))
        sb.append("&limit=").append(LIMIT)
        sb.append("&lang=").append(if (lang == "de") "de" else "en")
        // Only an approximate position (2 decimals, about 1 km) leaves the phone
        if (near != null) sb.append("&lat=").append(coarse(near.lat)).append("&lon=").append(coarse(near.lon))
        return sb.toString()
    }

    /** [degrees] rounded to 2 decimals (about 1 km), always with a dot. */
    internal fun coarse(degrees: Double): String = String.format(java.util.Locale.ROOT, "%.2f", degrees).let { if (it == "-0.00") "0.00" else it }

    /** The places of a GeoJSON FeatureCollection, or null when [body] is not one. Features without a position are skipped. */
    fun parse(body: String): List<PlaceResult>? {
        val root = try {
            json.parseToJsonElement(body) as? JsonObject
        } catch (e: Exception) {
            null
        } ?: return null
        val features = root["features"] as? JsonArray ?: return null
        val results = ArrayList<PlaceResult>()
        for (feature in features) {
            val row = toRow(feature, -(results.size + 1).toLong()) ?: continue
            results += Ranker.toResult(row).copy(online = true)
        }
        return results
    }

    private fun toRow(feature: JsonElement, id: Long): PlaceRow? {
        val obj = feature as? JsonObject ?: return null
        val coords = (obj["geometry"] as? JsonObject)?.get("coordinates") as? JsonArray ?: return null
        val lon = (coords.getOrNull(0) as? JsonPrimitive)?.doubleOrNull ?: return null
        val lat = (coords.getOrNull(1) as? JsonPrimitive)?.doubleOrNull ?: return null
        if (lat !in -90.0..90.0 || lon !in -180.0..180.0) return null
        val p = obj["properties"] as? JsonObject ?: return null
        fun str(key: String) = (p[key] as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }
        val street = str("street")
        val housenumber = str("housenumber")
        val name = str("name")
            ?: listOfNotNull(street, housenumber).joinToString(" ").takeIf { it.isNotEmpty() }
            ?: return null
        val osmKey = str("osm_key")
        val kind = when {
            housenumber != null -> "address"
            osmKey == "highway" -> "street"
            osmKey == "place" || osmKey == "boundary" -> "place"
            else -> "poi"
        }
        return PlaceRow(
            id = id, name = name, kind = kind, street = street, housenumber = housenumber,
            postcode = str("postcode"), city = str("city") ?: str("district") ?: str("county"),
            lat = lat, lon = lon, importance = 0,
        )
    }
}

/** Online fallback on a Photon server; [baseUrl] and [lang] are read per search so settings changes apply at once. */
class PhotonSearch(
    private val baseUrl: suspend () -> String,
    private val lang: suspend () -> String,
) : OnlineSearch {
    override suspend fun search(query: String, near: RoutePoint?): OnlineOutcome {
        // A category word ("tankstelle", "charging") first asks for that OSM tag; no hit: the plain name search
        val category = PoiCategory.parse(query)
        if (category != null) {
            val tagged = once(category.rest.ifEmpty { category.term }, near, category.tag)
            if (!tagged.error && tagged.results.isNotEmpty()) return tagged
        }
        return once(query, near, null)
    }

    private suspend fun once(query: String, near: RoutePoint?, osmTag: String?): OnlineOutcome {
        val url = try {
            PhotonParser.requestUrl(baseUrl(), query, lang(), near, osmTag)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            return OnlineOutcome(emptyList(), error = true)
        }
        val body = fetch(url) ?: return OnlineOutcome(emptyList(), error = true)
        val results = PhotonParser.parse(body) ?: return OnlineOutcome(emptyList(), error = true)
        return OnlineOutcome(results)
    }

    private suspend fun fetch(url: String): String? = withContext(Dispatchers.IO) {
        val connection = try {
            URL(url).openConnection() as HttpURLConnection
        } catch (e: Exception) {
            return@withContext null
        }
        try {
            suspendCancellableCoroutine<String?> { cont ->
                // Closing the connection ends a blocked read when the search is cancelled
                cont.invokeOnCancellation { connection.disconnect() }
                val text = try {
                    connection.connectTimeout = CONNECT_TIMEOUT_MS
                    connection.readTimeout = READ_TIMEOUT_MS
                    connection.setRequestProperty("User-Agent", USER_AGENT)
                    connection.setRequestProperty("Accept", "application/json")
                    if (connection.responseCode == 200) {
                        connection.inputStream.use { com.smsoft.carnavigationhelper.data.BoundedRead.textOrNull(it, MAX_BYTES) }
                    } else {
                        null
                    }
                } catch (e: Exception) {
                    null
                }
                cont.resume(text)
            }
        } finally {
            connection.disconnect()
        }
    }

    private companion object {
        const val CONNECT_TIMEOUT_MS = 2_000
        const val READ_TIMEOUT_MS = 3_000
        const val MAX_BYTES = 2_000_000
        const val USER_AGENT = "CarNavigationHelper/1.0 (Android)"
    }
}
