package com.smsoft.carnavigationhelper.data.transfer

import java.io.Closeable
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL

// "bytes 100-999/1000" -> start 100, last 999, total 1000 (total null for "*")
data class ContentRange(val start: Long, val last: Long, val total: Long?) {
    companion object {
        private val pattern = Regex("bytes\\s+(\\d+)-(\\d+)/(\\d+|\\*)")

        fun parse(header: String?): ContentRange? {
            val m = pattern.find(header ?: return null) ?: return null
            return ContentRange(
                m.groupValues[1].toLongOrNull() ?: return null,
                m.groupValues[2].toLongOrNull() ?: return null,
                m.groupValues[3].toLongOrNull(),
            )
        }
    }
}

// One answer of the server. close() hands a fully read connection back to the keep-alive pool and drops one that was
// not read to its end (that is the only case where the connection is disconnected)
class HttpReply internal constructor(
    val code: Int,
    private val conn: HttpURLConnection,
    private val cancel: TransferCancel?,
    // Gives the stream permit of the host back when the reply is closed
    private val onClosed: () -> Unit = {},
) : Closeable {
    private val canceller = Closeable { runCatching { conn.disconnect() } }
    private var closed = false

    // Set by the reader when it consumed the whole body (the declared length, or up to the end of the stream)
    @Volatile
    var bodyConsumed = false

    init {
        cancel?.register(canceller)
    }

    fun header(name: String): String? = conn.getHeaderField(name)?.trim()?.takeIf { it.isNotEmpty() }

    // -1 when the server did not say
    val contentLength: Long get() = conn.contentLengthLong

    val etag: String? get() = header("ETag")

    // A validator that can guard a byte range (RFC 9110: a weak ETag can not)
    val strongEtag: String? get() = etag?.takeIf { !it.startsWith("W/") }

    val lastModified: String? get() = header("Last-Modified")

    val contentRange: ContentRange? get() = ContentRange.parse(header("Content-Range"))

    // X-Max-Streams of the add-on; null for an older add-on that does not send it
    val maxStreams: Int? get() = header("X-Max-Streams")?.toIntOrNull()?.takeIf { it > 0 }

    val retryAfterSeconds: Int? get() = header("Retry-After")?.toIntOrNull()?.takeIf { it in 0..3600 }

    val acceptsRanges: Boolean get() = header("Accept-Ranges")?.contains("bytes", ignoreCase = true) == true

    val input: InputStream by lazy {
        if (code >= 400) conn.errorStream ?: java.io.ByteArrayInputStream(ByteArray(0)) else conn.inputStream
    }

    // Drains a small error body so the connection can be reused; anything bigger is dropped
    fun discardBody() {
        try {
            val buffer = ByteArray(2048)
            var total = 0
            while (total < 16 * 1024) {
                val n = input.read(buffer)
                if (n < 0) {
                    bodyConsumed = true
                    return
                }
                total += n
            }
        } catch (_: IOException) {
        }
    }

    override fun close() {
        if (closed) return
        closed = true
        cancel?.unregister(canceller)
        try {
            if (bodyConsumed) {
                runCatching { input.close() }
            } else {
                conn.disconnect()
            }
        } catch (_: Exception) {
        } finally {
            onClosed()
        }
    }
}

// A small HTTP/1.1 client on HttpURLConnection. Connections are kept alive: a body that was read to its end is closed,
// never disconnected (disconnect() drops the socket), so the next request of any worker reuses it.
class TransferHttp(
    private val headers: Map<String, String> = emptyMap(),
    private val connectTimeoutMs: Int = 10_000,
    private val readTimeoutMs: Int = 15_000,
    // The host's stream budget is shared by every client of that host (HostStreamBudget); false = no permits (tests)
    private val sharedBudget: Boolean = true,
) {
    // GET url, optionally with Range bytes=start-last (last < 0: open ended) and If-Range
    fun get(
        url: String,
        cancel: TransferCancel? = null,
        rangeStart: Long = -1,
        rangeLast: Long = -1,
        ifRange: String? = null,
        // false: "Connection: close". For one-shot big transfers: closing such a connection while a read blocks is
        // immediate, a kept-alive stream may first try to drain what is left
        keepAlive: Boolean = true,
    ): HttpReply {
        cancel?.throwIfCancelled()
        val budget = if (sharedBudget) HostStreamBudget.forUrl(url) else null
        // One permit per open reply: the add-on answers 503 above its per-client stream limit
        budget?.acquire(cancel)
        try {
            return open(url, cancel, rangeStart, rangeLast, ifRange, keepAlive, budget)
        } catch (e: Throwable) {
            budget?.release()
            throw e
        }
    }

    private fun open(
        url: String,
        cancel: TransferCancel?,
        rangeStart: Long,
        rangeLast: Long,
        ifRange: String?,
        keepAlive: Boolean,
        budget: HostStreamBudget?,
    ): HttpReply {
        val conn = URL(url).openConnection() as HttpURLConnection
        conn.requestMethod = "GET"
        conn.useCaches = false
        conn.connectTimeout = connectTimeoutMs
        conn.readTimeout = readTimeoutMs
        conn.setRequestProperty("Accept-Encoding", "identity")
        if (!keepAlive) conn.setRequestProperty("Connection", "close")
        for ((name, value) in headers) conn.setRequestProperty(name, value)
        // With an Authorization header redirects are not followed, so the token never goes to another host
        if (headers.keys.any { it.equals("Authorization", ignoreCase = true) }) conn.instanceFollowRedirects = false
        if (rangeStart >= 0) {
            conn.setRequestProperty("Range", if (rangeLast >= 0) "bytes=$rangeStart-$rangeLast" else "bytes=$rangeStart-")
            if (!ifRange.isNullOrBlank() && !ifRange.startsWith("W/")) conn.setRequestProperty("If-Range", ifRange)
        }
        val canceller = Closeable { runCatching { conn.disconnect() } }
        cancel?.register(canceller)
        val code = try {
            conn.responseCode
        } catch (e: IOException) {
            cancel?.unregister(canceller)
            runCatching { conn.disconnect() }
            cancel?.throwIfCancelled()
            throw e
        }
        cancel?.unregister(canceller)
        val reply = HttpReply(code, conn, cancel, onClosed = { budget?.release() })
        // The server's own limit is the budget of the host (an older add-on sends none: the default stays)
        if (budget != null) reply.maxStreams?.let { budget.setCapacity(it) }
        return reply
    }

    companion object {
        init {
            ensureConnectionPool()
        }

        // Idle connections per host kept for reuse (8, the add-on's stream limit). The platform reads the property once, when
        // its connection cache is first used by any HttpURLConnection of the process, so the application calls this at
        // start (CarNavigationHelperApplication), before the HA sync, the trips or the catalogue open a connection. Returns
        // true when it set the value (false: somebody set one already)
        fun ensureConnectionPool(): Boolean {
            if (System.getProperty("http.maxConnections") != null) return false
            System.setProperty("http.maxConnections", "8")
            return true
        }

        // Reads until len bytes are in the buffer or the stream ends; returns the bytes read (0 at the end).
        // One read() of a HttpURLConnection stream returns a few KiB at most, so a single call never fills a buffer
        fun readFill(input: InputStream, buffer: ByteArray, off: Int, len: Int): Int {
            var got = 0
            while (got < len) {
                val n = input.read(buffer, off + got, len - got)
                if (n < 0) break
                got += n
            }
            return got
        }
    }
}
