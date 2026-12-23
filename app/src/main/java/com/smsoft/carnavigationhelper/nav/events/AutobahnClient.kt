package com.smsoft.carnavigationhelper.nav.events

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import java.net.HttpURLConnection
import java.net.URL
import kotlin.coroutines.resume

/** Asks the Autobahn API for the events of one road. */
interface AutobahnClient {
    /** The events, or null when the server could not be asked or gave no usable answer. Never throws except for cancellation. */
    suspend fun fetch(road: String, type: RoadEventType): List<RoadEvent>?
}

/** [AutobahnClient] on HttpURLConnection. Only the road name (such as A93) is part of the request, never a position. */
class HttpAutobahnClient(private val baseUrl: String = AutobahnParser.BASE_URL) : AutobahnClient {

    override suspend fun fetch(road: String, type: RoadEventType): List<RoadEvent>? {
        if (!ROAD.matches(road)) return null
        val url = try {
            AutobahnParser.requestUrl(road, type, baseUrl)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            return null
        }
        val body = download(url) ?: return null
        // Parsing reads the time windows of every event out of its free text (regexes, a date loop per day of
        // long works): hundreds of milliseconds on the box, so not on the caller's (main) thread
        return withContext(Dispatchers.Default) { AutobahnParser.parse(body, type) }
    }

    private suspend fun download(url: String): String? = withContext(Dispatchers.IO) {
        val connection = try {
            URL(url).openConnection() as HttpURLConnection
        } catch (e: Exception) {
            return@withContext null
        }
        try {
            suspendCancellableCoroutine<String?> { cont ->
                // Closing the connection ends a blocked read when the request is cancelled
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
        const val CONNECT_TIMEOUT_MS = 5_000
        const val READ_TIMEOUT_MS = 8_000
        const val MAX_BYTES = 4_000_000
        const val USER_AGENT = "CarNavigationHelper/1.0 (Android)"
        val ROAD = Regex("A\\d{1,3}[a-z]?")
    }
}

/**
 * Test aid of debuggable builds only (see NavigationModule): when [dir] holds "<road>-<type>.json" (for example
 * "A93-roadworks.json", the API's own format), that file is the answer for the road and type; everything else goes
 * to [fallback]. Lets the road event display be checked on an emulator on a fixed set of events.
 */
class FixtureAutobahnClient(private val dir: java.io.File?, private val fallback: AutobahnClient) : AutobahnClient {
    override suspend fun fetch(road: String, type: RoadEventType): List<RoadEvent>? {
        val file = dir?.let { java.io.File(it, "$road-${type.path}.json") }
        val body = if (file != null) withContext(Dispatchers.IO) { if (file.isFile) file.readText() else null } else null
        return if (body != null) withContext(Dispatchers.Default) { AutobahnParser.parse(body, type) } else fallback.fetch(road, type)
    }
}
