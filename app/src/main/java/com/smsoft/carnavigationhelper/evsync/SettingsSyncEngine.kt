package com.smsoft.carnavigationhelper.evsync

import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** The document of the add-on with its revision (0 = nothing stored there yet). */
data class RemoteDoc(val revision: Int, val settings: JsonObject)

sealed interface EvFetchResult {
    data class Ok(val doc: RemoteDoc) : EvFetchResult
    /** The answer was not the expected JSON. */
    data object Malformed : EvFetchResult
    data object Unauthorized : EvFetchResult
    /** 404 or 405: an add-on without the settings endpoints. */
    data object NotSupported : EvFetchResult
    data class ServerError(val code: Int) : EvFetchResult
    data class NetworkError(val message: String?) : EvFetchResult
}

sealed interface EvPutResult {
    data class Ok(val doc: RemoteDoc) : EvPutResult
    /** 409: somebody else wrote first; [current] is the stored document. */
    data class Conflict(val current: RemoteDoc) : EvPutResult
    /** 400 or 413: the add-on refuses this document. */
    data object Rejected : EvPutResult
    data object Malformed : EvPutResult
    data object Unauthorized : EvPutResult
    data object NotSupported : EvPutResult
    data class ServerError(val code: Int) : EvPutResult
    data class NetworkError(val message: String?) : EvPutResult
}

/** The HTTP part, behind an interface so it can be faked. Blocking: call it off the main thread. */
interface EvSettingsApi {
    fun get(): EvFetchResult
    fun put(baseRevision: Int, settings: JsonObject): EvPutResult
}

/** What the last successful sync left behind: the add-on's revision and the document both sides agreed on. */
data class SyncBase(val revision: Int, val doc: JsonObject)

interface EvSyncState {
    fun load(): SyncBase
    fun save(base: SyncBase)
}

/** The local settings as a document. */
interface EvLocalStore {
    /** The current settings in canonical form ([EvSettingsDoc.build]). */
    fun read(): JsonObject

    /** Replaces the settings with [new] only when they still are [expected] (the user may have edited meanwhile). */
    fun writeIfUnchanged(expected: JsonObject, new: JsonObject): Boolean
}

enum class SyncStatus(val ok: Boolean) {
    UP_TO_DATE(true), PUSHED(true), ADOPTED(true), MERGED(true),
    UNAUTHORIZED(false), NETWORK(false), SERVER(false), MALFORMED(false), NOT_SUPPORTED(false),
    CONFLICT(false), REJECTED(false), LOCAL_CHANGED(false),
}

data class SyncReport(val status: SyncStatus, val detail: String? = null)

/**
 * Keeps the local EV settings and the add-on's copy equal. Blocking, no Android: every branch is unit tested.
 *
 * Three-way: the base is the document both sides agreed on at the last successful sync.
 * - nothing changed: nothing happens; only local changed: PUT; only remote changed: adopt it;
 * - both changed: per operator entry (and per group: cards, default tariff, battery, vehicle, restrict) the side that
 *   did not change loses; if both changed the entry the newer `updatedAt` wins (a tie goes to the add-on), a removal
 *   counts with the time of the removal. The merged document is stored locally and PUT.
 * - 409: the answer carries the current document; the sync runs once more with it, a second 409 is left to the next trigger.
 * Errors change nothing and are retried by the next trigger.
 */
class SettingsSyncEngine(
    private val api: EvSettingsApi,
    private val state: EvSyncState,
    private val local: EvLocalStore,
    private val now: () -> Long = System::currentTimeMillis,
) {
    fun sync(): SyncReport {
        var remote = when (val r = api.get()) {
            is EvFetchResult.Ok -> r.doc
            EvFetchResult.Malformed -> return SyncReport(SyncStatus.MALFORMED)
            EvFetchResult.Unauthorized -> return SyncReport(SyncStatus.UNAUTHORIZED)
            EvFetchResult.NotSupported -> return SyncReport(SyncStatus.NOT_SUPPORTED)
            is EvFetchResult.ServerError -> return SyncReport(SyncStatus.SERVER, r.code.toString())
            is EvFetchResult.NetworkError -> return SyncReport(SyncStatus.NETWORK, r.message)
        }
        repeat(2) {
            when (val step = step(remote)) {
                is Step.Done -> return step.report
                is Step.Retry -> remote = step.current
            }
        }
        return SyncReport(SyncStatus.CONFLICT)
    }

    private sealed interface Step {
        data class Done(val report: SyncReport) : Step
        data class Retry(val current: RemoteDoc) : Step
    }

    private fun step(remote: RemoteDoc): Step {
        val localDoc = local.read()
        var base = state.load()
        // The box lost its data (restored or replaced): what this phone has is the only copy, send it again
        if (remote.revision == 0 && base.revision > 0) base = SyncBase(0, EvSettingsDoc.EMPTY)
        val remoteDoc = EvSettingsDoc.normalize(remote.settings)
        val localChanged = localDoc != base.doc
        val remoteChanged = remote.revision != base.revision

        if (!localChanged && !remoteChanged) return Step.Done(SyncReport(SyncStatus.UP_TO_DATE))
        if (!localChanged) {
            if (!local.writeIfUnchanged(localDoc, remoteDoc)) return Step.Done(SyncReport(SyncStatus.LOCAL_CHANGED))
            state.save(SyncBase(remote.revision, remoteDoc))
            return Step.Done(SyncReport(SyncStatus.ADOPTED))
        }
        val outgoing: JsonObject
        val status: SyncStatus
        if (!remoteChanged) {
            outgoing = localDoc
            status = SyncStatus.PUSHED
        } else {
            outgoing = merge(base.doc, localDoc, remoteDoc, now())
            status = SyncStatus.MERGED
            if (outgoing != localDoc && !local.writeIfUnchanged(localDoc, outgoing)) {
                return Step.Done(SyncReport(SyncStatus.LOCAL_CHANGED))
            }
            if (outgoing == remoteDoc) {
                // The merge result is what the add-on has: nothing to send
                state.save(SyncBase(remote.revision, remoteDoc))
                return Step.Done(SyncReport(status))
            }
        }
        return when (val r = api.put(remote.revision, outgoing)) {
            is EvPutResult.Ok -> {
                state.save(SyncBase(r.doc.revision, outgoing))
                Step.Done(SyncReport(status))
            }
            is EvPutResult.Conflict -> Step.Retry(r.current)
            EvPutResult.Rejected -> Step.Done(SyncReport(SyncStatus.REJECTED))
            EvPutResult.Malformed -> Step.Done(SyncReport(SyncStatus.MALFORMED))
            EvPutResult.Unauthorized -> Step.Done(SyncReport(SyncStatus.UNAUTHORIZED))
            EvPutResult.NotSupported -> Step.Done(SyncReport(SyncStatus.NOT_SUPPORTED))
            is EvPutResult.ServerError -> Step.Done(SyncReport(SyncStatus.SERVER, r.code.toString()))
            is EvPutResult.NetworkError -> Step.Done(SyncReport(SyncStatus.NETWORK, r.message))
        }
    }

    private enum class Side { LOCAL, REMOTE }

    companion object {
        /** A stamp further in the future than this is a wrong clock: it is treated as "now plus this". */
        const val MAX_FUTURE_MS = 24L * 60 * 60 * 1000

        /** Removal marks older than this are forgotten. */
        const val TOMBSTONE_MS = 180L * 24 * 60 * 60 * 1000

        /** The three-way merge of normalized documents. The result is normalized. */
        fun merge(base: JsonObject, local: JsonObject, remote: JsonObject, now: Long): JsonObject {
            val lu = EvSettingsDoc.stamps(local)
            val ru = EvSettingsDoc.stamps(remote)
            val ceiling = now + MAX_FUTURE_MS
            fun clamp(t: Long?): Long = minOf(t ?: 0L, ceiling)

            fun pick(b: JsonElement?, l: JsonElement?, r: JsonElement?, tl: Long, tr: Long, same: (JsonElement?, JsonElement?) -> Boolean): Side =
                when {
                    same(l, r) -> Side.REMOTE
                    same(l, b) -> Side.REMOTE
                    same(r, b) -> Side.LOCAL
                    clamp(tl) > clamp(tr) -> Side.LOCAL
                    else -> Side.REMOTE
                }

            val out = LinkedHashMap<String, JsonElement>()
            val stamps = HashMap<String, Long>()
            for (g in EvSettingsDoc.GROUPS) {
                val side = pick(base[g], local[g], remote[g], lu[g] ?: 0L, ru[g] ?: 0L) { a, b -> a == b }
                val chosen = if (side == Side.LOCAL) local[g] else remote[g]
                if (chosen != null) out[g] = chosen
                val t = (if (side == Side.LOCAL) lu[g] else ru[g]) ?: 0L
                if (t > 0L) stamps[g] = t
            }
            val bo = EvSettingsDoc.operators(base)
            val lo = EvSettingsDoc.operators(local)
            val ro = EvSettingsDoc.operators(remote)
            val ops = LinkedHashMap<String, JsonElement>()
            for (name in (lo.keys + ro.keys + bo.keys).toSortedSet()) {
                val l = lo[name]
                val r = ro[name]
                val del = EvSettingsDoc.DELETED_PREFIX + name
                val tl = l?.let { EvSettingsDoc.updatedAt(it) } ?: (lu[del] ?: 0L)
                val tr = r?.let { EvSettingsDoc.updatedAt(it) } ?: (ru[del] ?: 0L)
                val side = pick(bo[name], l, r, tl, tr) { a, b ->
                    EvSettingsDoc.content(a as JsonObject?) == EvSettingsDoc.content(b as JsonObject?)
                }
                val chosen = if (side == Side.LOCAL) l else r
                if (chosen != null) {
                    ops[name] = chosen
                } else {
                    val t = if (side == Side.LOCAL) lu[del] else ru[del]
                    if (t != null && t > now - TOMBSTONE_MS) stamps[del] = t
                }
            }
            out[EvSettingsDoc.OPERATORS] = JsonObject(ops)
            out[EvSettingsDoc.UPDATED] = buildJsonObject { for ((k, v) in stamps.toSortedMap()) put(k, JsonPrimitive(v)) }
            return EvSettingsDoc.normalize(JsonObject(out))
        }
    }
}
