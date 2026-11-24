package com.smsoft.carnavigationhelper.evsync

import com.smsoft.carnavigationhelper.data.BoundedRead
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.put
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL

/** GET/PUT /api/settings/ev on the sync API of the add-on (same address and token as the music sync and the trips). */
class HttpEvSettingsApi(baseUrl: String, private val token: String) : EvSettingsApi {
    private val base = baseUrl.trim().trimEnd('/')

    override fun get(): EvFetchResult = when (val r = call("GET", null)) {
        is Raw.Failed -> r.fetch()
        is Raw.Answer -> when {
            r.code == 401 -> EvFetchResult.Unauthorized
            r.code == 404 || r.code == 405 -> EvFetchResult.NotSupported
            r.code in 200..299 -> parseDoc(r.body)?.let { EvFetchResult.Ok(it) } ?: EvFetchResult.Malformed
            else -> EvFetchResult.ServerError(r.code)
        }
    }

    override fun put(baseRevision: Int, settings: JsonObject): EvPutResult {
        val body = buildJsonObject {
            put("base_revision", baseRevision)
            put("settings", settings)
        }.toString()
        if (body.toByteArray(Charsets.UTF_8).size > MAX_BODY_BYTES) return EvPutResult.Rejected
        return when (val r = call("PUT", body)) {
            is Raw.Failed -> r.put()
            is Raw.Answer -> when {
                r.code == 401 -> EvPutResult.Unauthorized
                r.code == 404 || r.code == 405 -> EvPutResult.NotSupported
                r.code == 400 || r.code == 413 -> EvPutResult.Rejected
                r.code == 409 -> parseDoc(r.body)?.let { EvPutResult.Conflict(it) } ?: EvPutResult.Malformed
                r.code in 200..299 -> parseDoc(r.body)?.let { EvPutResult.Ok(it) } ?: EvPutResult.Malformed
                else -> EvPutResult.ServerError(r.code)
            }
        }
    }

    private sealed interface Raw {
        data class Answer(val code: Int, val body: String?) : Raw
        data class Failed(val code: Int, val message: String?) : Raw {
            fun fetch(): EvFetchResult = if (code == 0) EvFetchResult.NetworkError(message) else EvFetchResult.ServerError(code)
            fun put(): EvPutResult = if (code == 0) EvPutResult.NetworkError(message) else EvPutResult.ServerError(code)
        }
    }

    private fun call(method: String, body: String?): Raw {
        if (!base.startsWith("http://") && !base.startsWith("https://")) return Raw.Failed(-1, null)
        val conn = try {
            URL("$base/api/settings/ev").openConnection() as HttpURLConnection
        } catch (e: IOException) {
            return Raw.Failed(0, e.message)
        }
        try {
            conn.connectTimeout = 10_000
            conn.readTimeout = 30_000
            // The token must never follow a redirect to another host
            conn.instanceFollowRedirects = false
            conn.requestMethod = method
            conn.setRequestProperty("Authorization", "Bearer $token")
            conn.setRequestProperty("Accept", "application/json")
            if (body != null) {
                conn.doOutput = true
                conn.setRequestProperty("Content-Type", "application/json; charset=utf-8")
                val bytes = body.toByteArray(Charsets.UTF_8)
                conn.setFixedLengthStreamingMode(bytes.size)
                conn.outputStream.use { it.write(bytes) }
            }
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val text = stream?.use { BoundedRead.textOrNull(it) }
            return Raw.Answer(code, text)
        } catch (e: IOException) {
            return Raw.Failed(0, e.message)
        } finally {
            conn.disconnect()
        }
    }

    companion object {
        /** The add-on refuses documents over 1 MB. */
        const val MAX_BODY_BYTES = 1_000_000

        /** {revision, settings} of an answer, or null when it is not that. */
        fun parseDoc(text: String?): RemoteDoc? {
            val o = text?.let { EvSettingsDoc.parseText(it) } ?: return null
            val revision = (o["revision"] as? JsonPrimitive)?.intOrNull ?: return null
            if (revision < 0) return null
            val settings = o["settings"] as? JsonObject ?: return null
            return RemoteDoc(revision, settings)
        }
    }
}
