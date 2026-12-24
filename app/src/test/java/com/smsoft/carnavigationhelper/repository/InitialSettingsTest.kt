package com.smsoft.carnavigationhelper.repository

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import com.smsoft.carnavigationhelper.vehicle.VehicleSettings
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class InitialSettingsTest {
    @get:Rule
    val folder = TemporaryFolder()

    private lateinit var shared: DataStore<Preferences>
    private lateinit var private: DataStore<Preferences>
    private lateinit var file: File
    private lateinit var result: File

    @Before
    fun setUp() {
        shared = PreferenceDataStoreFactory.create { File(folder.root, "user.preferences_pb") }
        private = PreferenceDataStoreFactory.create { File(folder.root, "private.preferences_pb") }
        file = File(folder.root, InitialSettings.FILE_NAME)
        result = File(folder.root, InitialSettings.RESULT_NAME)
    }

    private suspend fun import(text: String) {
        file.writeText(text)
        InitialSettings.importPending(folder.root, shared, private)
    }

    @Test
    fun takesOverSettingsAndDeletesTheFile() = runBlocking {
        val text = """
            # comment
            home = 48.137, 11.575
            work=49.02,12.09
            vehicle_adapter = uart
            nav_language = de
            interface_size_percent = 115
            sync_url = http://192.168.1.10:8100/
            sync_token = abc=def#1
            sync_auto = true
            sync_wifi = " my net "
        """.trimIndent().replace("\n", "\r\n")
        import(text)
        val s = shared.data.first()
        assertEquals(48.137, s[UserPreferencesRepository.HOME_POSITION_LAT]!!, 0.0)
        assertEquals(12.09, s[UserPreferencesRepository.WORK_POSITION_LONG]!!, 0.0)
        assertEquals("uart", s[VehicleSettings.ADAPTER_CHOICE])
        assertEquals("de", s[UserPreferencesRepository.NAV_LANGUAGE])
        assertEquals(115, s[UserPreferencesRepository.INTERFACE_SIZE_PERCENT])
        assertEquals("http://192.168.1.10:8100", s[UserPreferencesRepository.SYNC_URL])
        assertEquals(true, s[UserPreferencesRepository.SYNC_AUTO])
        assertEquals(" my net ", s[UserPreferencesRepository.SYNC_WIFI])
        // The token only goes to the file that backups leave out
        assertNull(s[UserPreferencesRepository.SYNC_TOKEN])
        assertEquals("abc=def#1", private.data.first()[UserPreferencesRepository.SYNC_TOKEN])
        assertFalse(file.exists())
        assertEquals("applied ${InitialSettings.sha256(text.toByteArray())}\n", result.readText())
    }

    @Test
    fun oneBadLineSavesNothingAndNoValueIsReported() = runBlocking {
        import("vehicle_adapter = uart\nhome = 95, 11\nsync_token = secret tokén\nSecretAlone\nsecretkey123 = 1\ncolour_mode = pink\n")
        assertNull(shared.data.first()[VehicleSettings.ADAPTER_CHOICE])
        assertNull(private.data.first()[UserPreferencesRepository.SYNC_TOKEN])
        assertFalse(file.exists())
        val report = result.readText()
        assertTrue(report.startsWith("refused "))
        assertTrue(report.contains("home: "))
        assertTrue(report.contains("sync_token: "))
        assertTrue(report.contains("line 4: "))
        assertTrue(report.contains("line 5: unknown setting"))
        assertTrue(report.contains("colour_mode: must be one of auto, day, night"))
        assertFalse(report.contains("secret", ignoreCase = true))
    }

    @Test
    fun settingsNotInTheFileStay() = runBlocking {
        shared.edit { it[UserPreferencesRepository.NAV_LANGUAGE] = "de" }
        import("vehicle_adapter = uart\n")
        assertEquals("de", shared.data.first()[UserPreferencesRepository.NAV_LANGUAGE])
    }

    @Test
    fun sameFileIsNotTakenOverTwice() = runBlocking {
        import("nav_language = de\n")
        shared.edit { it[UserPreferencesRepository.NAV_LANGUAGE] = "en" }
        import("nav_language = de\n")
        assertEquals("en", shared.data.first()[UserPreferencesRepository.NAV_LANGUAGE])
        assertFalse(file.exists())
    }

    @Test
    fun emptyDoubleAndMissing() = runBlocking {
        InitialSettings.importPending(folder.root, shared, private)
        assertFalse(result.exists())
        assertEquals(listOf("no settings in the file"), InitialSettings.parse("# nothing\n").errors)
        assertEquals(listOf("nav_language: given twice"), InitialSettings.parse("nav_language=de\nnav_language=en").errors)
    }
}
