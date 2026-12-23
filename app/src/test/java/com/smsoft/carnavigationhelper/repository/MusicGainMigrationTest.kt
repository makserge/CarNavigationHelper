package com.smsoft.carnavigationhelper.repository

import androidx.datastore.preferences.core.preferencesOf
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MusicGainMigrationTest {
    private val migration = MusicGainMigration()

    @Test
    fun aStoredOldDefaultBecomesTheNewDefaultOnce() = runBlocking {
        val stored = preferencesOf(MusicGainMigration.GAIN to 9.0)
        assertTrue(migration.shouldMigrate(stored))
        val migrated = migration.migrate(stored)
        assertEquals(6.0, migrated[MusicGainMigration.GAIN]!!, 0.0)
        assertEquals(true, migrated[MusicGainMigration.DONE])
        // Done: it never runs again
        assertFalse(migration.shouldMigrate(migrated))
    }

    @Test
    fun aNineDecibelValueTheOwnerSetsLaterIsNeverTouched() = runBlocking {
        val afterMigration = migration.migrate(preferencesOf(MusicGainMigration.GAIN to 9.0))
        val ownerChoosesNine = afterMigration.toMutablePreferences().also { it[MusicGainMigration.GAIN] = 9.0 }
        assertFalse(migration.shouldMigrate(ownerChoosesNine))
        assertEquals(9.0, ownerChoosesNine[MusicGainMigration.GAIN]!!, 0.0)
    }

    @Test
    fun otherStoredValuesStay() = runBlocking {
        for (value in listOf(0.0, 3.0, 6.0, 8.5, 12.0)) {
            val migrated = migration.migrate(preferencesOf(MusicGainMigration.GAIN to value))
            assertEquals(value, migrated[MusicGainMigration.GAIN]!!, 0.0)
            assertEquals(true, migrated[MusicGainMigration.DONE])
        }
    }

    @Test
    fun withoutAStoredValueOnlyTheFlagIsSet() = runBlocking {
        val migrated = migration.migrate(preferencesOf())
        assertNull(migrated[MusicGainMigration.GAIN])
        assertEquals(true, migrated[MusicGainMigration.DONE])
    }
}
