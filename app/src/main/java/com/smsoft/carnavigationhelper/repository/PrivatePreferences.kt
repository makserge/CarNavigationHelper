package com.smsoft.carnavigationhelper.repository

import android.content.Context
import androidx.datastore.core.DataMigration
import androidx.datastore.core.DataStore
import androidx.datastore.core.handlers.ReplaceFileCorruptionHandler
import androidx.datastore.preferences.core.MutablePreferences
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.stringSetPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.smsoft.carnavigationhelper.module.dataStore
import kotlinx.coroutines.flow.first
import java.io.IOException

// Secrets and state that belong to this device only: the sync token, the server key, the server switch, and the
// sync's records of the files it added. They live in their own file, datastore/private_prefs.preferences_pb, which
// res/xml/backup_rules.xml and data_extraction_rules.xml leave out of cloud backup and device transfer. Restored on
// another device they would leak the secrets, start the server without a folder grant, and let the sync remove the
// user's own files that happen to have a recorded name. All other settings stay in user_prefs and are backed up
private const val PRIVATE_DATASTORE_NAME = "private_prefs"

val Context.privateDataStore: DataStore<Preferences> by preferencesDataStore(
    name = PRIVATE_DATASTORE_NAME,
    // A corrupted file is replaced with the defaults instead of crashing on every start, as for user_prefs
    corruptionHandler = ReplaceFileCorruptionHandler { emptyPreferences() },
    produceMigrations = { context -> listOf(MoveToPrivateMigration(context.dataStore)) },
)

// Pure parts of the move, kept apart so they can be unit-tested without Android
object PrivatePreferences {
    // Keys that older versions kept in user_prefs
    val MOVED_KEYS: List<Preferences.Key<*>> = listOf(
        UserPreferencesRepository.SYNC_TOKEN,
        UserPreferencesRepository.SERVER_KEY,
        UserPreferencesRepository.SERVER_ENABLED,
        UserPreferencesRepository.SYNC_TRACKED,
        UserPreferencesRepository.SYNC_BOOKKEEPING,
    )

    // Old music folders whose read grant is still to be given back. Kept on disk, not only in memory: if the process
    // dies between picking the new folder and the rescan that frees the old one, the grant would leak. Not in
    // MOVED_KEYS: it never lived in user_prefs
    val PENDING_RELEASE_FOLDERS = stringSetPreferencesKey("pending_release_folders")

    fun pendingFolders(private: Preferences): Set<String> = private[PENDING_RELEASE_FOLDERS] ?: emptySet()

    suspend fun getPendingFolders(store: DataStore<Preferences>): Set<String> = pendingFolders(store.data.first())

    suspend fun addPendingFolder(store: DataStore<Preferences>, folder: String) {
        if (folder.isEmpty()) return
        store.edit { it[PENDING_RELEASE_FOLDERS] = pendingFolders(it) + folder }
    }

    suspend fun removePendingFolder(store: DataStore<Preferences>, folder: String) {
        store.edit {
            val left = pendingFolders(it) - folder
            if (left.isEmpty()) it.remove(PENDING_RELEASE_FOLDERS) else it[PENDING_RELEASE_FOLDERS] = left
        }
    }

    fun hasMovedKeys(shared: Preferences): Boolean = MOVED_KEYS.any { shared.contains(anyKey(it)) }

    // Copies the moved keys from user_prefs. A value already in the private file wins: it was written by this
    // version, so it is newer (for example when an earlier clean-up failed and the move runs again)
    fun merge(shared: Preferences, private: Preferences): Preferences {
        val result = private.toMutablePreferences()
        for (key in MOVED_KEYS) {
            val k = anyKey(key)
            if (!result.contains(k)) shared[k]?.let { result[k] = it }
        }
        return result.toPreferences()
    }

    fun removeMoved(shared: MutablePreferences) {
        for (key in MOVED_KEYS) shared.remove(anyKey(key))
    }

    // The keys have different value types; each value is copied under its own key, so the type stays right
    @Suppress("UNCHECKED_CAST")
    private fun anyKey(key: Preferences.Key<*>): Preferences.Key<Any> = key as Preferences.Key<Any>
}

// One-time move of the keys above from user_prefs into the private file. DataStore runs it before the first read of
// the private file, writes its result, and only then calls cleanUp, which removes the keys from user_prefs. If
// anything fails on the way, the values are still in user_prefs and the move runs again at the next start, so
// nothing is lost
private class MoveToPrivateMigration(
    private val shared: DataStore<Preferences>,
) : DataMigration<Preferences> {
    override suspend fun shouldMigrate(currentData: Preferences): Boolean = try {
        PrivatePreferences.hasMovedKeys(shared.data.first())
    } catch (_: IOException) {
        // user_prefs can not be read right now: keep the values there and try at the next start
        false
    }

    override suspend fun migrate(currentData: Preferences): Preferences =
        PrivatePreferences.merge(shared.data.first(), currentData)

    override suspend fun cleanUp() {
        shared.edit { PrivatePreferences.removeMoved(it) }
    }
}
