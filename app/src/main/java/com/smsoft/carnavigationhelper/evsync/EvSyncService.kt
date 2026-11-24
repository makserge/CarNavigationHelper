package com.smsoft.carnavigationhelper.evsync

import android.content.Context
import android.content.SharedPreferences
import com.smsoft.carnavigationhelper.nav.ev.data.EvPreferencesRepository
import com.smsoft.carnavigationhelper.repository.UserPreferencesRepository
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject

/** Small settings of the EV sync (own file, so the shared preferences stay untouched). */
class EvSyncSettings(context: Context) {
    private val prefs: SharedPreferences = context.getSharedPreferences("ev_sync", Context.MODE_PRIVATE)
    private val mutableEnabled = MutableStateFlow(prefs.getBoolean(KEY_ENABLED, true))
    private val mutableLastOk = MutableStateFlow(prefs.getLong(KEY_LAST_OK, 0L))
    private val mutableLastStatus = MutableStateFlow(
        prefs.getString(KEY_LAST_STATUS, null)?.let { s -> SyncStatus.entries.firstOrNull { it.name == s } },
    )

    /** The user's switch. Default on; it only has an effect while the sync address and token are set. */
    val enabled: StateFlow<Boolean> = mutableEnabled.asStateFlow()

    /** Time of the last successful sync, 0 when never. */
    val lastOkMs: StateFlow<Long> = mutableLastOk.asStateFlow()

    /** Result of the last run (null: never ran). */
    val lastStatus: StateFlow<SyncStatus?> = mutableLastStatus.asStateFlow()

    fun setEnabled(on: Boolean) {
        prefs.edit().putBoolean(KEY_ENABLED, on).apply()
        mutableEnabled.value = on
    }

    fun record(report: SyncReport, nowMs: Long) {
        val e = prefs.edit().putString(KEY_LAST_STATUS, report.status.name)
        if (report.status.ok) e.putLong(KEY_LAST_OK, nowMs)
        e.apply()
        if (report.status.ok) mutableLastOk.value = nowMs
        mutableLastStatus.value = report.status
    }

    private companion object {
        const val KEY_ENABLED = "enabled"
        const val KEY_LAST_OK = "last_ok_ms"
        const val KEY_LAST_STATUS = "last_status"
    }
}

/** The base of the three-way merge, kept in its own file. */
class PrefsEvSyncState(context: Context) : EvSyncState {
    private val prefs: SharedPreferences = context.getSharedPreferences("ev_sync_state", Context.MODE_PRIVATE)

    @Synchronized
    override fun load(): SyncBase {
        val doc = prefs.getString(KEY_DOC, null)?.let { EvSettingsDoc.parseText(it) }?.let { EvSettingsDoc.normalize(it) }
        return if (doc == null) SyncBase(0, EvSettingsDoc.EMPTY) else SyncBase(prefs.getInt(KEY_REVISION, 0), doc)
    }

    @Synchronized
    override fun save(base: SyncBase) {
        prefs.edit().putInt(KEY_REVISION, base.revision).putString(KEY_DOC, base.doc.toString()).apply()
    }

    private companion object {
        const val KEY_REVISION = "revision"
        const val KEY_DOC = "doc"
    }
}

/** [EvLocalStore] on the DataStore repository. The engine runs on an IO thread, so blocking here is fine. */
class RepositoryLocalStore(private val repo: EvPreferencesRepository) : EvLocalStore {
    override fun read(): JsonObject = runBlocking { repo.syncSnapshot() }
    override fun writeIfUnchanged(expected: JsonObject, new: JsonObject): Boolean =
        runBlocking { repo.replaceSynced(expected, new) }
}

/**
 * Runs the EV settings sync in the background: after the app started, 5 seconds after each local change and when the
 * add-on address, token or the switch changes. Never blocks the UI; failures are silent (shown as a status line) and
 * the next trigger tries again.
 */
@OptIn(FlowPreview::class)
class EvSettingsSyncService(
    private val repo: EvPreferencesRepository,
    private val settings: EvSyncSettings,
    private val state: EvSyncState,
    private val urlFlow: Flow<String>,
    private val tokenFlow: Flow<String>,
    private val apiFactory: (String, String) -> EvSettingsApi = { url, token -> HttpEvSettingsApi(url, token) },
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
    private val debounceMs: Long = DEBOUNCE_MS,
    private val now: () -> Long = System::currentTimeMillis,
) {
    private data class Trigger(val doc: JsonObject, val url: String, val token: String, val enabled: Boolean)

    private var started = false

    @Synchronized
    fun start() {
        if (started) return
        started = true
        scope.launch {
            combine(repo.syncDocument, urlFlow, tokenFlow, settings.enabled) { doc, url, token, on ->
                Trigger(doc, url.trim(), token, on)
            }
                .distinctUntilChanged()
                .debounce(debounceMs)
                .collect { t -> if (t.enabled && t.url.isNotBlank() && t.token.isNotBlank()) runOnce(t.url, t.token) }
        }
    }

    private fun runOnce(url: String, token: String) {
        val report = try {
            SettingsSyncEngine(apiFactory(url, token), state, RepositoryLocalStore(repo), now).sync()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            SyncReport(SyncStatus.NETWORK, e.message)
        }
        settings.record(report, now())
    }

    companion object {
        const val DEBOUNCE_MS = 5_000L
    }
}

@Module
@InstallIn(SingletonComponent::class)
object EvSyncModule {
    @Provides
    @javax.inject.Singleton
    fun provideEvSyncSettings(@ApplicationContext context: Context): EvSyncSettings = EvSyncSettings(context)

    @Provides
    @javax.inject.Singleton
    fun provideEvSettingsSyncService(
        @ApplicationContext context: Context,
        repo: EvPreferencesRepository,
        settings: EvSyncSettings,
        preferences: UserPreferencesRepository,
    ): EvSettingsSyncService = EvSettingsSyncService(
        repo, settings, PrefsEvSyncState(context), preferences.syncUrlFlow, preferences.syncTokenFlow,
    )
}
