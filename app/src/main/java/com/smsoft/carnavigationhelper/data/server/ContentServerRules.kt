package com.smsoft.carnavigationhelper.data.server

import java.io.FileNotFoundException
import java.io.IOException
import java.io.InputStream
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.net.URLDecoder
import java.security.MessageDigest

// The parts of ContentServer that need no Android classes, so plain JVM unit tests can check them
object ContentServerRules {
    val AUDIO_EXTS = setOf("mp3", "flac", "wav", "ogg", "m4a")

    // The car app's own sync writes "<name>.sync.part" next to the target, and Android may append the audio
    // extension to it ("01.mp3.sync.part.mp3"). Such a file is unfinished or orphaned and must never be served
    const val SYNC_TEMP_MARKER = ".sync.part"

    // Limits for the request line plus headers, read before the key is checked
    const val MAX_HEAD_BYTES = 8 * 1024
    const val MAX_HEADER_LINES = 32

    // A path such as "Album/CD 1/01.mp3" with safe parts only, an audio extension and not a sync temp file
    fun isServableName(name: String): Boolean {
        if (name.isBlank() || name.contains('\\')) return false
        val parts = name.split('/')
        if (parts.any { it.isEmpty() || it == "." || it == ".." || it.startsWith(".") }) return false
        val last = parts.last()
        if (last.contains(SYNC_TEMP_MARKER)) return false
        return last.substringAfterLast('.', "").lowercase() in AUDIO_EXTS
    }

    // An address of one of the phone's own network interfaces with its prefix length, for example
    // 2001:db8:1:2::5/64 on home Wi-Fi: other devices in that prefix share the link with the phone
    data class OnLinkPrefix(val address: InetAddress, val length: Int)

    // Shorter prefixes are not one link: a /0 or a provider-wide range must never open the server to the internet.
    // Mobile networks give each phone its own IPv6 /64, so a mobile data interface admits no other device
    private const val MIN_IPV4_PREFIX = 8
    private const val MIN_IPV6_PREFIX = 48

    // The server listens on every interface, so a phone on mobile data with inbound IPv6 would be reachable
    // from the internet. Only peers on a local network are served: private and link-local ranges, loopback,
    // IPv6 unique-local, 100.64.0.0/10 (carrier-grade NAT, also used by VPN meshes such as Tailscale), and any
    // address inside a prefix of one of the phone's own interfaces (onLink), so a home network where devices use
    // global IPv6 (or public IPv4) addresses still works
    fun isLocalPeer(address: InetAddress?, onLink: Collection<OnLinkPrefix> = emptyList()): Boolean {
        if (address == null) return false
        if (address.isLoopbackAddress || address.isLinkLocalAddress || address.isSiteLocalAddress) return true
        val bytes = address.address
        val local = when (address) {
            is Inet4Address -> isLocalIpv4(bytes)
            is Inet6Address -> when {
                (bytes[0].toInt() and 0xFE) == 0xFC -> true // fc00::/7 unique-local
                isIpv4Mapped(bytes) -> isLocalIpv4(bytes.copyOfRange(12, 16))
                else -> false
            }
            else -> false
        }
        return local || onLink.any { inPrefix(bytes, it) }
    }

    private fun inPrefix(peer: ByteArray, prefix: OnLinkPrefix): Boolean {
        // A dual-stack socket may report an IPv4 client in its IPv4-mapped IPv6 form
        val bytes = if (isIpv4Mapped(peer)) peer.copyOfRange(12, 16) else peer
        val own = prefix.address.address
        if (bytes.size != own.size) return false
        val min = if (own.size == 4) MIN_IPV4_PREFIX else MIN_IPV6_PREFIX
        if (prefix.length < min || prefix.length > own.size * 8) return false
        for (bit in 0 until prefix.length) {
            val mask = 0x80 ushr (bit % 8)
            if ((bytes[bit / 8].toInt() and mask) != (own[bit / 8].toInt() and mask)) return false
        }
        return true
    }

    private fun isLocalIpv4(b: ByteArray): Boolean {
        val a0 = b[0].toInt() and 0xFF
        val a1 = b[1].toInt() and 0xFF
        return a0 == 10 || a0 == 127 ||
            (a0 == 172 && a1 in 16..31) ||
            (a0 == 192 && a1 == 168) ||
            (a0 == 169 && a1 == 254) ||
            (a0 == 100 && a1 in 64..127)
    }

    private fun isIpv4Mapped(b: ByteArray): Boolean =
        b.size == 16 && (0 until 10).all { b[it].toInt() == 0 } &&
            (b[10].toInt() and 0xFF) == 0xFF && (b[11].toInt() and 0xFF) == 0xFF

    // "Bearer <key>", scheme case-insensitive. The header was read byte by byte as Latin-1, so its chars are the
    // raw bytes the client sent; they are compared with the key's UTF-8 bytes in constant time. Keys are
    // printable ASCII (AccessKeyRules), so both encodings agree for every key the app accepts
    fun isAuthorized(header: String?, key: String): Boolean {
        if (key.isBlank() || header == null) return false
        val trimmed = header.trim()
        val scheme = trimmed.substringBefore(' ')
        val token = trimmed.substringAfter(' ', "").trim()
        return scheme.equals("Bearer", ignoreCase = true) &&
            MessageDigest.isEqual(token.toByteArray(Charsets.ISO_8859_1), key.toByteArray(Charsets.UTF_8))
    }

    // Percent-decodes the requested name as UTF-8. "+" stays a plus, "/" and "%2F" both separate parts.
    // Throws IllegalArgumentException for a malformed escape such as "100%"
    fun decodeName(raw: String): String = URLDecoder.decode(raw.replace("+", "%2B"), "UTF-8")

    // range / ifRange: the raw header values (null when absent). closeRequested: "Connection: close". http10: the request
    // line said HTTP/1.0 (no keep-alive unless the client asks for it)
    class RequestHead(
        val method: String,
        val target: String,
        val authorization: String?,
        val range: String? = null,
        val ifRange: String? = null,
        val closeRequested: Boolean = false,
        val keepAliveRequested: Boolean = false,
        val http10: Boolean = false,
    )

    // The request line or the headers are longer than the limits above (answered with 431)
    class HeadTooLargeException : IOException("request head too large")

    // Reads the request line and the headers up to the blank line. Only Authorization is kept, so a client
    // cannot fill memory with header lines. checkDeadline runs before every byte and throws once the overall
    // time for the head is used up. Null when the client closed the connection without sending a request.
    // A malformed request line gives an empty method or target (answered with 400)
    fun readRequestHead(input: InputStream, checkDeadline: () -> Unit = {}): RequestHead? {
        var budget = MAX_HEAD_BYTES
        fun line(): String? {
            val buffer = StringBuilder()
            while (true) {
                checkDeadline()
                val b = input.read()
                if (b == -1) return if (buffer.isEmpty()) null else buffer.toString().trimEnd('\r')
                if (--budget < 0) throw HeadTooLargeException()
                if (b == '\n'.code) return buffer.toString().trimEnd('\r')
                // One char per byte (Latin-1): header bytes are kept as they came
                buffer.append(b.toChar())
            }
        }
        val requestLine = line() ?: return null
        var authorization: String? = null
        var range: String? = null
        var ifRange: String? = null
        var closeRequested = false
        var keepAliveRequested = false
        var lines = 0
        while (true) {
            val header = line() ?: break
            if (header.isEmpty()) break
            if (++lines > MAX_HEADER_LINES) throw HeadTooLargeException()
            val colon = header.indexOf(':')
            if (colon <= 0) continue
            val name = header.substring(0, colon).trim().lowercase()
            val value = header.substring(colon + 1).trim()
            when (name) {
                "authorization" -> authorization = value
                "range" -> range = value
                "if-range" -> ifRange = value
                "connection" -> {
                    val tokens = value.split(',').map { it.trim().lowercase() }
                    if ("close" in tokens) closeRequested = true
                    if ("keep-alive" in tokens) keepAliveRequested = true
                }
            }
        }
        val parts = requestLine.split(" ")
        val http10 = parts.getOrNull(2)?.trim().equals("HTTP/1.0", ignoreCase = true)
        return RequestHead(parts[0], parts.getOrElse(1) { "" }, authorization, range, ifRange, closeRequested, keepAliveRequested, http10)
    }

    // Interface names of mobile data on Android devices (Qualcomm rmnet, MediaTek ccmni, 464XLAT clat4,
    // older pdp/ppp). The server must not answer on them: carrier subscribers use private-looking addresses
    private val CELLULAR_PREFIXES = listOf("rmnet", "ccmni", "v4-rmnet", "clat4", "pdp", "ppp",
        // Samsung/Unisoc/Spreadtrum and other modems: seth_lte, sipa_eth, wwan
        "seth_lte", "sipa_eth", "wwan")

    fun isCellularInterface(name: String?): Boolean {
        if (name == null) return false
        val lower = name.lowercase()
        return CELLULAR_PREFIXES.any { lower.startsWith(it) }
    }

    // The list goes out newest first, then by name (SYNC_PROTOCOL, test C06), because cyp copies in list order
    fun <T> sortForListing(items: List<T>, mtimeMs: (T) -> Long, name: (T) -> String): List<T> =
        items.sortedWith(compareByDescending<T> { mtimeMs(it) }.thenBy { name(it) })

    // A file that vanished since the listing: some providers throw FileNotFoundException, tree URIs throw
    // IllegalArgumentException from the provider's child check. Both mean 404; anything else (a lost folder
    // grant is a SecurityException) stays 503
    fun isMissingDocument(e: Throwable): Boolean = e is FileNotFoundException || e is IllegalArgumentException

    // A null cursor for a subfolder means either "the folder is gone" or "the provider could not be reached".
    // The parent's fresh listing tells them apart: skip only when the parent no longer lists the folder.
    // Still listed means the provider failed, and a partial listing would look like deleted files
    fun shouldSkipSubfolder(parentListedIds: Set<String>, childId: String): Boolean =
        childId !in parentListedIds

    // ---- Range, validators, keep-alive, probe ----

    // The connection stays open for the next request unless the client asked to close it (HTTP/1.1) or did not ask to
    // keep it (HTTP/1.0)
    fun keepAlive(head: RequestHead): Boolean =
        !head.closeRequested && (!head.http10 || head.keepAliveRequested)

    // A strong validator that changes with the file: size and modification time
    fun etag(size: Long, mtimeMs: Long): String = "\"%x-%x\"".format(size, mtimeMs)

    // RFC 9110 If-Range: absent = the range applies; a strong ETag must match exactly (a weak one never does); a date
    // must equal the file's Last-Modified (formatted by httpDate)
    fun ifRangeMatches(ifRange: String?, etag: String, mtimeMs: Long): Boolean {
        if (ifRange == null) return true
        val value = ifRange.trim()
        if (value.startsWith("W/")) return false
        if (value.startsWith("\"")) return value == etag
        return mtimeMs > 0 && value == httpDate(mtimeMs)
    }

    fun httpDate(epochMs: Long): String =
        java.time.format.DateTimeFormatter.RFC_1123_DATE_TIME.format(
            java.time.Instant.ofEpochMilli(epochMs / 1000 * 1000).atZone(java.time.ZoneOffset.UTC)
        )

    // What to answer to a Range header for a file of the given size
    sealed interface RangePlan {
        // No (usable) range: the whole file with 200
        data object Whole : RangePlan

        // 206 with these bytes (inclusive)
        data class Partial(val start: Long, val last: Long) : RangePlan {
            val length: Long get() = last - start + 1
        }

        // 416
        data object NotSatisfiable : RangePlan
    }

    // A single "bytes=a-b", "bytes=a-" or "bytes=-n" range. A header that is not a single byte range (units other than
    // bytes, several ranges, garbage) is ignored (200 with the whole file, which RFC 9110 allows). A range that starts
    // behind the end of the file is 416. If-Range that does not match also gives the whole file
    fun planRange(range: String?, ifRange: String?, size: Long, etag: String, mtimeMs: Long): RangePlan {
        if (range == null || size <= 0) return RangePlan.Whole
        if (!ifRangeMatches(ifRange, etag, mtimeMs)) return RangePlan.Whole
        val spec = range.trim()
        if (!spec.startsWith("bytes=", ignoreCase = true)) return RangePlan.Whole
        val value = spec.substring(6).trim()
        if (',' in value) return RangePlan.Whole
        val dash = value.indexOf('-')
        if (dash < 0) return RangePlan.Whole
        val first = value.substring(0, dash).trim()
        val last = value.substring(dash + 1).trim()
        if (first.isEmpty()) {
            val suffix = last.toLongOrNull() ?: return RangePlan.Whole
            if (suffix <= 0) return RangePlan.NotSatisfiable
            return RangePlan.Partial((size - suffix).coerceAtLeast(0), size - 1)
        }
        val start = first.toLongOrNull() ?: return RangePlan.Whole
        if (start < 0) return RangePlan.Whole
        val end = if (last.isEmpty()) Long.MAX_VALUE else (last.toLongOrNull() ?: return RangePlan.Whole)
        if (end < start) return RangePlan.Whole
        if (start >= size) return RangePlan.NotSatisfiable
        return RangePlan.Partial(start, minOf(end, size - 1))
    }

    // Streams a client may open at once; sent as X-Max-Streams, and the number of worker threads
    const val MAX_STREAMS = 8

    // Seconds a kept-alive connection may wait for the next request
    const val KEEP_ALIVE_IDLE_SECONDS = 15

    // The same while other connections wait for a worker thread: an idle connection gives its thread back sooner
    const val CONTENDED_IDLE_SECONDS = 2

    // Seconds a client is told to wait after a 503 "busy"
    const val BUSY_RETRY_AFTER_SECONDS = 2

    // A write that makes no progress this long (the peer went away without a reset) is cut: the socket timeout covers reads only
    const val WRITE_STALL_MS = 30_000L

    // Streams advertised and allowed now: one while the box navigates or drives (the radio, the storage and the CPU belong to
    // the route), else MAX_STREAMS
    fun streamLimit(restricted: Boolean): Int = if (restricted) 1 else MAX_STREAMS

    // An idle kept-alive connection is closed after this long of waiting; sooner when others wait for a thread
    fun idleExpired(waitedMs: Long, othersWaiting: Boolean): Boolean =
        waitedMs >= (if (othersWaiting) CONTENDED_IDLE_SECONDS else KEEP_ALIVE_IDLE_SECONDS) * 1000L

    // The whole answer for a connection that finds no free worker thread (or no free stream): written on the accept thread
    fun busyAnswer(limit: Int): ByteArray =
        ("HTTP/1.1 503 Service Unavailable\r\nContent-Type: text/plain; charset=utf-8\r\nCache-Control: no-store\r\n" +
            "Connection: close\r\nRetry-After: $BUSY_RETRY_AFTER_SECONDS\r\nX-Max-Streams: $limit\r\nContent-Length: 0\r\n\r\n")
            .toByteArray(Charsets.US_ASCII)

    fun writeStalled(startedMs: Long, nowMs: Long, limitMs: Long = WRITE_STALL_MS): Boolean = nowMs - startedMs >= limitMs

    // The modification time that goes into the ETag and Last-Modified: the opened file's own (fstat, seconds) when known,
    // else the listing's, which can be up to ten minutes old
    fun fileMtimeMs(fstatSeconds: Long?, listedMs: Long): Long =
        if (fstatSeconds != null && fstatSeconds > 0) fstatSeconds * 1000 else listedMs

    // Streams (file and probe requests) in progress, against the limit of the moment
    class StreamLimiter {
        private var active = 0

        @Synchronized fun tryEnter(limit: Int): Boolean {
            if (active >= limit) return false
            active++
            return true
        }

        @Synchronized fun leave() {
            if (active > 0) active--
        }

        @get:Synchronized val inUse: Int get() = active
    }

    // /api/probe?mb=N: N MiB (default 32, at most 256) of random bytes from memory
    const val PROBE_DEFAULT_MB = 32L
    const val PROBE_MAX_MB = 256L

    // The number of bytes the probe request asks for, or null for a target that is not the probe
    fun probeBytes(target: String): Long? {
        val path = target.substringBefore('?')
        if (path != "/api/probe") return null
        val query = target.substringAfter('?', "")
        val mb = query.split('&').firstNotNullOfOrNull { part ->
            val kv = part.split('=', limit = 2)
            if (kv.size == 2 && kv[0] == "mb") kv[1].toLongOrNull() else null
        } ?: PROBE_DEFAULT_MB
        return mb.coerceIn(1, PROBE_MAX_MB) * 1024 * 1024
    }

    // The cached listing of the folder: what a file request does with it. The walk of the tree costs one provider query
    // per folder, so it must not block requests that the old listing can answer
    enum class ListingAction {
        // Answer from the cache
        SERVE,

        // Answer from the cache and rebuild it in the background
        SERVE_AND_REBUILD,

        // Walk now and wait for it (no cache, a cache too old to trust, or a name the cache does not know)
        REBUILD_WAIT,
    }

    // ageMs: age of the cache (null = none); known: the requested name is in it
    fun listingAction(ageMs: Long?, known: Boolean, ttlMs: Long, maxStaleMs: Long, missRebuildMs: Long): ListingAction = when {
        ageMs == null -> ListingAction.REBUILD_WAIT
        ageMs > maxStaleMs -> ListingAction.REBUILD_WAIT
        !known -> if (ageMs >= missRebuildMs) ListingAction.REBUILD_WAIT else ListingAction.SERVE
        ageMs > ttlMs -> ListingAction.SERVE_AND_REBUILD
        else -> ListingAction.SERVE
    }

    // Counts requests in progress so the wake lock is held only while one runs. begin() is true for the
    // first request, end() is true when the last one finished (and never goes below zero)
    class RequestCounter {
        private var count = 0

        @Synchronized fun begin(): Boolean = ++count == 1

        @Synchronized fun end(): Boolean {
            if (count == 0) return false
            return --count == 0
        }
    }
}
