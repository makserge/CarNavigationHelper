package com.smsoft.carnavigationhelper.data.transfer

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import java.net.InetSocketAddress
import java.util.Random
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

// A local file server with switchable range support and injected faults, for the transfer engine tests
class FakeServer(@Volatile var data: ByteArray) {
    @Volatile var ranges = true
    @Volatile var etag: String? = "\"v1\""
    @Volatile var maxStreams: Int? = 8
    @Volatile var honourIfRange = true

    // The next requests (after the first skipRequests) answer 503
    val fail503 = AtomicInteger(0)
    @Volatile var faultSkip = 1

    // The next dropBudget responses (after faultSkip requests) are cut after dropAfterBytes
    val dropBudget = AtomicInteger(0)
    @Volatile var dropAfterBytes = 300_000

    // Sleep per 64 KiB chunk: a slow server
    @Volatile var chunkSleepMs = 0L

    // After this many requests the file's ETag changes (-1: never)
    @Volatile var etagChangesAfter = -1

    // Sends this many extra bytes after the file
    @Volatile var extraBytes = 0

    // Like the add-on's per-client budget: more than this many requests at once (0 = no limit) are answered 503
    @Volatile var enforceLimit = 0
    val rejected = AtomicInteger()

    // From this request on (0-based, -1 = never) a Range header is ignored and the whole file is answered with 200
    @Volatile var ignoreRangeFrom = -1

    // A 206 answers at most this many bytes of the range asked for (0 = all of it): a server that caps range sizes
    @Volatile var maxRangeBytes = 0

    // When set, every request needs "Authorization: Bearer <token>" (401 otherwise)
    @Volatile var token: String? = null

    // The body of GET /api/v1/files
    @Volatile var listing = "[]"
    val seenAuth = CopyOnWriteArrayList<String?>()

    val requests = CopyOnWriteArrayList<String>()
    val ports = CopyOnWriteArrayList<Int>()
    val concurrent = AtomicInteger()
    val maxConcurrent = AtomicInteger()
    private val counter = AtomicInteger()
    val probeBytes = AtomicInteger()

    private val server: HttpServer = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)

    val base get() = "http://127.0.0.1:${server.address.port}"
    val url get() = "$base/f"

    init {
        server.executor = Executors.newFixedThreadPool(16) { r -> Thread(r).also { it.isDaemon = true } }
        server.createContext("/f") { ex -> file(ex) }
        server.createContext("/api/probe") { ex -> probe(ex) }
        server.createContext("/api/v1/files") { ex ->
            if (ex.requestURI.path == "/api/v1/files") list(ex) else file(ex)
        }
        server.start()
    }

    fun stop() = server.stop(0)

    private fun unauthorized(ex: HttpExchange): Boolean {
        val auth = ex.requestHeaders.getFirst("Authorization")
        seenAuth.add(auth)
        val wanted = token ?: return false
        if (auth == "Bearer $wanted") return false
        ex.sendResponseHeaders(401, -1)
        ex.close()
        return true
    }

    private fun list(ex: HttpExchange) {
        try {
            if (unauthorized(ex)) return
            maxStreams?.let { ex.responseHeaders.add("X-Max-Streams", it.toString()) }
            val bytes = listing.toByteArray(Charsets.UTF_8)
            ex.sendResponseHeaders(200, bytes.size.toLong())
            ex.responseBody.use { it.write(bytes) }
        } catch (_: Exception) {
        } finally {
            ex.close()
        }
    }

    private fun file(ex: HttpExchange) {
        if (unauthorized(ex)) return
        val index = counter.getAndIncrement()
        val now = concurrent.incrementAndGet()
        maxConcurrent.accumulateAndGet(now) { a, b -> maxOf(a, b) }
        try {
            val range = ex.requestHeaders.getFirst("Range")
            val ifRange = ex.requestHeaders.getFirst("If-Range")
            requests.add("${range ?: "-"}|${ifRange ?: "-"}")
            ports.add(ex.remoteAddress.port)
            val currentEtag = if (etagChangesAfter in 0..index) "\"changed\"" else etag
            if (enforceLimit > 0 && now > enforceLimit) {
                rejected.incrementAndGet()
                ex.responseHeaders.add("Retry-After", "0")
                maxStreams?.let { ex.responseHeaders.add("X-Max-Streams", it.toString()) }
                ex.sendResponseHeaders(503, -1)
                return
            }
            if (index >= faultSkip && fail503.get() > 0 && fail503.getAndDecrement() > 0) {
                ex.responseHeaders.add("Retry-After", "0")
                ex.sendResponseHeaders(503, -1)
                return
            }
            currentEtag?.let { ex.responseHeaders.add("ETag", it) }
            maxStreams?.let { ex.responseHeaders.add("X-Max-Streams", it.toString()) }
            if (ranges) ex.responseHeaders.add("Accept-Ranges", "bytes")
            val content = data
            val ifRangeOk = ifRange == null || !honourIfRange || ifRange == currentEtag
            var start = 0
            var last = content.size - 1
            var partial = false
            if (ranges && range != null && ifRangeOk && !(ignoreRangeFrom in 0..index)) {
                val m = Regex("bytes=(\\d+)-(\\d*)").find(range)!!
                start = m.groupValues[1].toInt()
                if (m.groupValues[2].isNotEmpty()) last = minOf(last, m.groupValues[2].toInt())
                if (start >= content.size) {
                    ex.sendResponseHeaders(416, -1)
                    return
                }
                if (maxRangeBytes > 0) last = minOf(last, start + maxRangeBytes - 1)
                partial = true
            }
            val length = last - start + 1
            val total = length + if (!partial) extraBytes else 0
            if (partial) {
                ex.responseHeaders.add("Content-Range", "bytes $start-$last/${content.size}")
                ex.sendResponseHeaders(206, length.toLong())
            } else {
                ex.sendResponseHeaders(200, total.toLong())
            }
            val cut = index >= faultSkip && dropBudget.get() > 0 && dropBudget.getAndDecrement() > 0
            val out = ex.responseBody
            var sent = 0
            while (sent < total) {
                val n = minOf(64 * 1024, total - sent)
                if (sent < length) {
                    out.write(content, start + sent, minOf(n, length - sent))
                    if (n > length - sent) out.write(ByteArray(n - (length - sent)))
                } else {
                    out.write(ByteArray(n))
                }
                out.flush()
                sent += n
                if (cut && sent >= dropAfterBytes) {
                    ex.close()
                    return
                }
                if (chunkSleepMs > 0) Thread.sleep(chunkSleepMs)
            }
            out.close()
        } catch (_: Exception) {
        } finally {
            concurrent.decrementAndGet()
            ex.close()
        }
    }

    private fun probe(ex: HttpExchange) {
        try {
            if (unauthorized(ex)) return
            val mb = Regex("mb=(\\d+)").find(ex.requestURI.query ?: "")?.groupValues?.get(1)?.toInt() ?: 1
            maxStreams?.let { ex.responseHeaders.add("X-Max-Streams", it.toString()) }
            val total = mb.toLong() * 1024 * 1024
            ex.sendResponseHeaders(200, total)
            val block = ByteArray(256 * 1024).also { Random(1).nextBytes(it) }
            var sent = 0L
            val out = ex.responseBody
            while (sent < total) {
                val n = minOf(block.size.toLong(), total - sent).toInt()
                out.write(block, 0, n)
                sent += n
                probeBytes.addAndGet(n)
                Thread.sleep(1)
            }
            out.close()
        } catch (_: Exception) {
        } finally {
            ex.close()
        }
    }

    fun noProbe() {
        server.removeContext("/api/probe")
    }

    companion object {
        fun randomBytes(size: Int, seed: Long = 7): ByteArray = ByteArray(size).also { Random(seed).nextBytes(it) }

        fun sha(bytes: ByteArray): String =
            java.security.MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
    }
}
