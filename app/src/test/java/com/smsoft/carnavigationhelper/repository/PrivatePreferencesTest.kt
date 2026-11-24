package com.smsoft.carnavigationhelper.repository

import androidx.datastore.preferences.core.mutablePreferencesOf
import androidx.datastore.preferences.core.preferencesOf
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PrivatePreferencesTest {

    private val oldUserPrefs = preferencesOf(
        UserPreferencesRepository.SYNC_URL to "http://192.168.1.10:8100",
        UserPreferencesRepository.SYNC_TOKEN to "secret-token",
        UserPreferencesRepository.SERVER_KEY to "0123456789abcdef",
        UserPreferencesRepository.SERVER_ENABLED to true,
        UserPreferencesRepository.SERVER_PORT to 47831,
        UserPreferencesRepository.SYNC_TRACKED to "[\"a.mp3\"]",
        UserPreferencesRepository.SYNC_BOOKKEEPING to "{}",
    )

    @Test
    fun movesSecretsAndRecordsOnly() {
        assertTrue(PrivatePreferences.hasMovedKeys(oldUserPrefs))
        val private = PrivatePreferences.merge(oldUserPrefs, preferencesOf())
        assertEquals("secret-token", private[UserPreferencesRepository.SYNC_TOKEN])
        assertEquals("0123456789abcdef", private[UserPreferencesRepository.SERVER_KEY])
        assertEquals(true, private[UserPreferencesRepository.SERVER_ENABLED])
        assertEquals("[\"a.mp3\"]", private[UserPreferencesRepository.SYNC_TRACKED])
        assertEquals("{}", private[UserPreferencesRepository.SYNC_BOOKKEEPING])
        // Settings that are fine to back up stay in user_prefs
        assertEquals(null, private[UserPreferencesRepository.SYNC_URL])
        assertEquals(null, private[UserPreferencesRepository.SERVER_PORT])
    }

    @Test
    fun valuesAlreadyInThePrivateFileWin() {
        // A move that runs again after a failed clean-up must not bring back an older value
        val current = preferencesOf(
            UserPreferencesRepository.SYNC_TOKEN to "newer-token",
            UserPreferencesRepository.SERVER_ENABLED to false,
        )
        val private = PrivatePreferences.merge(oldUserPrefs, current)
        assertEquals("newer-token", private[UserPreferencesRepository.SYNC_TOKEN])
        assertEquals(false, private[UserPreferencesRepository.SERVER_ENABLED])
        assertEquals("0123456789abcdef", private[UserPreferencesRepository.SERVER_KEY])
    }

    @Test
    fun cleanUpRemovesOnlyTheMovedKeys() {
        val shared = oldUserPrefs.toMutablePreferences()
        PrivatePreferences.removeMoved(shared)
        assertFalse(PrivatePreferences.hasMovedKeys(shared))
        assertEquals("http://192.168.1.10:8100", shared[UserPreferencesRepository.SYNC_URL])
        assertEquals(47831, shared[UserPreferencesRepository.SERVER_PORT])
    }

    @Test
    fun nothingToMoveOnAFreshInstall() {
        assertFalse(PrivatePreferences.hasMovedKeys(preferencesOf()))
        assertFalse(
            PrivatePreferences.hasMovedKeys(mutablePreferencesOf(UserPreferencesRepository.SYNC_URL to "http://x"))
        )
    }
}
