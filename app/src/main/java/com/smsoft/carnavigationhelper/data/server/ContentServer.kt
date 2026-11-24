package com.smsoft.carnavigationhelper.data.server

import android.content.Context
import android.net.Uri
import android.net.wifi.WifiManager
import android.os.Build
import android.os.ParcelFileDescriptor
import android.os.PowerManager
import android.os.SystemClock
import android.provider.DocumentsContract
import android.util.Log
import com.smsoft.carnavigationhelper.data.server.ContentServerRules.HeadTooLargeException
import com.smsoft.carnavigationhelper.data.transfer.AndroidTransferSignals
import com.smsoft.carnavigationhelper.data.transfer.TransferLocks
import com.smsoft.carnavigationhelper.data.transfer.TransferLog
import com.smsoft.carnavigationhelper.data.transfer.TransferThreads
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.FileNotFoundException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.net.SocketTimeoutException
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.ThreadFactory
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

// Second sync: serves every audio file of the music folder (synced and the user's own) to another system.
// Same API as the add-on: GET /api/v1/files (JSON list) and GET /api/v1/files/<name>.
// Plain HTTP/1.1 on the local network with keep-alive (several requests per connection, an idle connection is closed
// after 15 s), single byte ranges (206, If-Range with a strong ETag) so a client can resume or fetch big files in
// parallel, up to 8 streams (X-Max-Streams), and GET /api/probe?mb=N for the client's bandwidth measurement.
// Every request needs "Authorization: Bearer <key>".
// It shares the process with the player, so nothing that goes wrong in a connection may escape its thread:
// Android kills the whole app on an uncaught exception.
class ContentServer(
    private val context: Context,
    private val folder: Uri,
    private val port: Int,
    private val key: String,
) {
    @Volatile private var server: ServerSocket? = null
    @Volatile private var pool: ThreadPoolExecutor? = null
    @Volatile private var running = false
    private val signals by lazy { AndroidTransferSignals(context) }
    private val streams = ContentServerRules.StreamLimiter()
    // Exchanges that may be writing, watched for a write that never ends
    private val exchanges = ConcurrentHashMap.newKeySet<Exchange>()
    // Open connections, closed on stop so a long transfer does not outlive the server
    private val clients = ConcurrentHashMap.newKeySet<Socket>()

    fun start() {
        val socket = ServerSocket()
        try {
            socket.reuseAddress = true
            socket.bind(InetSocketAddress(port))
        } catch (e: Exception) {
            // Port in use: the socket already owns a file descriptor, so it is closed now, not left to GC
            runCatching { socket.close() }
            throw e
        }
        TransferLog.install(context.getExternalFilesDir(null) ?: context.filesDir)
        // Bounded: the client may keep up to MAX_STREAMS connections busy (one thread each). A flood of connections is
        // refused instead of creating a thread each until thread creation fails
        val executor = ThreadPoolExecutor(
            MAX_THREADS, MAX_THREADS, 30, TimeUnit.SECONDS,
            ArrayBlockingQueue(MAX_QUEUED), ServerThreadFactory(),
        ).apply { allowCoreThreadTimeOut(true) }
        server = socket
        pool = executor
        running = true
        ServerThreadFactory().newThread { acceptLoop(socket, executor) }.apply { name = "content-server" }.start()
        ServerThreadFactory().newThread { watchWrites() }.apply { name = "content-server-watch" }.start()
    }

    // A blocked write to a peer that disappeared has no timeout of its own (soTimeout covers reads only): it would hold one of
    // the eight threads until TCP gives up, minutes later. A write without progress for WRITE_STALL_MS is cut here
    private fun watchWrites() {
        while (running) {
            try {
                Thread.sleep(WRITE_WATCH_MS)
            } catch (_: InterruptedException) {
                return
            }
            val now = SystemClock.elapsedRealtime()
            for (exchange in exchanges) {
                val started = exchange.writeStartedMs
                if (started != 0L && ContentServerRules.writeStalled(started, now)) {
                    logOnce(IOException("write stalled"))
                    runCatching { exchange.socket.close() }
                }
            }
        }
    }

    private fun restricted(): Boolean = runCatching { signals.current().restricted }.getOrDefault(false)

    fun stop() {
        running = false
        runCatching { server?.close() }
        pool?.shutdownNow()
        refresher?.shutdownNow()
        refresher = null
        // Every accepted socket is in this set (also those of queued tasks that never started)
        clients.forEach { runCatching { it.close() } }
        clients.clear()
        releaseLocks()
        server = null
        pool = null
    }

    // The socket and the pool are passed in, so a stop() racing this loop can not hand it a stale or null pool
    private fun acceptLoop(socket: ServerSocket, executor: ThreadPoolExecutor) {
        while (running) {
            val client = try {
                socket.accept()
            } catch (_: IOException) {
                if (!running) break
                continue
            }
            if (!isAllowedPeer(client.inetAddress) || isOnCellular(client)) {
                runCatching { client.close() }
                continue
            }
            // Bulk traffic goes out in the Wi-Fi background class (DSCP CS1), so the sync yields airtime to interactive
            // traffic (calls, Android Auto). A socket that refuses the option is served as it is
            runCatching { client.trafficClass = TRAFFIC_CLASS_CS1 }
            // Tracked from accept, not from the start of handle(), so stop() also closes queued clients
            clients.add(client)
            if (!running) {
                clients.remove(client)
                runCatching { client.close() }
                break
            }
            try {
                executor.execute { handle(client) }
            } catch (e: RuntimeException) {
                // RejectedExecutionException: all threads busy and the queue full, or the server is stopping. The client
                // gets a 503 with Retry-After (a few bytes, written on this thread) instead of a bare reset
                logOnce(e)
                clients.remove(client)
                runCatching {
                    client.getOutputStream().apply {
                        write(ContentServerRules.busyAnswer(ContentServerRules.streamLimit(restricted())))
                        flush()
                    }
                }
                runCatching { client.close() }
            }
        }
    }

    // Private ranges are checked first; the phone's own interface prefixes are read only for other peers (for
    // example a LAN client with a global IPv6 address), so a normal request costs no interface enumeration.
    // A refused address is logged once, so "cyp can not connect" can be traced in logcat
    private fun isAllowedPeer(address: InetAddress?): Boolean {
        if (ContentServerRules.isLocalPeer(address)) return true
        if (ContentServerRules.isLocalPeer(address, onLinkPrefixes())) return true
        val text = address?.hostAddress ?: "unknown"
        if (refusedPeers.size < MAX_LOGGED_PEERS && refusedPeers.add(text)) {
            Log.w(TAG, "Refused connection from $text: not on a local network of this phone")
        }
        return false
    }

    // Addresses and prefix lengths of the phone's interfaces that are up. Empty if they can not be read, which
    // only refuses the peers the private-range check did not already admit
    private fun onLinkPrefixes(): List<ContentServerRules.OnLinkPrefix> =
        runCatching {
            NetworkInterface.getNetworkInterfaces()?.toList().orEmpty()
                .filter { it.isUp && !it.isLoopback }
                .flatMap { it.interfaceAddresses }
                .mapNotNull { ia ->
                    ia.address?.let { ContentServerRules.OnLinkPrefix(it, ia.networkPrefixLength.toInt()) }
                }
        }.getOrDefault(emptyList())

    // The range check can not tell mobile data from Wi-Fi: carrier subscribers have private-looking addresses
    // too. The interface that owns the local end of the connection decides. Logged once per peer address
    private fun isOnCellular(client: Socket): Boolean {
        val name = runCatching { NetworkInterface.getByInetAddress(client.localAddress)?.name }.getOrNull()
        if (!ContentServerRules.isCellularInterface(name)) return false
        val text = client.inetAddress?.hostAddress ?: "unknown"
        if (refusedPeers.size < MAX_LOGGED_PEERS && refusedPeers.add("cell:$text")) {
            Log.w(TAG, "Refused connection from $text: arrived on mobile data ($name)")
        }
        return true
    }

    // Held while at least one request runs: a foreground service alone does not keep the CPU or Wi-Fi awake
    // with the screen off, and a long folder walk could stall. The timeout is a safety net if release is missed
    private val requests = ContentServerRules.RequestCounter()
    private val lockGuard = Any()
    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null

    @Suppress("DEPRECATION")
    private fun acquireLocks() {
        synchronized(lockGuard) {
            if (!running) return
            // Without the WAKE_LOCK permission this throws SecurityException: serve without the locks
            runCatching {
                val power = context.getSystemService(Context.POWER_SERVICE) as PowerManager
                val lock = wakeLock ?: power.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "$TAG:request")
                    .apply { setReferenceCounted(false) }.also { wakeLock = it }
                lock.acquire(LOCK_TIMEOUT_MS)
            }.onFailure { logOnce(it) }
            runCatching {
                val wifi = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
                // Not FULL_LOW_LATENCY where HIGH_PERF still works: LOW_LATENCY only works while the screen is on and
                // the app is in front, and this lock is needed exactly when the screen is off
                val mode = TransferLocks.wifiMode(Build.VERSION.SDK_INT)
                val lock = wifiLock ?: wifi.createWifiLock(mode, "$TAG:request")
                    .apply { setReferenceCounted(false) }.also { wifiLock = it }
                if (!lock.isHeld) lock.acquire()
            }.onFailure { logOnce(it) }
        }
    }

    private fun releaseLocks() {
        synchronized(lockGuard) {
            runCatching { wakeLock?.takeIf { it.isHeld }?.release() }
            runCatching { wifiLock?.takeIf { it.isHeld }?.release() }
        }
    }

    private val refusedPeers = ConcurrentHashMap.newKeySet<String>()

    // Carries the "head already sent" state of one connection: after the 200 head the only safe answer to an
    // error is to drop the connection, which the client sees as a short body
    private class Exchange(val socket: Socket, val out: OutputStream) {
        var headSent = false

        // When the write in progress began (elapsedRealtime), 0 = no write now; read by the write watchdog
        @Volatile
        var writeStartedMs = 0L

        fun <T> writing(block: () -> T): T {
            writeStartedMs = SystemClock.elapsedRealtime()
            try {
                return block()
            } finally {
                writeStartedMs = 0L
            }
        }

        // The connection may serve another request after this answer (the client allows it and the answer is clean)
        var keepAlive = false
    }

    private fun handle(client: Socket) {
        clients.add(client)
        var watched: Exchange? = null
        try {
            client.use { socket ->
                val exchange = Exchange(socket, socket.getOutputStream())
                watched = exchange
                exchanges.add(exchange)
                try {
                    serve(socket, exchange)
                } catch (_: SocketTimeoutException) {
                    // Idle or too slow client (port scanner, browser preconnect): just close
                } catch (_: SocketException) {
                    // The client went away (cyp's Stop, its timeout, Wi-Fi lost): nothing to answer
                } catch (_: HeadTooLargeException) {
                    answerError(exchange, 431, "Request Header Fields Too Large")
                } catch (e: Exception) {
                    if (ContentServerRules.isMissingDocument(e)) {
                        // Removed by the car app's own sync since the listing, or not openable. The cached
                        // listing is stale, so the next file request walks again
                        logOnce(e)
                        cachedListing = null
                        answerError(exchange, 404, "Not Found")
                        return@use
                    }
                    // SecurityException when the folder grant is gone, a failed provider query, a read error
                    logOnce(e)
                    answerError(exchange, 503, "Service Unavailable")
                }
            }
        } catch (e: Exception) {
            logOnce(e)
        } finally {
            clients.remove(client)
            watched?.let { exchanges.remove(it) }
        }
    }

    private fun serve(socket: Socket, exchange: Exchange) {
        val input = BufferedInputStream(socket.getInputStream())
        var first = true
        while (running) {
            exchange.headSent = false
            exchange.keepAlive = false
            // A later request on the connection may wait the keep-alive time for its first byte, but only 2 s while other
            // connections wait for a thread; an idle client is just closed
            if (!first && !awaitNextRequest(socket, input)) return
            socket.soTimeout = HEAD_DEADLINE_MS.toInt()
            val deadline = SystemClock.elapsedRealtime() + HEAD_DEADLINE_MS
            // soTimeout limits one read only, so a client trickling a byte every few seconds is also cut off by
            // an overall deadline for the whole head, checked before every byte (at most one more soTimeout late)
            val head = ContentServerRules.readRequestHead(input) {
                if (SystemClock.elapsedRealtime() > deadline) throw SocketTimeoutException("request head too slow")
            } ?: return
            socket.soTimeout = HEAD_DEADLINE_MS.toInt()
            first = false
            exchange.keepAlive = ContentServerRules.keepAlive(head)
            // The wake and Wi-Fi locks are held while a request is answered, not while a connection idles. Counter and lock
            // calls are one step under lockGuard: otherwise a request that begins while the last one ends could see its
            // acquire run before the other's release and leave the locks released
            synchronized(lockGuard) { if (requests.begin()) acquireLocks() }
            try {
                handleRequest(head, exchange)
                exchange.writing { exchange.out.flush() }
            } finally {
                synchronized(lockGuard) { if (requests.end()) releaseLocks() }
            }
            if (!exchange.keepAlive) return
        }
    }

    // Waits for the first byte of the next request on a kept-alive connection. The byte stays in the stream. False when the
    // client closed the connection or the idle time is over
    private fun awaitNextRequest(socket: Socket, input: BufferedInputStream): Boolean {
        var waited = 0L
        while (running) {
            socket.soTimeout = IDLE_POLL_MS.toInt()
            try {
                input.mark(1)
                if (input.read() < 0) return false
                input.reset()
                return true
            } catch (_: SocketTimeoutException) {
                waited += IDLE_POLL_MS
                if (ContentServerRules.idleExpired(waited, pool?.queue?.isNotEmpty() == true)) return false
            }
        }
        return false
    }

    private fun handleRequest(head: ContentServerRules.RequestHead, exchange: Exchange) {
        if (head.target.isEmpty()) {
            respond(exchange, 400, "Bad Request")
            return
        }
        if (head.method != "GET") {
            respond(exchange, 405, "Method Not Allowed")
            return
        }
        if (!ContentServerRules.isAuthorized(head.authorization, key)) {
            respond(exchange, 401, "Unauthorized", extra = "WWW-Authenticate: Bearer\r\n")
            return
        }
        val path = head.target.substringBefore('?')
        val probe = ContentServerRules.probeBytes(head.target)
        when {
            probe != null -> streamed(exchange) { sendProbe(exchange, probe) }
            path == "/api/v1/files" -> sendList(exchange)
            path.startsWith("/api/v1/files/") -> {
                val name = try {
                    ContentServerRules.decodeName(path.removePrefix("/api/v1/files/"))
                } catch (_: IllegalArgumentException) {
                    // A malformed escape such as "100%"
                    respond(exchange, 400, "Bad Request")
                    return
                }
                streamed(exchange) { sendFile(exchange, head, name) }
            }
            else -> respond(exchange, 404, "Not Found")
        }
    }

    // A file or probe stream. While the box navigates only one runs at a time (X-Max-Streams says 1): the others are told to
    // come back later (503, Retry-After), as the add-on does above its budget
    private fun streamed(exchange: Exchange, block: () -> Unit) {
        val limit = ContentServerRules.streamLimit(restricted())
        if (!streams.tryEnter(limit)) {
            respond(exchange, 503, "Service Unavailable", extra = "Retry-After: ${ContentServerRules.BUSY_RETRY_AFTER_SECONDS}\r\n")
            return
        }
        try {
            block()
        } finally {
            streams.leave()
        }
    }

    private class Entry(val name: String, val uri: Uri, val size: Long, val mtimeMs: Long)

    private class Listing(val entries: List<Entry>, val builtAtMs: Long) {
        val byName: Map<String, Entry> = entries.associateBy { it.name }
    }

    // Walking the tree costs one provider query per folder, so the listing is shared by list and file requests. A file
    // request is answered from the cache while a walk runs (and a stale cache is rebuilt in the background), so the walk
    // never holds up the transfers; only a name the cache does not know waits for a new walk (at most every few seconds)
    private val rebuildLock = Any()

    @Volatile private var cachedListing: Listing? = null
    private val refreshing = AtomicBoolean(false)
    @Volatile private var refresher: ExecutorService? = null

    // Walks unless a walk that began after requestedAt is there already. One walk at a time; the callers of a walk that is
    // running wait for its result and do not start another
    private fun walk(requestedAt: Long): Listing = synchronized(rebuildLock) {
        cachedListing?.takeIf { it.builtAtMs >= requestedAt }?.let { return it }
        val started = SystemClock.elapsedRealtime()
        val entries = listFiles()
        TransferLog.log("server", "listing walk entries=${entries.size} ms=${SystemClock.elapsedRealtime() - started}")
        Listing(entries, started).also { cachedListing = it }
    }

    // A list request always walks, so the client gets the current state
    private fun freshListing(): Listing = walk(SystemClock.elapsedRealtime())

    private fun rebuildInBackground() {
        if (!refreshing.compareAndSet(false, true)) return
        val executor = refresher ?: synchronized(this) {
            refresher ?: Executors.newSingleThreadExecutor(ServerThreadFactory()).also { refresher = it }
        }
        try {
            executor.execute {
                try {
                    walk(SystemClock.elapsedRealtime())
                } catch (e: Exception) {
                    // The old listing stays; a request that needs a newer one walks itself and reports the failure
                    logOnce(e)
                } finally {
                    refreshing.set(false)
                }
            }
        } catch (_: RuntimeException) {
            refreshing.set(false)
        }
    }

    private fun lookup(name: String): Entry? {
        val now = SystemClock.elapsedRealtime()
        val cached = cachedListing
        val entry = cached?.byName?.get(name)
        return when (
            ContentServerRules.listingAction(
                cached?.let { now - it.builtAtMs }, entry != null, LISTING_TTL_MS, LISTING_MAX_STALE_MS, MISS_REBUILD_MS,
            )
        ) {
            ContentServerRules.ListingAction.SERVE -> entry
            ContentServerRules.ListingAction.SERVE_AND_REBUILD -> {
                rebuildInBackground()
                entry
            }
            ContentServerRules.ListingAction.REBUILD_WAIT -> walk(now).byName[name]
        }
    }

    // Audio files in the music folder and its subfolders, with their path relative to the folder.
    // A folder that can not be listed fails the whole walk: a partial list would look like deleted files
    private fun listFiles(): List<Entry> {
        val entries = mutableListOf<Entry>()
        // Folder id, path prefix, and the parent's id (the root has none)
        val pending = ArrayDeque<Triple<String, String, String>>()
        pending.add(Triple(DocumentsContract.getTreeDocumentId(folder), "", ""))
        val projection = arrayOf(
            DocumentsContract.Document.COLUMN_DOCUMENT_ID,
            DocumentsContract.Document.COLUMN_DISPLAY_NAME,
            DocumentsContract.Document.COLUMN_SIZE,
            DocumentsContract.Document.COLUMN_LAST_MODIFIED,
            DocumentsContract.Document.COLUMN_MIME_TYPE,
        )
        while (pending.isNotEmpty()) {
            val (docId, prefix, parentId) = pending.removeFirst()
            val children = DocumentsContract.buildChildDocumentsUriUsingTree(folder, docId)
            // Set when the query threw a missing-document exception: handled below like a null cursor
            var missing: Exception? = null
            val cursor = (try {
                context.contentResolver.query(children, projection, null, null, null)
            } catch (e: Exception) {
                // Any other failure such as a lost grant still fails the walk as it is. A missing document may
                // be a provider hiccup rather than a removed folder, so it gets the parent re-list check below
                if (!ContentServerRules.isMissingDocument(e)) throw e
                missing = e
                null
            })
            if (cursor == null) {
                // DocumentsProvider.query returns null for a subfolder that no longer exists, so that is
                // skipped like a removed folder. A null for the root means a lost grant or an unmounted
                // volume, which must fail instead of looking like empty folders
                // A null also comes back when the provider died or restarted mid-walk, so the parent is
                // listed again: only a folder the parent no longer shows is really gone
                if (prefix.isNotEmpty()) {
                    val listed = listedChildIds(parentId, projection)
                    if (ContentServerRules.shouldSkipSubfolder(listed, docId)) {
                        logOnce(IOException("Subfolder $prefix is gone, skipped"))
                        continue
                    }
                    throw IOException("Provider failed while listing subfolder $prefix", missing)
                }
                // A missing root is wrapped too: the handler would answer a bare missing-document exception with
                // a final 404, and cyp must get a 503 and retry
                throw IOException("Could not list the music folder", missing)
            }
            cursor.use {
                while (cursor.moveToNext()) {
                    val childId = cursor.getString(0)
                    val name = cursor.getString(1) ?: continue
                    if (name.startsWith(".")) continue
                    val rel = prefix + name
                    if (cursor.getString(4) == DocumentsContract.Document.MIME_TYPE_DIR) {
                        pending.add(Triple(childId, "$rel/", docId))
                        continue
                    }
                    if (!ContentServerRules.isServableName(rel)) continue
                    // An empty file has nothing to copy, and clients read size 0 as "unknown, accept any
                    // length", so it is left out. A provider without sizes (null) still lists the file as 0
                    val size = if (cursor.isNull(2)) 0L else cursor.getLong(2)
                    if (!cursor.isNull(2) && size <= 0) continue
                    entries.add(
                        Entry(
                            name = rel,
                            uri = DocumentsContract.buildDocumentUriUsingTree(folder, childId),
                            size = size,
                            mtimeMs = if (cursor.isNull(3)) 0L else cursor.getLong(3),
                        )
                    )
                }
            }
        }
        return ContentServerRules.sortForListing(entries, { it.mtimeMs }, { it.name })
    }

    // Document ids the parent lists right now. An unreachable provider (null cursor or any error) fails the
    // request, so cyp gets a 503 and retries instead of a partial list
    private fun listedChildIds(parentId: String, projection: Array<String>): Set<String> {
        val uri = DocumentsContract.buildChildDocumentsUriUsingTree(folder, parentId)
        val cursor = try {
            context.contentResolver.query(uri, projection, null, null, null)
        } catch (e: Exception) {
            // A missing parent is not proof that the subfolder is gone: the same provider hiccup that failed the
            // child query can fail this re-list (also for the root), and an empty set would skip the subfolder and
            // make cyp treat its files as deleted. So every failure becomes an IOException (503) and cyp retries;
            // if the parent was really removed, the retry walk no longer reaches this folder through its grandparent.
            // It must also never escape as a missing document, which the handler would answer with a final 404
            throw IOException("Could not re-list the parent folder: ${e.message}", e)
        } ?: throw IOException("Could not re-list the parent folder")
        val ids = HashSet<String>()
        cursor.use { while (it.moveToNext()) it.getString(0)?.let(ids::add) }
        return ids
    }

    private fun sendList(exchange: Exchange) {
        val array = JSONArray()
        for (entry in freshListing().entries) {
            array.put(
                JSONObject()
                    .put("name", entry.name)
                    .put("size", entry.size)
                    .put("mtime", entry.mtimeMs / 1000)
            )
        }
        respond(exchange, 200, "OK", array.toString().toByteArray(Charsets.UTF_8), "application/json; charset=utf-8")
    }

    private fun sendFile(exchange: Exchange, head: ContentServerRules.RequestHead, name: String) {
        val t0 = SystemClock.elapsedRealtime()
        val entry = lookup(name)
        if (entry == null) {
            respond(exchange, 404, "Not Found")
            return
        }
        val lookedUp = SystemClock.elapsedRealtime()
        // Opened before the head is written, so a vanished file still gets a clean 404 (FileNotFoundException).
        // The length comes from the opened file, like fstat, and is always sent when known: clients compare the
        // bytes they got with it, so a transfer cut short can never pass as complete
        val descriptor = context.contentResolver.openFileDescriptor(entry.uri, "r")
            ?: throw FileNotFoundException(name)
        ParcelFileDescriptor.AutoCloseInputStream(descriptor).use { stream ->
            val length = descriptor.statSize.takeIf { it >= 0 } ?: entry.size.takeIf { it > 0 }
            if (length == 0L) {
                // Emptied since the listing: not servable (see listFiles)
                respond(exchange, 404, "Not Found")
                return
            }
            if (length == null) {
                // No length: no ranges, no keep-alive
                writeHead(exchange, 200, "OK", "application/octet-stream", null)
                stream.copyTo(exchange.out, BUFFER_SIZE)
                exchange.out.flush()
                return
            }
            // The modification time of the opened file, not the listing's (up to ten minutes old): a file rewritten at the same
            // size since the listing must not keep its ETag
            val mtimeMs = ContentServerRules.fileMtimeMs(
                runCatching { android.system.Os.fstat(descriptor.fileDescriptor).st_mtime }.getOrNull(), entry.mtimeMs,
            )
            val etag = ContentServerRules.etag(length, mtimeMs)
            var validators = "ETag: $etag\r\nAccept-Ranges: bytes\r\n"
            if (mtimeMs > 0) validators += "Last-Modified: ${ContentServerRules.httpDate(mtimeMs)}\r\n"
            val sent: Long
            when (val plan = ContentServerRules.planRange(head.range, head.ifRange, length, etag, mtimeMs)) {
                ContentServerRules.RangePlan.NotSatisfiable -> {
                    respond(exchange, 416, "Range Not Satisfiable", extra = validators + "Content-Range: bytes */$length\r\n")
                    return
                }
                ContentServerRules.RangePlan.Whole -> {
                    writeHead(exchange, 200, "OK", "application/octet-stream", length, validators)
                    copyExactly(exchange, stream, length)
                    sent = length
                }
                is ContentServerRules.RangePlan.Partial -> {
                    seek(stream, plan.start)
                    writeHead(
                        exchange, 206, "Partial Content", "application/octet-stream", plan.length,
                        validators + "Content-Range: bytes ${plan.start}-${plan.last}/$length\r\n",
                    )
                    copyExactly(exchange, stream, plan.length)
                    sent = plan.length
                }
            }
            exchange.writing { exchange.out.flush() }
            val done = SystemClock.elapsedRealtime()
            val ms = (done - lookedUp).coerceAtLeast(1)
            TransferLog.log(
                "server",
                "file $name bytes=$sent range=${head.range ?: "-"} lookup_ms=${lookedUp - t0} send_ms=$ms " +
                    "mbps=${"%.2f".format(sent / 1048576.0 / (ms / 1000.0))}",
            )
        }
    }

    // Positions the file for a range: a seekable descriptor jumps, any other is read and discarded
    private fun seek(stream: java.io.FileInputStream, position: Long) {
        try {
            stream.channel.position(position)
            return
        } catch (_: IOException) {
        }
        var left = position
        val skipBuffer = ByteArray(64 * 1024)
        while (left > 0) {
            val n = stream.read(skipBuffer, 0, minOf(skipBuffer.size.toLong(), left).toInt())
            if (n < 0) throw IOException("File shrank while seeking")
            left -= n
        }
    }

    // The client's bandwidth measurement: random bytes from memory (nothing is read from the storage), so what it measures
    // is the link and this device's network path
    private fun sendProbe(exchange: Exchange, bytes: Long) {
        writeHead(exchange, 200, "OK", "application/octet-stream", bytes)
        val block = probeBlock
        var left = bytes
        var at = 0
        while (left > 0) {
            val n = minOf(PROBE_SLICE.toLong(), left, (block.size - at).toLong()).toInt()
            exchange.writing { exchange.out.write(block, at, n) }
            left -= n
            at = (at + n) % block.size
        }
        exchange.writing { exchange.out.flush() }
    }

    // 4 MiB of random bytes, made on the first probe: incompressible, so nothing on the way can shrink them
    private val probeBlock: ByteArray by lazy { ByteArray(PROBE_BLOCK).also { java.util.Random().nextBytes(it) } }

    // Sends exactly length bytes. A file that shrank while it was sent ends in an exception, which drops the
    // connection, so the client sees a short body and never a clean end; a file that grew is cut at length
    private fun copyExactly(exchange: Exchange, input: InputStream, length: Long) {
        val buffer = ByteArray(BUFFER_SIZE)
        var left = length
        while (left > 0) {
            val read = input.read(buffer, 0, minOf(buffer.size.toLong(), left).toInt())
            if (read < 0) throw IOException("File shrank while it was sent")
            exchange.writing { exchange.out.write(buffer, 0, read) }
            left -= read
        }
    }

    // Error answer from the catch blocks: only possible while nothing was sent yet, and it may fail itself
    // when the client is already gone
    private fun answerError(exchange: Exchange, code: Int, reason: String) {
        if (exchange.headSent) return
        runCatching { respond(exchange, code, reason) }
    }

    private fun respond(
        exchange: Exchange,
        code: Int,
        reason: String,
        body: ByteArray = ByteArray(0),
        contentType: String = "text/plain; charset=utf-8",
        extra: String = "",
    ) {
        writeHead(exchange, code, reason, contentType, body.size.toLong(), extra)
        exchange.out.write(body)
        exchange.out.flush()
    }

    private fun writeHead(
        exchange: Exchange,
        code: Int,
        reason: String,
        contentType: String,
        length: Long?,
        extra: String = "",
    ) {
        // Kept open after a clean answer with a known length; every error answer closes (the client reconnects)
        val keep = exchange.keepAlive && length != null && (code == 200 || code == 206 || code == 404 || code == 416)
        exchange.keepAlive = keep
        val head = StringBuilder("HTTP/1.1 $code $reason\r\nContent-Type: $contentType\r\n")
        head.append("Cache-Control: no-store\r\n")
        if (keep) {
            head.append("Connection: keep-alive\r\nKeep-Alive: timeout=${ContentServerRules.KEEP_ALIVE_IDLE_SECONDS}\r\n")
        } else {
            head.append("Connection: close\r\n")
        }
        head.append("X-Max-Streams: ${ContentServerRules.streamLimit(restricted())}\r\n")
        if (length != null) head.append("Content-Length: $length\r\n")
        head.append(extra).append("\r\n")
        exchange.headSent = true
        exchange.out.write(head.toString().toByteArray(Charsets.UTF_8))
    }

    // One log line per kind of failure, not one per connection (a scanner would fill the log)
    private val loggedFailures = ConcurrentHashMap.newKeySet<String>()

    private fun logOnce(e: Throwable) {
        if (loggedFailures.add(e.javaClass.name)) Log.w(TAG, "Request failed: ${e.javaClass.simpleName}: ${e.message}")
    }

    // Daemon threads whose uncaught exceptions are logged, not passed to Android's default handler, which
    // would kill the app. Defense in depth: handle() already catches everything it can
    private class ServerThreadFactory : ThreadFactory {
        private val count = AtomicInteger()
        override fun newThread(r: Runnable): Thread =
            Thread(
                {
                    // A background thread: serving files never competes with the map, the routing or the audio
                    TransferThreads.applyBackgroundPriority()
                    r.run()
                },
                "content-server-${count.incrementAndGet()}",
            ).apply {
                isDaemon = true
                setUncaughtExceptionHandler { _, e -> Log.e(TAG, "Uncaught in content server thread", e) }
            }
    }

    companion object {
        private const val TAG = "ContentServer"
        private const val MAX_THREADS = ContentServerRules.MAX_STREAMS
        private const val MAX_QUEUED = 16
        // IP_TOS of the answers: DSCP CS1 (0x20), the Wi-Fi background access category
        private const val TRAFFIC_CLASS_CS1 = 0x20
        private const val PROBE_BLOCK = 4 * 1024 * 1024
        private const val PROBE_SLICE = 256 * 1024
        private const val HEAD_DEADLINE_MS = 10_000L
        // An idle kept-alive connection looks at the clock and at the queue this often
        private const val IDLE_POLL_MS = 500L
        private const val WRITE_WATCH_MS = 5_000L
        private const val LISTING_TTL_MS = 30_000L
        // A listing older than this is not served any more without a new walk
        private const val LISTING_MAX_STALE_MS = 10 * 60_000L
        private const val MISS_REBUILD_MS = 5_000L
        private const val LOCK_TIMEOUT_MS = 30 * 60 * 1000L
        private const val BUFFER_SIZE = 256 * 1024
        // Distinct refused addresses written to the log, so a scan from the internet can not fill it
        private const val MAX_LOGGED_PEERS = 16
    }
}
