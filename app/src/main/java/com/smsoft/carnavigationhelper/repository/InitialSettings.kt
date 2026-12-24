package com.smsoft.carnavigationhelper.repository

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.MutablePreferences
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import com.smsoft.carnavigationhelper.data.maps.MapServerUrl
import com.smsoft.carnavigationhelper.nav.ColourMode
import com.smsoft.carnavigationhelper.nav.GpsSource
import com.smsoft.carnavigationhelper.nav.NavLanguage
import com.smsoft.carnavigationhelper.nav.NavLayout
import com.smsoft.carnavigationhelper.trips.AtomicFiles
import com.smsoft.carnavigationhelper.vehicle.AdapterChoice
import com.smsoft.carnavigationhelper.vehicle.VehicleSettings
import java.io.File
import java.io.IOException
import java.security.MessageDigest

/**
 * First settings of a box without a keyboard. The installer (setup-pi.sh of the car box) puts a file of "key = value"
 * lines into the app's no_backup folder as root; the app reads it once at its start, deletes it (it can hold the sync
 * token) and leaves a result without any value. Nothing is exported: only root and the app itself can write there.
 *
 * All or nothing: with one bad line nothing is saved. Settings that are not in the file stay as they are.
 */
object InitialSettings {
    const val FILE_NAME = "initial_settings.conf"

    /** "applied", "refused" or "failed", a space and the SHA-256 of the file; then one line per problem. */
    const val RESULT_NAME = "initial_settings.result"

    private const val MAX_BYTES = 64 * 1024L
    private const val MAX_DEVICE_NAME = 60

    /** [shared] goes to user_prefs, [private] to the file that backups leave out. [errors] never contain a value. */
    class Parsed(
        val shared: List<(MutablePreferences) -> Unit>,
        val private: List<(MutablePreferences) -> Unit>,
        val errors: List<String>,
    )

    private class Refused(message: String) : Exception(message)

    fun parse(text: String): Parsed {
        val shared = ArrayList<(MutablePreferences) -> Unit>()
        val private = ArrayList<(MutablePreferences) -> Unit>()
        val errors = ArrayList<String>()
        val seen = HashSet<String>()
        text.removePrefix("\uFEFF").lines().forEachIndexed { index, raw ->
            val line = raw.trim()
            if (line.isEmpty() || line.startsWith("#")) return@forEachIndexed
            val at = line.indexOf('=')
            // The line itself is not repeated: it could be a token
            if (at <= 0) {
                errors += "line ${index + 1}: not key = value"
                return@forEachIndexed
            }
            val key = line.substring(0, at).trim()
            val value = unquote(line.substring(at + 1).trim())
            try {
                if (!seen.add(key)) throw Refused("given twice")
                val change = change(key, value)
                if (key == "sync_token") private += change else shared += change
            } catch (e: Refused) {
                // An unknown key could be a mangled token line as well, so only a plain name is repeated
                val name = if (Regex("[a-z_]{1,40}").matches(key)) key else "line ${index + 1}"
                errors += "$name: ${e.message}"
            }
        }
        if (errors.isEmpty() && seen.isEmpty()) errors += "no settings in the file"
        return Parsed(shared, private, errors)
    }

    // Quotes keep spaces at the edges (a Wi-Fi name can have them)
    private fun unquote(value: String): String =
        if (value.length >= 2 && value.startsWith('"') && value.endsWith('"')) value.substring(1, value.length - 1) else value

    private fun change(key: String, value: String): (MutablePreferences) -> Unit = when (key) {
        "home" -> position(value, UserPreferencesRepository.HOME_POSITION_LAT, UserPreferencesRepository.HOME_POSITION_LONG)
        "work" -> position(value, UserPreferencesRepository.WORK_POSITION_LAT, UserPreferencesRepository.WORK_POSITION_LONG)
        "vehicle_adapter" -> set(VehicleSettings.ADAPTER_CHOICE, oneOf(value, AdapterChoice.entries.map { it.stored }))
        "nav_language" -> set(UserPreferencesRepository.NAV_LANGUAGE, oneOf(value, NavLanguage.entries.map { it.tag }))
        "gps_source" -> set(UserPreferencesRepository.GPS_SOURCE, oneOf(value, GpsSource.entries.map { it.tag }))
        "colour_mode" -> set(UserPreferencesRepository.COLOUR_MODE, oneOf(value, ColourMode.entries.map { it.tag }))
        "interface_size_percent" -> set(
            UserPreferencesRepository.INTERFACE_SIZE_PERCENT,
            NavLayout.interfacePercent(number(value, NavLayout.INTERFACE_PERCENT_MIN..NavLayout.INTERFACE_PERCENT_MAX)),
        )
        "voice_volume_percent" -> set(
            UserPreferencesRepository.VOICE_VOLUME,
            number(value, UserPreferencesRepository.VOICE_VOLUME_RANGE),
        )
        "map_server_url" -> set(UserPreferencesRepository.MAP_SERVER_URL, address(value))
        "maps_mobile_data" -> set(UserPreferencesRepository.MAPS_MOBILE_DATA, switch(value))
        "ha_device_name" -> set(
            UserPreferencesRepository.HA_DEVICE_NAME,
            value.trim().also { if (it.length > MAX_DEVICE_NAME) throw Refused("longer than $MAX_DEVICE_NAME characters") },
        )
        "sync_url" -> set(UserPreferencesRepository.SYNC_URL, address(value))
        "sync_token" -> {
            if (!AccessKeyRules.isValidSyncToken(value)) throw Refused("only ASCII characters without spaces are allowed")
            set(UserPreferencesRepository.SYNC_TOKEN, value.trim())
        }
        "sync_auto" -> set(UserPreferencesRepository.SYNC_AUTO, switch(value))
        "sync_wifi" -> set(UserPreferencesRepository.SYNC_WIFI, value)
        else -> throw Refused("unknown setting")
    }

    private fun <T : Any> set(key: Preferences.Key<T>, value: T): (MutablePreferences) -> Unit = { it[key] = value }

    private fun position(value: String, lat: Preferences.Key<Double>, long: Preferences.Key<Double>): (MutablePreferences) -> Unit {
        val parts = value.split(',').map { it.trim() }
        val ok = parts.size == 2 && UserPreferencesRepository.isValidValue(lat, parts[0]) &&
            UserPreferencesRepository.isValidValue(long, parts[1])
        if (!ok) throw Refused("needs latitude, longitude such as 48.137, 11.575")
        return {
            it[lat] = parts[0].toDouble()
            it[long] = parts[1].toDouble()
        }
    }

    private fun oneOf(value: String, allowed: List<String>): String =
        if (value in allowed) value else throw Refused("must be one of ${allowed.joinToString(", ")}")

    private fun number(value: String, range: IntRange): Int =
        value.toIntOrNull()?.takeIf { it in range } ?: throw Refused("must be a whole number from ${range.first} to ${range.last}")

    private fun switch(value: String): Boolean = value.toBooleanStrictOrNull() ?: throw Refused("must be true or false")

    private fun address(value: String): String =
        MapServerUrl.normalize(value) ?: throw Refused("must be an http:// or https:// address")

    fun sha256(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it.toInt() and 0xff) }

    /** Takes over the file in [dir], if there is one. Never throws because of the file or the storage. */
    suspend fun importPending(dir: File, shared: DataStore<Preferences>, private: DataStore<Preferences>) {
        val file = File(dir, FILE_NAME)
        val result = File(dir, RESULT_NAME)
        try {
            if (!file.isFile) return
            if (file.length() > MAX_BYTES) {
                AtomicFiles.write(result, "refused -\nthe file is too large\n")
                file.delete()
                return
            }
            val bytes = file.readBytes()
            val sha = sha256(bytes)
            // Already taken over, only the deletion failed: the user may have changed settings since
            if (result.isFile && result.readText().startsWith("applied $sha")) {
                file.delete()
                return
            }
            val parsed = parse(bytes.toString(Charsets.UTF_8))
            val report = if (parsed.errors.isNotEmpty()) {
                "refused $sha\n" + parsed.errors.joinToString("") { "$it\n" }
            } else {
                try {
                    if (parsed.private.isNotEmpty()) private.edit { p -> parsed.private.forEach { it(p) } }
                    if (parsed.shared.isNotEmpty()) shared.edit { p -> parsed.shared.forEach { it(p) } }
                    "applied $sha\n"
                } catch (_: IOException) {
                    "failed $sha\nthe settings could not be written\n"
                }
            }
            AtomicFiles.write(result, report)
            file.delete()
        } catch (_: IOException) {
            // Not readable now: tried again at the next start
        }
    }
}
