package com.smsoft.carnavigationhelper.data.database

import androidx.datastore.preferences.core.preferencesOf
import com.smsoft.carnavigationhelper.data.database.repository.ScanRules
import com.smsoft.carnavigationhelper.repository.PrivatePreferences
import org.junit.Assert.assertEquals
import org.junit.Test

// The pending folders survive a restart through the private preferences; the decision is the same pure rule
class PendingFolderReleaseTest {
    private val old = "content://auth/tree/old"
    private val new = "content://auth/tree/new"

    @Test
    fun noPendingFoldersWhenKeyMissing() {
        assertEquals(emptySet<String>(), PrivatePreferences.pendingFolders(preferencesOf()))
    }

    @Test
    fun readsPersistedPendingFolders() {
        val prefs = preferencesOf(PrivatePreferences.PENDING_RELEASE_FOLDERS to setOf(old))
        assertEquals(setOf(old), PrivatePreferences.pendingFolders(prefs))
    }

    @Test
    fun persistedFolderIsReleasedAfterRestartWhenRescanAlreadyDone() {
        val pending = PrivatePreferences.pendingFolders(
            preferencesOf(PrivatePreferences.PENDING_RELEASE_FOLDERS to setOf(old))
        )
        val songs = listOf("$new/document/new%3Aa.mp3")
        assertEquals(setOf(old), ScanRules.releasable(pending, new, songs))
    }

    @Test
    fun persistedFolderIsKeptWhileRowsStillUseIt() {
        val pending = setOf(old)
        val songs = listOf("$old/document/old%3Aa.mp3", "$new/document/new%3Aa.mp3")
        assertEquals(emptySet<String>(), ScanRules.releasable(pending, new, songs))
    }

    @Test
    fun persistedFolderPickedAgainIsNeverReleased() {
        val songs = listOf("$old/document/old%3Aa.mp3")
        assertEquals(emptySet<String>(), ScanRules.releasable(setOf(old), old, songs))
    }
}
