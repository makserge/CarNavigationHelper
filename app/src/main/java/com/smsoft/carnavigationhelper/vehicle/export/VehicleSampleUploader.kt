package com.smsoft.carnavigationhelper.vehicle.export

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.util.UUID

/** Answer of POST /api/vehicle/samples, reduced to what the uploader needs. */
sealed interface VehicleApiResult {
    data class Ok(val stored: Int, val updated: Int, val rejected: Int) : VehicleApiResult
    data object Unauthorized : VehicleApiResult
    data object TooLarge : VehicleApiResult

    /** 400: the add-on cannot read the body (a damaged row): the uploader isolates the row by halving. */
    data object BadRequest : VehicleApiResult

    /** 404: an add-on without the vehicle export (before 0.0.11). */
    data object NotSupported : VehicleApiResult
    data class ServerError(val code: Int) : VehicleApiResult
    data class NetworkError(val message: String?) : VehicleApiResult
}

/** The HTTP part, behind an interface so it can be faked. Blocking: call it off the main thread. */
interface VehicleApi {
    fun post(body: String): VehicleApiResult
}

/** POST {base}/api/vehicle/samples with the bearer token of the sync API (same address and token as the trips). */
class HttpVehicleApi(baseUrl: String, private val token: String) : VehicleApi {
    private val base = baseUrl.trim().trimEnd('/')
    private val json = Json { ignoreUnknownKeys = true }

    override fun post(body: String): VehicleApiResult {
        if (!base.startsWith("http://") && !base.startsWith("https://")) return VehicleApiResult.ServerError(0)
        val conn = try {
            URL("$base/api/vehicle/samples").openConnection() as HttpURLConnection
        } catch (e: IOException) {
            return VehicleApiResult.NetworkError(e.message)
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
                code == 401 -> VehicleApiResult.Unauthorized
                code == 413 -> VehicleApiResult.TooLarge
                code == 400 -> VehicleApiResult.BadRequest
                code == 404 -> VehicleApiResult.NotSupported
                code in 200..299 -> {
                    val text = conn.inputStream.use { com.smsoft.carnavigationhelper.data.BoundedRead.textOrNull(it) }
                    parseAnswer(text)
                }
                else -> VehicleApiResult.ServerError(code)
            }
        } catch (e: IOException) {
            return VehicleApiResult.NetworkError(e.message)
        } finally {
            conn.disconnect()
        }
    }

    // A 2xx is the acknowledgement; an answer that cannot be read still counts (the counts are only for the status line)
    private fun parseAnswer(text: String?): VehicleApiResult.Ok = runCatching {
        val o = json.parseToJsonElement(text ?: "{}").jsonObject
        VehicleApiResult.Ok(
            stored = o["stored"]?.jsonPrimitive?.intOrNull ?: 0,
            updated = o["updated"]?.jsonPrimitive?.intOrNull ?: 0,
            rejected = o["rejected"]?.jsonPrimitive?.intOrNull ?: 0,
        )
    }.getOrDefault(VehicleApiResult.Ok(0, 0, 0))
}

enum class VehicleUploadOutcome { NOTHING_TO_DO, DONE, RETRY, UNAUTHORIZED, NOT_SUPPORTED }

data class VehicleUploadReport(
    val outcome: VehicleUploadOutcome,
    /** Rows the add-on acknowledged (a 2xx), counted once. */
    val rowsSent: Int = 0,
    /** Rows the add-on rejected or that could not be sent at all (dropped). */
    val rowsRejected: Int = 0,
)

/**
 * Sends the closed segments of the [queue]: batches of at most [maxRows] rows and [maxBytes] of body (whole segments); 413 (and 400) halve the batch
 * down to the single row; a segment is deleted only after every row of its batch was answered with a 2xx. Sending again is safe (the add-on stores by
 * vehicle, time and key). Blocking.
 */
class VehicleSampleUploader(
    private val queue: VehicleSampleQueue,
    private val api: VehicleApi,
    private val vehicle: String = VEHICLE,
    private val log: (String) -> Unit = {},
    private val maxRows: Int = MAX_ROWS,
    private val maxBytes: Int = MAX_BYTES,
    private val newBatchId: () -> String = { UUID.randomUUID().toString() },
) {
    private var sent = 0
    private var rejected = 0

    fun run(): VehicleUploadReport {
        sent = 0
        rejected = 0
        queue.seal()
        if (queue.holding()) return VehicleUploadReport(VehicleUploadOutcome.NOTHING_TO_DO)
        val segments = queue.sealed()
        if (segments.isEmpty()) return VehicleUploadReport(VehicleUploadOutcome.NOTHING_TO_DO)
        for (batch in pack(segments)) {
            val stop = sendRows(batch.rows)
            if (stop != null) return VehicleUploadReport(stop, sent, rejected)
            batch.segments.forEach(queue::delete)
        }
        return VehicleUploadReport(VehicleUploadOutcome.DONE, sent, rejected)
    }

    private class Batch(val segments: List<Segment>, val rows: List<String>)

    // Whole segments up to the row and byte limit; unreadable lines are dropped here (one damaged line must not block the queue for ever)
    private fun pack(segments: List<Segment>): List<Batch> {
        val out = ArrayList<Batch>()
        var segs = ArrayList<Segment>()
        var rows = ArrayList<String>()
        var bytes = 0
        for (seg in segments) {
            val lines = queue.readRows(seg).filter { line ->
                val ok = isRow(line)
                if (!ok) {
                    rejected++
                    log("vehicle export: damaged row dropped in ${seg.file.name}")
                }
                ok
            }
            val size = lines.sumOf { it.toByteArray(Charsets.UTF_8).size + 1 }
            if (segs.isNotEmpty() && (rows.size + lines.size > maxRows || bytes + size > maxBytes)) {
                out += Batch(segs, rows)
                segs = ArrayList()
                rows = ArrayList()
                bytes = 0
            }
            segs += seg
            rows.addAll(lines)
            bytes += size
        }
        if (segs.isNotEmpty()) out += Batch(segs, rows)
        return out
    }

    private fun isRow(line: String): Boolean = runCatching { Json.parseToJsonElement(line) is JsonObject }.getOrDefault(false)

    private fun body(rows: List<String>): String =
        "{\"v\":1,\"vehicle\":" + kotlinx.serialization.json.JsonPrimitive(vehicle).toString() +
            ",\"batch\":\"" + newBatchId() + "\",\"rows\":[" + rows.joinToString(",") + "]}"

    /** Null when all rows are answered (stored or rejected), otherwise the outcome that ends the run. */
    private fun sendRows(rows: List<String>): VehicleUploadOutcome? {
        if (rows.isEmpty()) return null
        val text = body(rows)
        if (rows.size > 1 && (rows.size > maxRows || text.toByteArray(Charsets.UTF_8).size > maxBytes)) return halve(rows)
        return when (val r = api.post(text)) {
            is VehicleApiResult.Ok -> {
                sent += rows.size - r.rejected.coerceIn(0, rows.size)
                rejected += r.rejected.coerceIn(0, rows.size)
                if (r.rejected > 0) log("vehicle export: add-on rejected ${r.rejected} of ${rows.size} rows")
                null
            }
            VehicleApiResult.Unauthorized -> {
                log("vehicle export refused: wrong token")
                VehicleUploadOutcome.UNAUTHORIZED
            }
            VehicleApiResult.NotSupported -> {
                log("vehicle export: the add-on has no /api/vehicle/samples (update it)")
                VehicleUploadOutcome.NOT_SUPPORTED
            }
            VehicleApiResult.TooLarge, VehicleApiResult.BadRequest -> {
                if (rows.size > 1) return halve(rows)
                rejected++
                log("vehicle export: one row refused by the add-on (${if (r == VehicleApiResult.TooLarge) "413" else "400"}), dropped")
                null
            }
            is VehicleApiResult.ServerError -> {
                log("vehicle export failed: server answered ${r.code}")
                VehicleUploadOutcome.RETRY
            }
            is VehicleApiResult.NetworkError -> {
                log("vehicle export failed: ${r.message}")
                VehicleUploadOutcome.RETRY
            }
        }
    }

    private fun halve(rows: List<String>): VehicleUploadOutcome? {
        val half = rows.size / 2
        return sendRows(rows.subList(0, half)) ?: sendRows(rows.subList(half, rows.size))
    }

    companion object {
        /** Same string as the vehicle of the trips. */
        const val VEHICLE = "ID.3"
        const val MAX_ROWS = 5000

        // The add-on refuses bodies over 5 MB
        const val MAX_BYTES = 4_500_000
    }
}
