package com.smsoft.carnavigationhelper.trips

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL

data class ItemError(val index: Int, val id: String?, val reason: String)

/** Answer of POST /api/trips, reduced to what the uploader needs. */
sealed interface TripApiResult {
    data class Ok(val inserted: Int, val updated: Int, val rejected: Int, val errors: List<ItemError>) : TripApiResult
    data object Unauthorized : TripApiResult
    data object TooLarge : TripApiResult
    data class ServerError(val code: Int) : TripApiResult
    data class NetworkError(val message: String?) : TripApiResult
}

/** The HTTP part of the upload, behind an interface so it can be faked. Blocking: call it off the main thread. */
interface TripApi {
    fun post(body: String): TripApiResult
}

/** POST /api/trips on the sync API of the add-on (same address and token as the music sync). */
class HttpTripApi(baseUrl: String, private val token: String) : TripApi {
    private val base = baseUrl.trim().trimEnd('/')
    private val json = Json { ignoreUnknownKeys = true }

    override fun post(body: String): TripApiResult {
        if (!base.startsWith("http://") && !base.startsWith("https://")) return TripApiResult.ServerError(0)
        val conn = try {
            URL("$base/api/trips").openConnection() as HttpURLConnection
        } catch (e: IOException) {
            return TripApiResult.NetworkError(e.message)
        }
        try {
            conn.connectTimeout = 10_000
            conn.readTimeout = 60_000
            // The token must never follow a redirect to another host
            conn.instanceFollowRedirects = false
            conn.requestMethod = "POST"
            conn.doOutput = true
            conn.setRequestProperty("Authorization", "Bearer $token")
            conn.setRequestProperty("Content-Type", "application/json; charset=utf-8")
            val bytes = body.toByteArray(Charsets.UTF_8)
            conn.setFixedLengthStreamingMode(bytes.size)
            conn.outputStream.use { it.write(bytes) }
            val code = conn.responseCode
            return when {
                code == 401 -> TripApiResult.Unauthorized
                code == 413 -> TripApiResult.TooLarge
                code in 200..299 -> {
                    val text = conn.inputStream.use { com.smsoft.carnavigationhelper.data.BoundedRead.textOrNull(it) }
                    (text?.let { parseAnswer(it) }) ?: TripApiResult.ServerError(code)
                }
                else -> TripApiResult.ServerError(code)
            }
        } catch (e: IOException) {
            return TripApiResult.NetworkError(e.message)
        } finally {
            conn.disconnect()
        }
    }

    private fun parseAnswer(text: String): TripApiResult.Ok? = runCatching {
        val o = json.parseToJsonElement(text).jsonObject
        TripApiResult.Ok(
            inserted = o["inserted"]?.jsonPrimitive?.intOrNull ?: 0,
            updated = o["updated"]?.jsonPrimitive?.intOrNull ?: 0,
            rejected = o["rejected"]?.jsonPrimitive?.intOrNull ?: 0,
            errors = o["errors"]?.jsonArray?.mapNotNull { e ->
                val eo = e.jsonObject
                val index = eo["index"]?.jsonPrimitive?.intOrNull ?: return@mapNotNull null
                ItemError(index, eo["id"]?.jsonPrimitive?.contentOrNull, eo["reason"]?.jsonPrimitive?.contentOrNull ?: "")
            } ?: emptyList(),
        )
    }.getOrNull()
}

/** Rules about the add-on address that the trip upload uses. */
object TripUrl {
    /** True when the address is plain http: the token and the trips travel unencrypted. */
    fun isPlainHttp(url: String): Boolean = url.trim().startsWith("http://", ignoreCase = true)
}

enum class UploadOutcome { NOTHING_TO_DO, DONE, RETRY, UNAUTHORIZED }

data class UploadReport(val outcome: UploadOutcome, val uploaded: Int = 0, val rejected: Int = 0, val dropped: Int = 0)

/** Sends the pending trips of the [store] in batches. Blocking. */
class TripUploader(
    private val store: TripStore,
    private val api: TripApi,
    private val log: (String) -> Unit = {},
    private val maxItems: Int = MAX_ITEMS,
    private val maxBytes: Int = MAX_BYTES,
    /** False: the "shape" (the driven route) is left out of the payload; the add-on contract allows that. */
    private val includeTrack: Boolean = true,
) {
    private var uploaded = 0
    private var rejected = 0
    private var dropped = 0

    fun run(): UploadReport {
        uploaded = 0
        rejected = 0
        dropped = 0
        // With the track on, the trips the add-on got without their track (sent while it was off) go again, now with it:
        // the add-on replaces the trip by its id. With the track off they are not sent again (the add-on has them)
        val pending = store.pending() + if (includeTrack) store.owedTracks() else emptyList()
        if (pending.isEmpty()) return UploadReport(UploadOutcome.NOTHING_TO_DO)
        for (batch in split(pending)) {
            val stop = send(batch)
            if (stop != null) return UploadReport(stop, uploaded, rejected, dropped)
        }
        return UploadReport(UploadOutcome.DONE, uploaded, rejected, dropped)
    }

    // Batches of at most maxItems trips and maxBytes of body
    private fun split(items: List<StoredTrip>): List<List<StoredTrip>> {
        val out = ArrayList<List<StoredTrip>>()
        var cur = ArrayList<StoredTrip>()
        var bytes = 2
        for (item in items) {
            val size = payload(item.json).toString().toByteArray(Charsets.UTF_8).size + 1
            if (cur.isNotEmpty() && (cur.size >= maxItems || bytes + size > maxBytes)) {
                out += cur
                cur = ArrayList()
                bytes = 2
            }
            cur += item
            bytes += size
        }
        if (cur.isNotEmpty()) out += cur
        return out
    }

    private fun payload(json: JsonObject): JsonObject =
        if (includeTrack || "shape" !in json) json else JsonObject(json - "shape")

    /** Null when the run goes on, otherwise the outcome that ends it. */
    private fun send(batch: List<StoredTrip>): UploadOutcome? {
        val body = JsonArray(batch.map { payload(it.json) }).toString()
        return when (val r = api.post(body)) {
            is TripApiResult.Ok -> {
                val bad = HashSet<Int>()
                for (e in r.errors) {
                    val item = batch.getOrNull(e.index) ?: continue
                    bad += e.index
                    rejected++
                    val dropNow = store.markRejected(item.id)
                    if (dropNow) dropped++
                    log("Trip ${item.id} rejected: ${e.reason}" + if (dropNow) " (dropped)" else "")
                }
                val accepted = batch.filterIndexed { i, _ -> i !in bad }
                // The counts must agree with the list, otherwise it is unclear which trips were stored: keep them
                // pending, sending the same trip again is safe
                if (r.inserted + r.updated != accepted.size) {
                    log("Unexpected answer: ${r.inserted}+${r.updated} stored for ${accepted.size} accepted trips")
                    return UploadOutcome.RETRY
                }
                // Sent without the track: the queue keeps the track of these, so switching it on later still delivers it
                val withoutTrack = if (includeTrack) emptyList() else accepted.filter { "shape" in it.json }.map { it.id }
                store.markUploaded(accepted.map { it.id }, withoutTrack)
                uploaded += accepted.size
                return null
            }
            TripApiResult.Unauthorized -> {
                log("Upload refused: wrong token")
                return UploadOutcome.UNAUTHORIZED
            }
            TripApiResult.TooLarge -> {
                if (batch.size > 1) {
                    val half = batch.size / 2
                    return send(batch.subList(0, half)) ?: send(batch.subList(half, batch.size))
                }
                val item = batch[0]
                rejected++
                dropped++
                store.markRejected(item.id, maxRejections = 1)
                log("Trip ${item.id} is too large for the add-on (dropped)")
                return null
            }
            is TripApiResult.ServerError -> {
                log("Upload failed: server answered ${r.code}")
                return UploadOutcome.RETRY
            }
            is TripApiResult.NetworkError -> {
                log("Upload failed: ${r.message}")
                return UploadOutcome.RETRY
            }
        }
    }

    companion object {
        const val MAX_ITEMS = 100
        // The add-on refuses bodies over 5 MB
        const val MAX_BYTES = 4_500_000
    }
}
