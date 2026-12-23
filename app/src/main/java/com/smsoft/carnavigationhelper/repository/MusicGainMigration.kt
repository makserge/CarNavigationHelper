package com.smsoft.carnavigationhelper.repository

import androidx.datastore.core.DataMigration
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.doublePreferencesKey
import com.smsoft.carnavigationhelper.audio.MusicSoundRules

/**
 * 2026-12-09g: the default music preamp went from 9 dB to 6 dB. A stored 9 dB (the old default) is moved to the new
 * default once; the done-flag is written in the same step, so a 9 dB that the owner sets later is never touched. Any
 * other stored value stays. DataStore runs this before the first read and writes the result.
 */
internal class MusicGainMigration : DataMigration<Preferences> {
    companion object {
        val GAIN = doublePreferencesKey("music_sound_gain_db")
        val DONE = booleanPreferencesKey("music_gain_default_migrated_2026_12_09g")
    }

    override suspend fun shouldMigrate(currentData: Preferences): Boolean = currentData[DONE] != true

    override suspend fun migrate(currentData: Preferences): Preferences {
        val result = currentData.toMutablePreferences()
        MusicSoundRules.migratedGain(currentData[GAIN])?.let { result[GAIN] = it }
        result[DONE] = true
        return result
    }

    override suspend fun cleanUp() = Unit
}
