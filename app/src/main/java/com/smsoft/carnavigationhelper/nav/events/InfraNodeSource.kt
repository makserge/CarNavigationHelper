package com.smsoft.carnavigationhelper.nav.events

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import java.net.HttpURLConnection
import java.net.URL
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.OffsetDateTime
import java.time.ZoneId
import kotlin.coroutines.resume

/** Asks InfraNode for the raw `road-events` answer of one city; null when the server could not be asked (HTTP error, timeout, 429). */
interface InfraNodeClient {
    suspend fun cityRoadEvents(slug: String): String?
}

/** [InfraNodeClient] on HttpURLConnection. Only the city slug is sent, never a position. */
class HttpInfraNodeClient(private val baseUrl: String = InfraNodeSource.BASE_URL) : InfraNodeClient {
    override suspend fun cityRoadEvents(slug: String): String? {
        if (!SLUG.matches(slug)) return null
        val url = baseUrl.trim().trimEnd('/') + "/api/v1/cities/" + slug + "/road-events"
        return withContext(Dispatchers.IO) {
            val connection = try {
                URL(url).openConnection() as HttpURLConnection
            } catch (e: Exception) {
                return@withContext null
            }
            try {
                suspendCancellableCoroutine<String?> { cont ->
                    cont.invokeOnCancellation { connection.disconnect() }
                    val text = try {
                        connection.connectTimeout = 5_000
                        connection.readTimeout = 15_000
                        connection.setRequestProperty("User-Agent", "CarNavigationHelper/1.0 (Android)")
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
    }

    private companion object {
        const val MAX_BYTES = 4_000_000
        val SLUG = Regex("[a-z]{3,20}")
    }
}

/** Pure parsing of the InfraNode `road-events` answer. Events without usable coordinates are skipped and counted. */
object InfraNodeParser {
    class Parsed(val events: List<RoadEvent>, val skippedNoCoordinates: Int, val skippedOffCarriageway: Int, val skippedExpired: Int)

    private val json = Json { ignoreUnknownKeys = true; isLenient = true }
    private val berlin = ZoneId.of("Europe/Berlin")
    private val fullClosure = Regex("vollsperrung|vollst(ä|ae)ndig gesperrt|voll gesperrt", RegexOption.IGNORE_CASE)
    private val partialClosure = Regex("teilsperrung|halbseitig|fahrtrichtungssperrung|einseitig gesperrt", RegexOption.IGNORE_CASE)
    private val laneReduced = Regex("fahrstreifen.{0,20}(verengt|reduziert|gesperrt)|fahrbahnverengung|engstelle|verengt", RegexOption.IGNORE_CASE)
    private val dmy = Regex("""(\d{1,2})\.(\d{1,2})\.(\d{4})""")

    /**
     * Null when the body is not an InfraNode envelope; an empty result for `not_covered` / `disabled` or `data: null`
     * (the source has nothing for this city, which is not a failure).
     */
    fun parse(body: String, slug: String, nowMs: Long): Parsed? {
        val root = try {
            json.parseToJsonElement(body)
        } catch (e: Exception) {
            return null
        } as? JsonObject ?: return null
        val empty = Parsed(emptyList(), 0, 0, 0)
        val status = text((root["meta"] as? JsonObject)?.get("source_status"))
        if (status == "not_covered" || status == "disabled") return empty
        val data = root["data"] as? JsonObject ?: return if (root.containsKey("data")) empty else null
        val events = ((data["payload"] as? JsonObject)?.get("events")) as? JsonArray ?: return empty
        val attr = attribution(data)
        val out = ArrayList<RoadEvent>()
        var noCoords = 0
        var offRoad = 0
        var expired = 0
        for (item in events) {
            val obj = item as? JsonObject ?: continue
            val lat = number(obj["lat"])
            val lon = number(obj["lon"])
            if (lat == null || lon == null || lat !in -90.0..90.0 || lon !in -180.0..180.0 || (lat == 0.0 && lon == 0.0)) {
                noCoords++
                continue
            }
            val areas = text(obj["affected_areas"])
            val severity = text(obj["severity"])
            val all = listOf(
                text(obj["name"]), text(obj["street"]), text(obj["description"]), text(obj["content"]),
                text(obj["reason"]), text(obj["section"]), text(obj["event_type_label"]), text(obj["event_type"]),
                text(obj["subtype"]), severity, areas,
            ).filter { it.isNotEmpty() }
            val blob = all.joinToString(" ")
            val isFull = fullClosure.containsMatchIn(blob) && !partialClosure.containsMatchIn(blob)
            // Works on parking bays, footways or tree pits only never touch the carriageway
            if (!isFull && areas.isNotEmpty() && !areas.contains("fahrbahn", ignoreCase = true)) {
                offRoad++
                continue
            }
            val window = window(obj, nowMs)
            if (window != null && window.endMs < nowMs) {
                expired++
                continue
            }
            val title = text(obj["name"]).ifEmpty { text(obj["street"]) }
            val subtitle = listOf("section", "affected_areas", "event_type_label", "reason", "organisation")
                .firstNotNullOfOrNull { k -> text(obj[k]).takeIf { it.isNotEmpty() } }.orEmpty().take(160)
            val lines = listOf("content", "description", "reason", "section", "event_type_label")
                .mapNotNull { k -> text(obj[k]).takeIf { it.isNotEmpty() }?.take(300) }.distinct()
            val partial = !isFull && partialClosure.containsMatchIn(blob)
            val type = if (isFull || partial) RoadEventType.CLOSURE else RoadEventType.ROADWORKS
            val id = "infranode:$slug:" + text(obj["id"]).ifEmpty { "$lat,$lon:$title" }
            out += RoadEvent(
                identifier = id,
                type = type,
                title = title,
                subtitle = subtitle,
                description = lines,
                lat = lat,
                lon = lon,
                blocked = isFull,
                future = false,
                displayType = when {
                    isFull -> "CLOSURE"
                    partial -> "CLOSURE_PARTIAL"
                    else -> "ROADWORKS"
                },
                windows = listOfNotNull(window),
                maxSpeedKmh = EventSchedule.maxSpeedKmh(lines),
                sourceId = InfraNodeSource.ID,
                attribution = attr,
                impact = when {
                    isFull -> null
                    partial -> ImpactHint.PARTIAL_CLOSURE
                    laneReduced.containsMatchIn(blob) -> ImpactHint.LANE_REDUCED
                    else -> null
                },
            )
        }
        return Parsed(out, noCoords, offRoad, expired)
    }

    private fun attribution(data: JsonObject): String? {
        val a = data["attribution"] as? JsonObject
        val who = text(a?.get("text"))
        val licence = when (val id = text(data["license_id"])) {
            "dl_de_by_2_0" -> "dl-de/by-2.0"
            "dl_de_zero_2_0" -> "dl-de/zero-2.0"
            else -> id
        }
        if (who.isEmpty() && licence.isEmpty()) return null
        return listOf(who, licence).filter { it.isNotEmpty() }.joinToString(", ") + " (via InfraNode)"
    }

    /** From `start`/`end` or `validity.from`/`to`: "dd.mm.yyyy" (the end counts to the end of that day), ISO with offset, or ISO local (Berlin time). */
    private fun window(obj: JsonObject, nowMs: Long): TimeWindow? {
        val validity = obj["validity"] as? JsonObject
        val from = text(obj["start"]).ifEmpty { text(validity?.get("from")) }
        val to = text(obj["end"]).ifEmpty { text(validity?.get("to")) }
        val start = instant(from, endOfDay = false)
        val end = instant(to, endOfDay = true)
        if (start == null && end == null) return null
        return TimeWindow(start ?: 0L, end ?: Long.MAX_VALUE / 4)
    }

    private fun instant(s: String, endOfDay: Boolean): Long? {
        if (s.isEmpty()) return null
        dmy.matchEntire(s)?.let { m ->
            return try {
                val d = LocalDate.of(m.groupValues[3].toInt(), m.groupValues[2].toInt(), m.groupValues[1].toInt())
                val t = if (endOfDay) d.plusDays(1).atStartOfDay(berlin).toInstant().toEpochMilli() - 1 else d.atStartOfDay(berlin).toInstant().toEpochMilli()
                t
            } catch (e: Exception) {
                null
            }
        }
        if (s.length == 10) {
            try {
                val d = LocalDate.parse(s)
                return if (endOfDay) d.plusDays(1).atStartOfDay(berlin).toInstant().toEpochMilli() - 1 else d.atStartOfDay(berlin).toInstant().toEpochMilli()
            } catch (e: Exception) {
                return null
            }
        }
        return try {
            OffsetDateTime.parse(s).toInstant().toEpochMilli()
        } catch (e: Exception) {
            try {
                LocalDateTime.parse(s).atZone(berlin).toInstant().toEpochMilli()
            } catch (e2: Exception) {
                null
            }
        }
    }

    private fun primitive(e: JsonElement?): JsonPrimitive? = (e as? JsonPrimitive)?.takeIf { it !is JsonNull }
    private fun text(e: JsonElement?): String = primitive(e)?.contentOrNull?.trim().orEmpty()
    private fun number(e: JsonElement?): Double? = primitive(e)?.contentOrNull?.trim()?.toDoubleOrNull()?.takeIf { it.isFinite() }
}

/**
 * Source #2: InfraNode (https://infranode.dev, open proxy of city open data), inner-city roadworks and closures of ten
 * German cities. Only events that carry coordinates are used (point events); the others, for instance all of Berlin, are
 * skipped and counted in the log, no geocoding. A city is requested only while the route corridor touches its area.
 * `not_covered` and `disabled` answers mean no data. Licence attribution comes per event from the answer.
 */
class InfraNodeSource(
    private val client: InfraNodeClient,
    override val pollIntervalMs: Long = DEFAULT_POLL_MS,
    private val log: (String) -> Unit = {},
) : RoadDataSource {
    companion object {
        const val ID = "infranode"
        const val NAME = "InfraNode (city open data)"
        const val ATTRIBUTION = "City open data via infranode.dev: Berlin VIZ, Freie und Hansestadt Hamburg, Landeshauptstadt München (dl-de/by-2.0), Stadt Köln (dl-de/zero-2.0), other cities as stated per event"
        const val BASE_URL = "https://infranode.dev"
        const val DEFAULT_POLL_MS = 15 * 60_000L

        /** City slug to a rough bounding box (lat/lon) of the urban area. */
        val CITIES: Map<String, Coverage.BBox> = linkedMapOf(
            "berlin" to Coverage.BBox(52.34, 13.09, 52.68, 13.76),
            "bremen" to Coverage.BBox(53.01, 8.48, 53.23, 8.99),
            "dortmund" to Coverage.BBox(51.41, 7.30, 51.60, 7.64),
            "dresden" to Coverage.BBox(50.97, 13.58, 51.20, 13.97),
            "hamburg" to Coverage.BBox(53.39, 9.73, 53.74, 10.33),
            "koeln" to Coverage.BBox(50.83, 6.77, 51.09, 7.16),
            "leipzig" to Coverage.BBox(51.23, 12.24, 51.45, 12.54),
            "muenchen" to Coverage.BBox(48.06, 11.36, 48.25, 11.72),
            "rostock" to Coverage.BBox(53.99, 11.97, 54.22, 12.30),
            "stuttgart" to Coverage.BBox(48.69, 9.04, 48.87, 9.32),
        )
    }

    override val id = ID
    override val name = NAME
    override val attribution = ATTRIBUTION
    override val coverage: Coverage = Coverage.Union(CITIES.values.toList())
    override val maxAgeMs = 3 * 60 * 60_000L
    override val retryMs = 2 * 60_000L

    private class CityState(val events: List<RoadEvent>, val okAtMs: Long)

    private val cities = HashMap<String, CityState>()

    private fun slugs(corridor: Corridor) = CITIES.filter { it.value.intersects(corridor) }.keys.toList()

    override fun requestKey(corridor: Corridor): String = slugs(corridor).joinToString(",")

    override suspend fun fetch(corridor: Corridor, nowMs: Long): FetchResult {
        val wanted = slugs(corridor)
        cities.keys.retainAll(wanted.toSet())
        if (wanted.isEmpty()) return FetchResult(emptyList(), ok = true)
        val results = coroutineScope {
            wanted.map { slug ->
                async {
                    val body = try {
                        client.cityRoadEvents(slug)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        null
                    }
                    slug to body?.let { withContext(Dispatchers.Default) { InfraNodeParser.parse(it, slug, nowMs) } }
                }
            }.awaitAll()
        }
        var anyOk = false
        val stale = HashSet<String>()
        for ((slug, parsed) in results) {
            if (parsed != null) {
                anyOk = true
                cities[slug] = CityState(parsed.events, nowMs)
                if (parsed.skippedNoCoordinates > 0 || parsed.skippedOffCarriageway > 0 || parsed.skippedExpired > 0) {
                    log("InfraNode $slug: ${parsed.events.size} events used, ${parsed.skippedNoCoordinates} skipped without coordinates, " +
                        "${parsed.skippedOffCarriageway} off the carriageway, ${parsed.skippedExpired} expired")
                }
            } else {
                // A failed city keeps its last answer while it is not older than maxAgeMs
                val old = cities[slug]
                if (old != null && nowMs - old.okAtMs > maxAgeMs) cities.remove(slug)
                cities[slug]?.events?.forEach { stale += it.identifier }
            }
        }
        return FetchResult(cities.values.flatMap { it.events }, ok = anyOk, staleIds = stale)
    }

    override fun reset() {
        cities.clear()
    }
}

/** The registry: the sources of the app in priority order (an event of an earlier source wins a duplicate). */
object RoadSources {
    class Info(val id: String, val name: String, val attribution: String)

    /** What the settings list shows (no clients needed). Keep in step with [default]. */
    val info: List<Info> = listOf(
        Info(AutobahnSource.ID, AutobahnSource.NAME, AutobahnSource.ATTRIBUTION),
        Info(InfraNodeSource.ID, InfraNodeSource.NAME, InfraNodeSource.ATTRIBUTION),
    )

    fun default(autobahn: AutobahnClient, infranode: InfraNodeClient, log: (String) -> Unit = {}): List<RoadDataSource> =
        listOf(AutobahnSource(autobahn), InfraNodeSource(infranode, log = log))
}
