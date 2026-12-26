package com.smsoft.carnavigationhelper.data.maps

import android.content.Context
import com.smsoft.carnavigationhelper.data.BoundedRead
import com.smsoft.carnavigationhelper.repository.UserPreferencesRepository
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.net.HttpURLConnection
import java.net.URL
import javax.inject.Inject
import javax.inject.Singleton

// Region data as text in one preference file: "version|map=<sha>;routing=<sha>"
object InstalledCodec {
    fun encode(info: InstalledInfo): String =
        info.version.replace("|", "") + "|" + info.shas.entries.joinToString(";") { it.key.key + "=" + it.value }

    fun decode(text: String?): InstalledInfo? {
        if (text == null) return null
        val bar = text.indexOf('|')
        if (bar < 0) return null
        val shas = text.substring(bar + 1).split(';').mapNotNull { part ->
            val eq = part.indexOf('=')
            if (eq <= 0) return@mapNotNull null
            val kind = RegionFileKind.fromKey(part.substring(0, eq)) ?: return@mapNotNull null
            kind to part.substring(eq + 1)
        }.toMap()
        return InstalledInfo(text.substring(0, bar), shas)
    }
}

// The Home Assistant add-on as a source of regions: probes it (cheap catalogue request with short timeouts, off the
// main thread), keeps the last catalogue it got, and remembers what each installed region was installed from. Address
// and token are the ones of the Home Assistant sync settings
@Singleton
class HaRegionsRepository @Inject constructor(
    @ApplicationContext context: Context,
    private val preferences: UserPreferencesRepository,
) {
    private val store = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    private val mutex = Mutex()

    @Volatile
    private var lastProbe: Long? = null

    private val _status = MutableStateFlow(loadCached())
    val status: StateFlow<HaStatus> = _status.asStateFlow()

    private val _updateCount = MutableStateFlow(store.getInt(KEY_UPDATES, 0))

    // Regions with a newer version on the add-on (found by the last check; shown as a badge on the Regions screen)
    val updateCount: StateFlow<Int> = _updateCount.asStateFlow()

    private fun loadCached(): HaStatus {
        val packs = try {
            store.getString(KEY_CATALOGUE, null)?.let { RegionCatalogue.parseHaPacks(it) }.orEmpty()
        } catch (_: Exception) {
            emptyList()
        }
        val last = store.getLong(KEY_LAST_CHECK, 0L).takeIf { it > 0 }
        return HaStatus(HaConnection.CHECKING, last, packs)
    }

    // Asks the add-on for its catalogue. Blocking work runs on Dispatchers.IO; the result is also in [status]
    suspend fun check(force: Boolean = false): HaStatus = withContext(Dispatchers.IO) {
        mutex.withLock {
            val url = preferences.syncUrlFlow.first()
            val token = preferences.syncTokenFlow.first()
            val now = System.currentTimeMillis()
            if (!HaConfig.isConfigured(url, token)) {
                _status.value = HaStatus(HaConnection.NOT_CONFIGURED, _status.value.lastCheckMs, emptyList())
                return@withLock _status.value
            }
            val current = _status.value
            if (!ProbeThrottle.allow(now, lastProbe, force)) return@withLock current
            _status.value = current.copy(connection = HaConnection.CHECKING)
            val result = fetch(HaConfig.base(url)!!, token, current)
            lastProbe = System.currentTimeMillis()
            _status.value = result
            result
        }
    }

    private fun fetch(base: String, token: String, before: HaStatus): HaStatus {
        val now = System.currentTimeMillis()
        var connection: HttpURLConnection? = null
        try {
            connection = URL("$base/api/regions/catalogue").openConnection() as HttpURLConnection
            connection.connectTimeout = CONNECT_TIMEOUT_MS
            connection.readTimeout = READ_TIMEOUT_MS
            connection.instanceFollowRedirects = false
            connection.setRequestProperty("Accept", "application/json")
            for ((name, value) in HaConfig.bearer(token)) connection.setRequestProperty(name, value)
            // The add-on may send an ETag: an unchanged catalogue then costs a 304 and no body
            val cachedText = store.getString(KEY_CATALOGUE, null)
            val cachedEtag = store.getString(KEY_ETAG, null)
            if (cachedText != null && !cachedEtag.isNullOrBlank()) connection.setRequestProperty("If-None-Match", cachedEtag)
            val code = connection.responseCode
            if (code == 304 && cachedText != null) {
                val cached = RegionCatalogue.parseHaPacks(cachedText)
                store.edit().putLong(KEY_LAST_CHECK, now).apply()
                return HaStatus(HaConnection.REACHABLE, now, cached)
            }
            val state = HaConfig.connectionFor(code)
            if (state != HaConnection.REACHABLE) return before.copy(connection = state, lastCheckMs = now)
            val text = connection.inputStream.use { BoundedRead.textOrNull(it) }
                ?: return before.copy(connection = HaConnection.UNREACHABLE, lastCheckMs = now)
            val packs = RegionCatalogue.parseHaPacks(text)
            val etag = connection.getHeaderField("ETag")?.takeIf { it.isNotBlank() && it.length <= 200 }
            store.edit().putString(KEY_CATALOGUE, text).putLong(KEY_LAST_CHECK, now).putString(KEY_ETAG, etag).apply()
            return HaStatus(HaConnection.REACHABLE, now, packs)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            // No connection, a timeout, or an answer that is not a catalogue: the add-on can not be used now
            return before.copy(connection = HaConnection.UNREACHABLE, lastCheckMs = now)
        } finally {
            connection?.disconnect()
        }
    }

    fun setUpdateCount(count: Int) {
        if (_updateCount.value != count) {
            _updateCount.value = count
            store.edit().putInt(KEY_UPDATES, count).apply()
        }
    }

    // What an installed region was installed from
    fun installed(regionId: String): InstalledInfo? = InstalledCodec.decode(store.getString(INSTALLED_PREFIX + regionId, null))

    fun recordInstalled(regionId: String, version: String, kind: RegionFileKind, sha256: String) {
        val old = installed(regionId)
        val info = InstalledInfo(version, (old?.shas.orEmpty()) + (kind to sha256))
        store.edit().putString(INSTALLED_PREFIX + regionId, InstalledCodec.encode(info)).apply()
    }

    fun forgetInstalled(regionId: String) {
        store.edit().remove(INSTALLED_PREFIX + regionId).apply()
    }

    // Ids of the regions installed from the add-on (by the install records)
    fun installedIds(): Set<String> =
        store.all.keys.filter { it.startsWith(INSTALLED_PREFIX) }.map { it.removePrefix(INSTALLED_PREFIX) }.toSet()

    // Failed owner-requested installs (for the backoff and the report); survives a restart
    fun retryState(regionId: String): RetryState? {
        val parts = store.getString(RETRY_PREFIX + regionId, null)?.split("|") ?: return null
        if (parts.size < 3) return null
        val failures = parts[1].toIntOrNull() ?: return null
        val last = parts[2].toLongOrNull() ?: return null
        return RetryState(parts[0], failures, last, store.getString(RETRY_MSG_PREFIX + regionId, "").orEmpty())
    }

    fun recordFailure(regionId: String, version: String, message: String, now: Long = System.currentTimeMillis()): RetryState {
        val state = RetryBackoff.recordFailure(retryState(regionId), version, now, message)
        store.edit()
            .putString(RETRY_PREFIX + regionId, state.version.replace("|", "") + "|" + state.failures + "|" + state.lastFailMs)
            .putString(RETRY_MSG_PREFIX + regionId, state.message)
            .apply()
        return state
    }

    // Success, a manual retry, or the owner no longer wants the region
    fun clearFailure(regionId: String) {
        store.edit().remove(RETRY_PREFIX + regionId).remove(RETRY_MSG_PREFIX + regionId).apply()
    }

    // The install request the user deleted or cancelled on this device (RequestRevision.key): the region is not
    // installed again until the request changes
    fun declinedKey(regionId: String): String? = store.getString(DECLINED_PREFIX + regionId, null)

    fun setDeclined(regionId: String, key: String) {
        store.edit().putString(DECLINED_PREFIX + regionId, key).apply()
    }

    fun clearDeclined(regionId: String) {
        if (store.contains(DECLINED_PREFIX + regionId)) store.edit().remove(DECLINED_PREFIX + regionId).apply()
    }

    // The update the user started (RequestRevision.updateKey): resumed and retried until it is complete
    fun approvedKey(regionId: String): String? = store.getString(APPROVED_PREFIX + regionId, null)

    fun approve(regionId: String, key: String) {
        store.edit().putString(APPROVED_PREFIX + regionId, key).apply()
    }

    // A first install the app started itself and that is not complete yet
    fun isFirstInstall(regionId: String): Boolean = store.getBoolean(FIRST_PREFIX + regionId, false)

    fun setFirstInstall(regionId: String) {
        store.edit().putBoolean(FIRST_PREFIX + regionId, true).apply()
    }

    // Complete, cancelled or removed
    fun clearDownloadIntent(regionId: String) {
        if (store.contains(APPROVED_PREFIX + regionId) || store.contains(FIRST_PREFIX + regionId)) {
            store.edit().remove(APPROVED_PREFIX + regionId).remove(FIRST_PREFIX + regionId).apply()
        }
    }

    // Real failures of the download work of a region (a stop by the system is not one); reset by a success or a new start
    fun attempts(regionId: String): Int = store.getInt(ATTEMPTS_PREFIX + regionId, 0)

    fun bumpAttempts(regionId: String): Int {
        val next = attempts(regionId) + 1
        store.edit().putInt(ATTEMPTS_PREFIX + regionId, next).apply()
        return next
    }

    fun resetAttempts(regionId: String) {
        if (store.contains(ATTEMPTS_PREFIX + regionId)) store.edit().remove(ATTEMPTS_PREFIX + regionId).apply()
    }

    companion object {
        private const val DECLINED_PREFIX = "declined_"
        private const val APPROVED_PREFIX = "approved_"
        private const val FIRST_PREFIX = "first_"
        private const val ATTEMPTS_PREFIX = "attempts_"
        private const val PREFS = "ha_regions"
        private const val KEY_CATALOGUE = "catalogue"
        private const val KEY_LAST_CHECK = "last_check"
        private const val KEY_ETAG = "catalogue_etag"
        private const val RETRY_PREFIX = "retry_"
        private const val RETRY_MSG_PREFIX = "retrymsg_"
        private const val KEY_UPDATES = "updates"
        private const val INSTALLED_PREFIX = "installed_"
        const val CONNECT_TIMEOUT_MS = 4_000
        const val READ_TIMEOUT_MS = 8_000
    }
}
