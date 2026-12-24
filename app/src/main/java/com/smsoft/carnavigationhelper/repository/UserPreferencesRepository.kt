package com.smsoft.carnavigationhelper.repository

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.doublePreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import com.smsoft.carnavigationhelper.data.GeoPoint
import com.smsoft.carnavigationhelper.data.sync.SyncBookkeeping
import com.smsoft.carnavigationhelper.audio.Equalizer
import com.smsoft.carnavigationhelper.audio.MusicSound
import com.smsoft.carnavigationhelper.audio.MusicSoundRules
import com.smsoft.carnavigationhelper.nav.AutoZoom
import com.smsoft.carnavigationhelper.nav.RouteOptions
import com.smsoft.carnavigationhelper.nav.RouteType
import com.smsoft.carnavigationhelper.nav.MusicDuck
import com.smsoft.carnavigationhelper.nav.VoiceGain
import com.smsoft.carnavigationhelper.nav.AutoZoomConfig
import com.smsoft.carnavigationhelper.nav.search.HistoryEntry
import com.smsoft.carnavigationhelper.nav.search.SearchHistoryRules
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.Flow
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import java.io.IOException
import javax.inject.Inject
import javax.inject.Singleton

// Settings in user_prefs (backed up), and secrets plus the sync's file records in the private file that backups
// leave out (PrivatePreferences.kt). Callers do not need to know which file a value is in
@Singleton
class UserPreferencesRepository @Inject constructor(
    private val dataStore: DataStore<Preferences>,
    @ApplicationContext context: Context,
) {
    private val privateDataStore: DataStore<Preferences> = context.privateDataStore

    companion object {
        private const val DEFAULT_BUTTON_POSITION_X = 900
        private const val DEFAULT_BUTTON_POSITION_Y = 100
        private val BUTTON_POSITION_X = intPreferencesKey("button_position_x")
        private val BUTTON_POSITION_Y = intPreferencesKey("button_position_y")

        const val DEFAULT_PLAYER_PLAYLIST_PATH = "content://com.android.externalstorage.documents/tree/primary:Music"
        val PLAYER_PLAYLIST_PATH = stringPreferencesKey("player_playlist_path")

        // Home and work are not set by default (null in the flows below); only the user's own values count
        val HOME_POSITION_LAT = doublePreferencesKey("home_position_lat")
        val HOME_POSITION_LONG = doublePreferencesKey("home_position_long")

        val WORK_POSITION_LAT = doublePreferencesKey("work_position_lat")
        val WORK_POSITION_LONG = doublePreferencesKey("work_position_long")

        const val DEFAULT_COUNTDOWN_TIMER_DELAY = 15
        val COUNTDOWN_TIMER_DELAY = intPreferencesKey("countdown_timer_delay")
        val COUNTDOWN_TIMER_DELAY_RANGE = 0..600


        // Same loudness for all tracks (one static gain per track, not compression)
        const val DEFAULT_VOLUME_NORMALIZATION = true
        val VOLUME_NORMALIZATION = booleanPreferencesKey("volume_normalization")

        // Compact "now playing" informer over the map (cover, title, artist)
        const val DEFAULT_SHOW_NOW_PLAYING = true
        val SHOW_NOW_PLAYING = booleanPreferencesKey("show_now_playing")

        // Extra gain in dB on top of the normalisation, or on top of 0 dB when it is off
        const val DEFAULT_PLAYER_GAIN_DB = 0.0
        val PLAYER_GAIN_DB = doublePreferencesKey("player_gain_db")
        val PLAYER_GAIN_DB_RANGE = -12.0..12.0

        // Content sync from the add-on (one way).
        // SYNC_TOKEN, SYNC_TRACKED, SYNC_BOOKKEEPING, SERVER_ENABLED and SERVER_KEY are kept in the private file that
        // backups leave out (PrivatePreferences.MOVED_KEYS), the others in user_prefs
        const val DEFAULT_SYNC_URL = ""
        val SYNC_URL = stringPreferencesKey("sync_url")
        const val DEFAULT_SYNC_TOKEN = ""
        val SYNC_TOKEN = stringPreferencesKey("sync_token")
        const val DEFAULT_SYNC_AUTO = false
        val SYNC_AUTO = booleanPreferencesKey("sync_auto")
        // Synced music may use this share of the storage; the oldest synced files make room for new ones
        const val DEFAULT_SYNC_MAX_PERCENT = 20
        val SYNC_MAX_PERCENT_RANGE = 1..90
        val SYNC_MAX_PERCENT = intPreferencesKey("sync_max_percent")
        // Names of the files the sync added (JSON list). Only these are ever removed by the sync
        val SYNC_TRACKED = stringPreferencesKey("sync_tracked")
        // What the sync remembers between runs besides SYNC_TRACKED (SyncBookkeeping as JSON)
        val SYNC_BOOKKEEPING = stringPreferencesKey("sync_bookkeeping")
        private val bookkeepingJson = Json { ignoreUnknownKeys = true }
        // Automatic sync only runs on this exact Wi-Fi name; empty = any Wi-Fi
        const val DEFAULT_SYNC_WIFI = ""
        val SYNC_WIFI = stringPreferencesKey("sync_wifi_ssid")
        // Second sync server (the car app serves the music folder to another system)
        const val DEFAULT_SERVER_ENABLED = false
        val SERVER_ENABLED = booleanPreferencesKey("server_enabled")
        const val DEFAULT_SERVER_PORT = 47831
        val SERVER_PORT = intPreferencesKey("server_port")
        const val DEFAULT_SERVER_KEY = ""
        val SERVER_KEY = stringPreferencesKey("server_key")

        // Address of the server that hosts the offline map files (http:// or https://), empty = not set
        const val DEFAULT_MAP_SERVER_URL = ""
        val MAP_SERVER_URL = stringPreferencesKey("map_server_url")

        // Region packs download on mobile data too (default off: Wi-Fi / unmetered networks only)
        const val DEFAULT_MAPS_MOBILE_DATA = false
        val MAPS_MOBILE_DATA = booleanPreferencesKey("maps_mobile_data")

        // Regions the Home Assistant owner requested install on mobile data too (default off: Wi-Fi only)
        const val DEFAULT_HA_REGIONS_MOBILE = false
        val HA_REGIONS_MOBILE = booleanPreferencesKey("ha_regions_mobile_data")

        // Name of this device in the Home Assistant regions list (empty = the device model); the id is made once and
        // kept in the private file, so a restored backup never copies the id to another device
        val HA_DEVICE_NAME = stringPreferencesKey("ha_device_name")
        val HA_DEVICE_ID = stringPreferencesKey("ha_device_id")

        // Language of the spoken navigation prompts: "en" or "de" (NavLanguage.tag)
        const val DEFAULT_NAV_LANGUAGE = "en"
        val NAV_LANGUAGE = stringPreferencesKey("nav_language")

        // Optional online address search, used only when the offline search finds nothing (Photon API)
        const val DEFAULT_ONLINE_SEARCH_ENABLED = false
        val ONLINE_SEARCH_ENABLED = booleanPreferencesKey("online_search_enabled")
        const val DEFAULT_ONLINE_SEARCH_URL = "https://photon.komoot.io"
        val ONLINE_SEARCH_URL = stringPreferencesKey("online_search_url")

        // Road events from the Autobahn open API during own navigation, on by default. Only road names are sent
        const val DEFAULT_ROAD_EVENTS_ENABLED = true
        val ROAD_EVENTS_ENABLED = booleanPreferencesKey("road_events_enabled")
        val ROAD_SOURCES_DISABLED = stringPreferencesKey("road_sources_disabled")
        // Bottom bar of the navigation: the arrival clock time (true) or the time left is the big value
        const val DEFAULT_NAV_SHOW_ARRIVAL = true
        val NAV_SHOW_ARRIVAL = booleanPreferencesKey("nav_show_arrival")
        const val DEFAULT_KEEP_SCREEN_ON = true
        val KEEP_SCREEN_ON = booleanPreferencesKey("keep_screen_on_navigating")
        const val DEFAULT_BUILDINGS_3D = true
        const val DEFAULT_SHOW_SPEED_LIMIT = true
        val SHOW_SPEED_LIMIT = booleanPreferencesKey("nav_show_speed_limit")
        /** Old route type key (boolean, true = shorter): only read for the migration, never written or removed. */
        val ROUTE_SHORTEST = booleanPreferencesKey("nav_route_shortest")
        // 2026-12-09: Fastest / Balanced (default) / Shortest, see RouteType.migrate for the old key
        val ROUTE_TYPE = stringPreferencesKey("nav_route_type")
        val ROUTE_AVOID_TOLLS = booleanPreferencesKey("nav_route_avoid_tolls")
        val ROUTE_AVOID_UNPAVED = booleanPreferencesKey("nav_route_avoid_unpaved")
        val ROUTE_AVOID_FERRIES = booleanPreferencesKey("nav_route_avoid_ferries")
        val ROUTE_AVOID_MOTORWAYS = booleanPreferencesKey("nav_route_avoid_motorways")
        val ROUTE_PREFER_NUMBERED = booleanPreferencesKey("nav_route_prefer_numbered")

        /** The route settings of a preferences snapshot, with the defaults and the migration of the old boolean. */
        fun routeOptionsOf(preferences: Preferences): RouteOptions = RouteOptions(
            type = RouteType.migrate(preferences[ROUTE_TYPE], preferences[ROUTE_SHORTEST]),
            avoidTolls = preferences[ROUTE_AVOID_TOLLS] ?: RouteOptions.DEFAULT.avoidTolls,
            avoidUnpaved = preferences[ROUTE_AVOID_UNPAVED] ?: RouteOptions.DEFAULT.avoidUnpaved,
            avoidFerries = preferences[ROUTE_AVOID_FERRIES] ?: RouteOptions.DEFAULT.avoidFerries,
            avoidMotorways = preferences[ROUTE_AVOID_MOTORWAYS] ?: RouteOptions.DEFAULT.avoidMotorways,
            preferNumbered = preferences[ROUTE_PREFER_NUMBERED] ?: RouteOptions.DEFAULT.preferNumbered,
        )
        val BUILDINGS_3D = booleanPreferencesKey("map_buildings_3d")

        // Voice prompt loudness in percent (applied to the speech engine), 100 = unchanged
        const val DEFAULT_VOICE_VOLUME = 100
        val VOICE_VOLUME = intPreferencesKey("voice_volume_percent")
        val VOICE_VOLUME_RANGE = 0..100

        // Extra gain of the voice (LoudnessEnhancer on the speech session), in dB
        val VOICE_GAIN_DB = doublePreferencesKey("voice_gain_db")
        // Delay of the audio path in ms: prompts are spoken this much earlier
        val AUDIO_LAG_MS = intPreferencesKey("audio_lag_ms")
        // The key "prompt_output" ("nav" / "bass") of older versions is not read any more: the prompts always play on the
        // navigation stream. A stored value stays in the file and has no effect
        // Keeps the audio path to the car awake during a navigation or EV trip (an inaudible keep-alive stream)
        const val DEFAULT_KEEP_PATH_AWAKE = true
        val KEEP_PATH_AWAKE = booleanPreferencesKey("keep_audio_path_awake")
        // Whether the prompts take the audio focus: "always", "plan" (default: none next to the own music), "never"
        val FOCUS_MODE = stringPreferencesKey("prompt_focus_mode")
        // Experiment: an inaudible stream on the guidance usage during a trip (off by default)
        val GUIDANCE_KEEP_ALIVE = booleanPreferencesKey("guidance_keep_alive")
        val TEST_SKIP_COLD_NEXT_TO_MUSIC = booleanPreferencesKey("test_skip_cold_next_to_music")
        val TEST_ENHANCER_IN_SAMPLES = booleanPreferencesKey("test_enhancer_in_samples")
        val TEST_KEEP_ALIVE_LOUD = booleanPreferencesKey("test_keep_alive_loud")
        // How much the app's own music is lowered while a prompt is spoken, in percent
        val MUSIC_DUCK_PERCENT = intPreferencesKey("music_duck_level_percent")
        // Sound of the app's own music player: preamp, balance (percent, -100 left .. 100 right) and the equaliser
        val MUSIC_GAIN_DB = doublePreferencesKey("music_sound_gain_db")
        val MUSIC_BALANCE = intPreferencesKey("music_sound_balance")
        val MUSIC_EQ_ENABLED = booleanPreferencesKey("music_eq_enabled")
        val MUSIC_EQ_BANDS = stringPreferencesKey("music_eq_bands")

        // Automatic zoom of the follow camera: zoomed out at highway speed (far), zoomed in when slow or before a turn (near)
        const val DEFAULT_AUTO_ZOOM_ENABLED = true
        val AUTO_ZOOM_ENABLED = booleanPreferencesKey("auto_zoom_enabled")
        val AUTO_ZOOM_FAR = doublePreferencesKey("auto_zoom_far")
        val AUTO_ZOOM_NEAR = doublePreferencesKey("auto_zoom_near")

        // The last chosen destinations (JSON list of HistoryEntry, newest first)
        val SEARCH_HISTORY = stringPreferencesKey("search_history")

        // Number settings are typed as text, only values that parse and are in range may be saved
        fun isValidValue(key: Preferences.Key<out Any>, value: String): Boolean = when (key) {
            HOME_POSITION_LAT, WORK_POSITION_LAT -> value.toDoubleOrNull()?.let { it in -90.0..90.0 } == true
            HOME_POSITION_LONG, WORK_POSITION_LONG -> value.toDoubleOrNull()?.let { it in -180.0..180.0 } == true
            COUNTDOWN_TIMER_DELAY -> value.toIntOrNull()?.let { it in COUNTDOWN_TIMER_DELAY_RANGE } == true
            else -> true
        }
    }

    // A read error falls back to the defaults instead of crashing every collector
    private val preferencesFlow: Flow<Preferences> = dataStore
        .data
        .catch { exception ->
            if (exception is IOException) emit(emptyPreferences()) else throw exception
        }

    // Same for the private file (sync token, server key and switch, the sync's file records)
    private val privatePreferencesFlow: Flow<Preferences> = privateDataStore
        .data
        .catch { exception ->
            if (exception is IOException) emit(emptyPreferences()) else throw exception
        }

    val buttonPositionFlow: Flow<Pair<Int, Int>> = preferencesFlow
        .map { preferences ->
            val x = preferences[BUTTON_POSITION_X] ?: DEFAULT_BUTTON_POSITION_X
            val y = preferences[BUTTON_POSITION_Y] ?: DEFAULT_BUTTON_POSITION_Y
            Pair(x, y)
        }

    val playerPlaylistPathFlow: Flow<String> = preferencesFlow
        .map { preferences ->
            preferences[PLAYER_PLAYLIST_PATH] ?: DEFAULT_PLAYER_PLAYLIST_PATH
        }

    // null = not set (both numbers are needed)
    val homePositionFlow: Flow<GeoPoint?> = preferencesFlow
        .map { preferences ->
            val lat = preferences[HOME_POSITION_LAT]
            val long = preferences[HOME_POSITION_LONG]
            if (lat != null && long != null) GeoPoint(lat, long) else null
        }

    val workPositionFlow: Flow<GeoPoint?> = preferencesFlow
        .map { preferences ->
            val lat = preferences[WORK_POSITION_LAT]
            val long = preferences[WORK_POSITION_LONG]
            if (lat != null && long != null) GeoPoint(lat, long) else null
        }

    suspend fun setHomePosition(lat: Double, long: Double) {
        if (!isValidValue(HOME_POSITION_LAT, lat.toString()) || !isValidValue(HOME_POSITION_LONG, long.toString())) return
        dataStore.edit { preferences ->
            preferences[HOME_POSITION_LAT] = lat
            preferences[HOME_POSITION_LONG] = long
        }
    }

    suspend fun setWorkPosition(lat: Double, long: Double) {
        if (!isValidValue(WORK_POSITION_LAT, lat.toString()) || !isValidValue(WORK_POSITION_LONG, long.toString())) return
        dataStore.edit { preferences ->
            preferences[WORK_POSITION_LAT] = lat
            preferences[WORK_POSITION_LONG] = long
        }
    }

    val countdownTimerDelayFlow: Flow<Int> = preferencesFlow
        .map { preferences ->
            preferences[COUNTDOWN_TIMER_DELAY] ?: DEFAULT_COUNTDOWN_TIMER_DELAY
        }

    val volumeNormalizationFlow: Flow<Boolean> = preferencesFlow
        .map { preferences ->
            preferences[VOLUME_NORMALIZATION] ?: DEFAULT_VOLUME_NORMALIZATION
        }

    val playerGainFlow: Flow<Double> = preferencesFlow
        .map { preferences ->
            preferences[PLAYER_GAIN_DB] ?: DEFAULT_PLAYER_GAIN_DB
        }

    val syncUrlFlow: Flow<String> = preferencesFlow
        .map { preferences ->
            preferences[SYNC_URL] ?: DEFAULT_SYNC_URL
        }

    val mapServerUrlFlow: Flow<String> = preferencesFlow
        .map { preferences -> preferences[MAP_SERVER_URL] ?: DEFAULT_MAP_SERVER_URL }

    val mapsMobileDataFlow: Flow<Boolean> = preferencesFlow
        .map { preferences -> preferences[MAPS_MOBILE_DATA] ?: DEFAULT_MAPS_MOBILE_DATA }

    val haRegionsMobileFlow: Flow<Boolean> = preferencesFlow
        .map { preferences -> preferences[HA_REGIONS_MOBILE] ?: DEFAULT_HA_REGIONS_MOBILE }

    val haDeviceNameFlow: Flow<String> = preferencesFlow
        .map { preferences -> preferences[HA_DEVICE_NAME] ?: "" }

    // Anything but "de" is English
    val navLanguageFlow: Flow<String> = preferencesFlow
        .map { preferences -> if (preferences[NAV_LANGUAGE] == "de") "de" else DEFAULT_NAV_LANGUAGE }

    /** Keep the screen on while the own navigation runs (default on). */
    val keepScreenOnFlow: Flow<Boolean> = preferencesFlow
        .map { preferences -> preferences[KEEP_SCREEN_ON] ?: DEFAULT_KEEP_SCREEN_ON }

    /** 3D buildings on the map (default on). */
    val buildings3dFlow: Flow<Boolean> = preferencesFlow
        .map { preferences -> preferences[BUILDINGS_3D] ?: DEFAULT_BUILDINGS_3D }

    /** Speed limit sign next to the speed badge while navigating (default on). */
    val showSpeedLimitFlow: Flow<Boolean> = preferencesFlow
        .map { preferences -> preferences[SHOW_SPEED_LIMIT] ?: DEFAULT_SHOW_SPEED_LIMIT }

    val showNowPlayingFlow: Flow<Boolean> = preferencesFlow
        .map { preferences -> preferences[SHOW_NOW_PLAYING] ?: DEFAULT_SHOW_NOW_PLAYING }

    suspend fun setShowNowPlaying(enabled: Boolean) {
        dataStore.edit { preferences -> preferences[SHOW_NOW_PLAYING] = enabled }
    }

    /** All route settings; the engine reads the current value at each request. */
    val routeOptionsFlow: Flow<RouteOptions> = preferencesFlow.map { routeOptionsOf(it) }

    suspend fun setRouteType(type: RouteType) {
        dataStore.edit { preferences -> preferences[ROUTE_TYPE] = type.stored }
    }

    suspend fun setRouteAvoidTolls(avoid: Boolean) {
        dataStore.edit { preferences -> preferences[ROUTE_AVOID_TOLLS] = avoid }
    }

    suspend fun setRouteAvoidUnpaved(avoid: Boolean) {
        dataStore.edit { preferences -> preferences[ROUTE_AVOID_UNPAVED] = avoid }
    }

    suspend fun setRouteAvoidFerries(avoid: Boolean) {
        dataStore.edit { preferences -> preferences[ROUTE_AVOID_FERRIES] = avoid }
    }

    suspend fun setRouteAvoidMotorways(avoid: Boolean) {
        dataStore.edit { preferences -> preferences[ROUTE_AVOID_MOTORWAYS] = avoid }
    }

    suspend fun setRoutePreferNumbered(prefer: Boolean) {
        dataStore.edit { preferences -> preferences[ROUTE_PREFER_NUMBERED] = prefer }
    }

    suspend fun setShowSpeedLimit(enabled: Boolean) {
        dataStore.edit { preferences -> preferences[SHOW_SPEED_LIMIT] = enabled }
    }

    suspend fun setBuildings3d(enabled: Boolean) {
        dataStore.edit { preferences -> preferences[BUILDINGS_3D] = enabled }
    }

    val navShowArrivalFlow: Flow<Boolean> = preferencesFlow
        .map { preferences -> preferences[NAV_SHOW_ARRIVAL] ?: DEFAULT_NAV_SHOW_ARRIVAL }

    val roadEventsEnabledFlow: Flow<Boolean> = preferencesFlow
        .map { preferences -> preferences[ROAD_EVENTS_ENABLED] ?: DEFAULT_ROAD_EVENTS_ENABLED }

    /** Ids of the road data sources the user switched off (all are on by default). */
    val disabledRoadSourcesFlow: Flow<Set<String>> = preferencesFlow
        .map { preferences -> preferences[ROAD_SOURCES_DISABLED].orEmpty().split(',').filter { it.isNotBlank() }.toSet() }

    val onlineSearchEnabledFlow: Flow<Boolean> = preferencesFlow
        .map { preferences -> preferences[ONLINE_SEARCH_ENABLED] ?: DEFAULT_ONLINE_SEARCH_ENABLED }

    val onlineSearchUrlFlow: Flow<String> = preferencesFlow
        .map { preferences -> preferences[ONLINE_SEARCH_URL]?.takeIf { it.isNotBlank() } ?: DEFAULT_ONLINE_SEARCH_URL }

    val voiceVolumeFlow: Flow<Int> = preferencesFlow
        .map { preferences -> (preferences[VOICE_VOLUME] ?: DEFAULT_VOICE_VOLUME).coerceIn(VOICE_VOLUME_RANGE) }

    val voiceGainDbFlow: Flow<Double> = preferencesFlow
        .map { preferences -> VoiceGain.clamp(preferences[VOICE_GAIN_DB] ?: VoiceGain.DEFAULT_DB) }

    val musicDuckPercentFlow: Flow<Int> = preferencesFlow
        .map { preferences -> MusicDuck.clamp(preferences[MUSIC_DUCK_PERCENT] ?: MusicDuck.DEFAULT_PERCENT) }

    /** Gain, balance and equaliser of the app's own music player. */
    val musicSoundFlow: Flow<MusicSound> = preferencesFlow
        .map { preferences ->
            MusicSound(
                gainDb = MusicSoundRules.clampGain(preferences[MUSIC_GAIN_DB] ?: MusicSoundRules.DEFAULT_GAIN_DB),
                balance = MusicSoundRules.balanceOf(preferences[MUSIC_BALANCE] ?: 0),
                eqEnabled = preferences[MUSIC_EQ_ENABLED] ?: true,
                bandsDb = Equalizer.decode(preferences[MUSIC_EQ_BANDS]),
            )
        }

    val musicBalancePercentFlow: Flow<Int> = preferencesFlow
        .map { preferences -> MusicSoundRules.clampBalance(preferences[MUSIC_BALANCE] ?: 0) }

    val audioLagMsFlow: Flow<Int> = preferencesFlow
        .map { preferences -> com.smsoft.carnavigationhelper.nav.AudioLag.clamp(preferences[AUDIO_LAG_MS] ?: com.smsoft.carnavigationhelper.nav.AudioLag.DEFAULT_MS) }

    val keepPathAwakeFlow: Flow<Boolean> = preferencesFlow
        .map { preferences -> preferences[KEEP_PATH_AWAKE] ?: DEFAULT_KEEP_PATH_AWAKE }

    suspend fun setKeepPathAwake(enabled: Boolean) {
        dataStore.edit { preferences -> preferences[KEEP_PATH_AWAKE] = enabled }
    }

    val focusModeFlow: Flow<com.smsoft.carnavigationhelper.nav.FocusMode> = preferencesFlow
        .map { preferences -> com.smsoft.carnavigationhelper.nav.FocusMode.fromKey(preferences[FOCUS_MODE]) }

    suspend fun setFocusMode(mode: com.smsoft.carnavigationhelper.nav.FocusMode) {
        dataStore.edit { preferences -> preferences[FOCUS_MODE] = mode.key }
    }

    val guidanceKeepAliveFlow: Flow<Boolean> = preferencesFlow
        .map { preferences -> preferences[GUIDANCE_KEEP_ALIVE] ?: false }

    suspend fun setGuidanceKeepAlive(enabled: Boolean) {
        dataStore.edit { preferences -> preferences[GUIDANCE_KEEP_ALIVE] = enabled }
    }

    /** The test switches of the quiet-prompt experiments (all off by default). */
    val audioTestFlagsFlow: Flow<com.smsoft.carnavigationhelper.nav.AudioTestFlags> = preferencesFlow
        .map { preferences ->
            com.smsoft.carnavigationhelper.nav.AudioTestFlags(
                skipColdNextToMusic = preferences[TEST_SKIP_COLD_NEXT_TO_MUSIC] ?: false,
                enhancerInSamples = preferences[TEST_ENHANCER_IN_SAMPLES] ?: false,
                keepAliveLoud = preferences[TEST_KEEP_ALIVE_LOUD] ?: false,
            )
        }

    suspend fun setAudioTestFlags(flags: com.smsoft.carnavigationhelper.nav.AudioTestFlags) {
        dataStore.edit { preferences ->
            preferences[TEST_SKIP_COLD_NEXT_TO_MUSIC] = flags.skipColdNextToMusic
            preferences[TEST_ENHANCER_IN_SAMPLES] = flags.enhancerInSamples
            preferences[TEST_KEEP_ALIVE_LOUD] = flags.keepAliveLoud
        }
    }

    suspend fun setAudioLagMs(ms: Int) {
        dataStore.edit { preferences -> preferences[AUDIO_LAG_MS] = com.smsoft.carnavigationhelper.nav.AudioLag.clamp(ms) }
    }

    suspend fun setVoiceGainDb(db: Double) {
        dataStore.edit { preferences -> preferences[VOICE_GAIN_DB] = VoiceGain.clamp(db) }
    }

    suspend fun setMusicDuckPercent(percent: Int) {
        dataStore.edit { preferences -> preferences[MUSIC_DUCK_PERCENT] = MusicDuck.clamp(percent) }
    }

    suspend fun setMusicGainDb(db: Double) {
        dataStore.edit { preferences -> preferences[MUSIC_GAIN_DB] = MusicSoundRules.clampGain(db) }
    }

    suspend fun setMusicBalance(percent: Int) {
        dataStore.edit { preferences -> preferences[MUSIC_BALANCE] = MusicSoundRules.clampBalance(percent) }
    }

    suspend fun setMusicEqEnabled(enabled: Boolean) {
        dataStore.edit { preferences -> preferences[MUSIC_EQ_ENABLED] = enabled }
    }

    suspend fun setMusicEqBands(bands: List<Double>) {
        dataStore.edit { preferences -> preferences[MUSIC_EQ_BANDS] = Equalizer.encode(bands) }
    }

    val autoZoomFlow: Flow<AutoZoomConfig> = preferencesFlow
        .map { preferences ->
            AutoZoomConfig(
                enabled = preferences[AUTO_ZOOM_ENABLED] ?: DEFAULT_AUTO_ZOOM_ENABLED,
                farZoom = preferences[AUTO_ZOOM_FAR] ?: AutoZoom.DEFAULT_FAR,
                nearZoom = preferences[AUTO_ZOOM_NEAR] ?: AutoZoom.DEFAULT_NEAR,
            ).sanitized()
        }

    val searchHistoryFlow: Flow<List<HistoryEntry>> = preferencesFlow
        .map { preferences -> SearchHistoryRules.decode(preferences[SEARCH_HISTORY]) }

    suspend fun setVoiceVolume(percent: Int) {
        dataStore.edit { preferences -> preferences[VOICE_VOLUME] = percent.coerceIn(VOICE_VOLUME_RANGE) }
    }

    suspend fun setAutoZoomEnabled(enabled: Boolean) {
        dataStore.edit { preferences -> preferences[AUTO_ZOOM_ENABLED] = enabled }
    }

    /** Saves the zoom range (far = zoomed out, near = zoomed in); out of range or reversed values are corrected. */
    suspend fun setAutoZoomRange(farZoom: Double, nearZoom: Double) {
        val range = AutoZoomConfig(true, farZoom, nearZoom).sanitized()
        dataStore.edit { preferences ->
            preferences[AUTO_ZOOM_FAR] = range.farZoom
            preferences[AUTO_ZOOM_NEAR] = range.nearZoom
        }
    }

    /** Remembers a chosen destination (newest first, deduplicated, at most [SearchHistoryRules.LIMIT]). */
    suspend fun addSearchHistory(entry: HistoryEntry) {
        dataStore.edit { preferences ->
            val list = SearchHistoryRules.add(SearchHistoryRules.decode(preferences[SEARCH_HISTORY]), entry)
            preferences[SEARCH_HISTORY] = SearchHistoryRules.encode(list)
        }
    }

    suspend fun removeSearchHistory(entry: HistoryEntry) {
        dataStore.edit { preferences ->
            val list = SearchHistoryRules.remove(SearchHistoryRules.decode(preferences[SEARCH_HISTORY]), entry)
            preferences[SEARCH_HISTORY] = SearchHistoryRules.encode(list)
        }
    }

    suspend fun clearSearchHistory() {
        dataStore.edit { preferences -> preferences.remove(SEARCH_HISTORY) }
    }

    val syncTokenFlow: Flow<String> = privatePreferencesFlow
        .map { preferences ->
            preferences[SYNC_TOKEN] ?: DEFAULT_SYNC_TOKEN
        }

    val syncAutoFlow: Flow<Boolean> = preferencesFlow
        .map { preferences -> preferences[SYNC_AUTO] ?: DEFAULT_SYNC_AUTO }

    val syncWifiFlow: Flow<String> = preferencesFlow
        .map { preferences -> preferences[SYNC_WIFI] ?: DEFAULT_SYNC_WIFI }

    val serverEnabledFlow: Flow<Boolean> = privatePreferencesFlow
        .map { preferences -> preferences[SERVER_ENABLED] ?: DEFAULT_SERVER_ENABLED }

    val serverPortFlow: Flow<Int> = preferencesFlow
        .map { preferences -> preferences[SERVER_PORT] ?: DEFAULT_SERVER_PORT }

    val serverKeyFlow: Flow<String> = privatePreferencesFlow
        .map { preferences -> preferences[SERVER_KEY] ?: DEFAULT_SERVER_KEY }

    val syncMaxPercentFlow: Flow<Int> = preferencesFlow
        .map { preferences -> preferences[SYNC_MAX_PERCENT] ?: DEFAULT_SYNC_MAX_PERCENT }

    val syncTrackedFlow: Flow<Set<String>> = privatePreferencesFlow
        .map { preferences ->
            val raw = preferences[SYNC_TRACKED] ?: return@map emptySet<String>()
            runCatching { Json.decodeFromString(ListSerializer(String.serializer()), raw) }
                .getOrDefault(emptyList())
                .toSet()
        }

    // A missing or unreadable value means nothing remembered
    val syncBookkeepingFlow: Flow<SyncBookkeeping> = privatePreferencesFlow
        .map { preferences ->
            val raw = preferences[SYNC_BOOKKEEPING] ?: return@map SyncBookkeeping()
            runCatching { bookkeepingJson.decodeFromString(SyncBookkeeping.serializer(), raw) }
                .getOrDefault(SyncBookkeeping())
        }

    suspend fun setSyncBookkeeping(bookkeeping: SyncBookkeeping) {
        privateDataStore.edit { preferences ->
            preferences[SYNC_BOOKKEEPING] = bookkeepingJson.encodeToString(SyncBookkeeping.serializer(), bookkeeping)
        }
    }

    suspend fun setButtonPosition(x: Int, y: Int) {
        dataStore.edit { preferences ->
            preferences[BUTTON_POSITION_X] = x
            preferences[BUTTON_POSITION_Y] = y
        }
    }

    suspend fun setVolumeNormalization(enabled: Boolean) {
        dataStore.edit { preferences ->
            preferences[VOLUME_NORMALIZATION] = enabled
        }
    }

    suspend fun setPlayerGain(gainDb: Double) {
        dataStore.edit { preferences ->
            preferences[PLAYER_GAIN_DB] = gainDb.coerceIn(PLAYER_GAIN_DB_RANGE)
        }
    }

    // A token that can not travel in an HTTP header (AccessKeyRules) is not saved; the stored one stays.
    // Returns false in that case
    suspend fun setSyncSettings(url: String, token: String): Boolean {
        val tokenOk = AccessKeyRules.isValidSyncToken(token)
        dataStore.edit { preferences ->
            preferences[SYNC_URL] = url.trim()
        }
        if (tokenOk) {
            privateDataStore.edit { preferences -> preferences[SYNC_TOKEN] = token.trim() }
        }
        return tokenOk
    }

    // Exactly as the phone lists the network (no trim): the run-time check compares the name exactly, so a name with
    // a space at an edge would never match a trimmed copy
    suspend fun setSyncWifi(ssid: String) {
        dataStore.edit { preferences -> preferences[SYNC_WIFI] = ssid }
    }

    suspend fun setServerEnabled(enabled: Boolean) {
        privateDataStore.edit { preferences -> preferences[SERVER_ENABLED] = enabled }
    }

    // Saves nothing and returns false for a key the server would refuse (AccessKeyRules.isValidServerKey)
    suspend fun setServer(port: Int, key: String): Boolean {
        if (!AccessKeyRules.isValidServerKey(key)) return false
        dataStore.edit { preferences ->
            preferences[SERVER_PORT] = port.coerceIn(1024, 65535)
        }
        privateDataStore.edit { preferences ->
            preferences[SERVER_KEY] = key.trim()
        }
        return true
    }

    // The caller checks the address (MapServerUrl.normalize), an empty text clears it
    suspend fun setMapServerUrl(url: String) {
        dataStore.edit { preferences ->
            preferences[MAP_SERVER_URL] = url.trim()
        }
    }

    suspend fun setMapsMobileData(enabled: Boolean) {
        dataStore.edit { preferences -> preferences[MAPS_MOBILE_DATA] = enabled }
    }

    suspend fun setHaRegionsMobile(enabled: Boolean) {
        dataStore.edit { preferences -> preferences[HA_REGIONS_MOBILE] = enabled }
    }

    suspend fun setHaDeviceName(name: String) {
        dataStore.edit { preferences -> preferences[HA_DEVICE_NAME] = name.trim().take(60) }
    }

    @Volatile
    private var haDeviceIdFallback: String? = null

    // The stable id of this installation: made once (a random UUID) and kept in the private file. Read and write are
    // one atomic edit, so two callers can not make two ids; a file that can not be read never gets a new id written
    // over it (the id of this process is used until the file can be read again)
    suspend fun haDeviceId(): String {
        try {
            var id = ""
            privateDataStore.edit { preferences ->
                val existing = preferences[HA_DEVICE_ID]
                if (existing != null && Regex("^[A-Za-z0-9_-]{8,64}$").matches(existing)) {
                    id = existing
                } else {
                    id = haDeviceIdFallback ?: java.util.UUID.randomUUID().toString()
                    preferences[HA_DEVICE_ID] = id
                }
            }
            return id
        } catch (_: IOException) {
            return haDeviceIdFallback ?: java.util.UUID.randomUUID().toString().also { haDeviceIdFallback = it }
        }
    }

    suspend fun setOnlineSearchEnabled(enabled: Boolean) {
        dataStore.edit { preferences -> preferences[ONLINE_SEARCH_ENABLED] = enabled }
    }

    // The caller checks the address (OnlineSearchUrl.normalize); an empty text restores the default server
    suspend fun setOnlineSearchUrl(url: String) {
        dataStore.edit { preferences ->
            val text = url.trim()
            if (text.isEmpty()) preferences.remove(ONLINE_SEARCH_URL) else preferences[ONLINE_SEARCH_URL] = text
        }
    }

    suspend fun setNavShowArrival(arrival: Boolean) {
        dataStore.edit { preferences -> preferences[NAV_SHOW_ARRIVAL] = arrival }
    }

    suspend fun setKeepScreenOn(enabled: Boolean) {
        dataStore.edit { preferences -> preferences[KEEP_SCREEN_ON] = enabled }
    }

    suspend fun setRoadEventsEnabled(enabled: Boolean) {
        dataStore.edit { preferences -> preferences[ROAD_EVENTS_ENABLED] = enabled }
    }

    suspend fun setRoadSourceEnabled(id: String, enabled: Boolean) {
        dataStore.edit { preferences ->
            val off = preferences[ROAD_SOURCES_DISABLED].orEmpty().split(',').filter { it.isNotBlank() }.toMutableSet()
            if (enabled) off.remove(id) else off.add(id)
            preferences[ROAD_SOURCES_DISABLED] = off.sorted().joinToString(",")
        }
    }

    suspend fun setNavLanguage(tag: String) {
        dataStore.edit { preferences ->
            preferences[NAV_LANGUAGE] = if (tag == "de") "de" else DEFAULT_NAV_LANGUAGE
        }
    }

    suspend fun setSyncMaxPercent(percent: Int) {
        dataStore.edit { preferences ->
            preferences[SYNC_MAX_PERCENT] = percent.coerceIn(SYNC_MAX_PERCENT_RANGE)
        }
    }

    suspend fun setSyncTracked(names: Set<String>) {
        privateDataStore.edit { preferences ->
            preferences[SYNC_TRACKED] = Json.encodeToString(ListSerializer(String.serializer()), names.sorted())
        }
    }

    suspend fun setAutoSync(enabled: Boolean) {
        dataStore.edit { preferences ->
            preferences[SYNC_AUTO] = enabled
        }
    }

    suspend fun setValue(key: Preferences.Key<out Any>, value: String) {
        // Half-typed or out of range numbers are ignored, so toDouble()/toInt() below can not fail
        if (!isValidValue(key, value)) return
        dataStore.edit { preferences ->
            when (key) {
                HOME_POSITION_LAT -> {
                    preferences[HOME_POSITION_LAT] = value.toDouble()
                }
                HOME_POSITION_LONG -> {
                    preferences[HOME_POSITION_LONG] = value.toDouble()
                }
                WORK_POSITION_LAT -> {
                    preferences[WORK_POSITION_LAT] = value.toDouble()
                }
                WORK_POSITION_LONG -> {
                    preferences[WORK_POSITION_LONG] = value.toDouble()
                }
                COUNTDOWN_TIMER_DELAY -> {
                    preferences[COUNTDOWN_TIMER_DELAY] = value.toInt()
                }
                PLAYER_PLAYLIST_PATH -> {
                    preferences[PLAYER_PLAYLIST_PATH] = value
                }
            }
        }
    }

    private val INTERFACE_SIZE_PERCENT = intPreferencesKey("interface_size_percent")

    /** Setting "Interface size" in percent (85 to 150, default 100): scales everything over the map and the map labels. */
    val interfaceSizeFlow: Flow<Int> = preferencesFlow.map { preferences ->
        com.smsoft.carnavigationhelper.nav.NavLayout.interfacePercent(
            preferences[INTERFACE_SIZE_PERCENT] ?: com.smsoft.carnavigationhelper.nav.NavLayout.INTERFACE_PERCENT_DEFAULT,
        )
    }

    suspend fun setInterfaceSize(percent: Int) {
        dataStore.edit { preferences ->
            preferences[INTERFACE_SIZE_PERCENT] = com.smsoft.carnavigationhelper.nav.NavLayout.interfacePercent(percent)
        }
    }

    private val GPS_SOURCE = stringPreferencesKey("gps_source")

    /** Setting "GPS source": the car position (default) or the BN-220. Only has an effect with a detected BN-220. */
    val gpsSourceFlow: Flow<com.smsoft.carnavigationhelper.nav.GpsSource> = preferencesFlow.map { preferences ->
        com.smsoft.carnavigationhelper.nav.GpsSource.fromTag(preferences[GPS_SOURCE])
    }

    suspend fun setGpsSource(source: com.smsoft.carnavigationhelper.nav.GpsSource) {
        dataStore.edit { preferences -> preferences[GPS_SOURCE] = source.tag }
    }

    private val COLOUR_MODE = stringPreferencesKey("colour_mode")

    /** Setting "Map and interface colours": "auto" (by the sun at the position, default), "day" or "night". */
    val colourModeFlow: Flow<String> = preferencesFlow.map { preferences ->
        com.smsoft.carnavigationhelper.nav.ColourMode.fromTag(preferences[COLOUR_MODE]).tag
    }

    suspend fun setColourMode(tag: String) {
        dataStore.edit { preferences ->
            preferences[COLOUR_MODE] = com.smsoft.carnavigationhelper.nav.ColourMode.fromTag(tag).tag
        }
    }

    private val REGIONS_BATTERY_NOTICE_DONE = booleanPreferencesKey("regions_battery_notice_done")

    /** The notice "Keep the box awake while installing" in the Regions screen was answered (shown once). */
    val regionsBatteryNoticeDoneFlow: Flow<Boolean> = preferencesFlow.map { preferences ->
        preferences[REGIONS_BATTERY_NOTICE_DONE] ?: false
    }

    suspend fun setRegionsBatteryNoticeDone(done: Boolean) {
        dataStore.edit { preferences -> preferences[REGIONS_BATTERY_NOTICE_DONE] = done }
    }

    // When the weekly check of the downloaded regions last reached the add-on (0 = never); see WeeklyUpdateCheck
    private val REGIONS_UPDATE_CHECK_MS = longPreferencesKey("regions_update_check_ms")

    val regionsUpdateCheckMsFlow: Flow<Long> = preferencesFlow.map { preferences ->
        preferences[REGIONS_UPDATE_CHECK_MS] ?: 0L
    }

    suspend fun setRegionsUpdateCheckMs(ms: Long) {
        dataStore.edit { preferences -> preferences[REGIONS_UPDATE_CHECK_MS] = ms }
    }

    // The same weekly gate for the app's own data files (charger databases); see ResourceUpdater
    private val RESOURCES_UPDATE_CHECK_MS = longPreferencesKey("resources_update_check_ms")

    val resourcesUpdateCheckMsFlow: Flow<Long> = preferencesFlow.map { preferences ->
        preferences[RESOURCES_UPDATE_CHECK_MS] ?: 0L
    }

    suspend fun setResourcesUpdateCheckMs(ms: Long) {
        dataStore.edit { preferences -> preferences[RESOURCES_UPDATE_CHECK_MS] = ms }
    }

    // Charger database files that wait for the user's download button, as "count:bytes" ("" = none)
    private val RESOURCES_PENDING = stringPreferencesKey("resources_pending")

    val resourcesPendingFlow: Flow<String> = preferencesFlow.map { preferences ->
        preferences[RESOURCES_PENDING] ?: ""
    }

    suspend fun setResourcesPending(value: String) {
        dataStore.edit { preferences -> preferences[RESOURCES_PENDING] = value }
    }

    // The first download of the charger databases was started and is not complete yet
    private val RESOURCES_FIRST_UNFINISHED = booleanPreferencesKey("resources_first_unfinished")

    val resourcesFirstUnfinishedFlow: Flow<Boolean> = preferencesFlow.map { preferences ->
        preferences[RESOURCES_FIRST_UNFINISHED] ?: false
    }

    suspend fun setResourcesFirstUnfinished(value: Boolean) {
        dataStore.edit { preferences -> preferences[RESOURCES_FIRST_UNFINISHED] = value }
    }

    // ---- Voice choice: engine and voice per language ----

    private val VOICE_ENGINE = stringPreferencesKey("voice_engine")
    private val VOICE_NAME_EN = stringPreferencesKey("voice_name_en")
    private val VOICE_NAME_DE = stringPreferencesKey("voice_name_de")

    /** Engine package (null = system default), voice per language (null = automatic, the best one). */
    val voiceSelectionFlow: Flow<com.smsoft.carnavigationhelper.nav.VoiceSelection> = preferencesFlow.map { preferences ->
        com.smsoft.carnavigationhelper.nav.VoiceSelection(
            engine = preferences[VOICE_ENGINE]?.takeIf { it.isNotBlank() },
            voiceEnglish = preferences[VOICE_NAME_EN]?.takeIf { it.isNotBlank() },
            voiceGerman = preferences[VOICE_NAME_DE]?.takeIf { it.isNotBlank() },
        )
    }

    /** Another engine has other voices: the voice choices go back to automatic. */
    suspend fun setVoiceEngine(enginePackage: String?) {
        dataStore.edit { preferences ->
            if (enginePackage.isNullOrBlank()) preferences.remove(VOICE_ENGINE) else preferences[VOICE_ENGINE] = enginePackage
            preferences.remove(VOICE_NAME_EN)
            preferences.remove(VOICE_NAME_DE)
        }
    }

    /** [voiceName] null or blank = automatic. */
    suspend fun setVoiceName(language: com.smsoft.carnavigationhelper.nav.NavLanguage, voiceName: String?) {
        val key = when (language) {
            com.smsoft.carnavigationhelper.nav.NavLanguage.ENGLISH -> VOICE_NAME_EN
            com.smsoft.carnavigationhelper.nav.NavLanguage.GERMAN -> VOICE_NAME_DE
        }
        dataStore.edit { preferences ->
            if (voiceName.isNullOrBlank()) preferences.remove(key) else preferences[key] = voiceName
        }
    }


    // Shuffle of the music player (the shuffle button, notification and car controls). Off by default
    private val musicShuffleKey = booleanPreferencesKey("music_shuffle")

    val musicShuffleFlow: Flow<Boolean> = preferencesFlow.map { preferences ->
        com.un4seen.bass.ShuffleSetting.fromStored(preferences[musicShuffleKey])
    }

    suspend fun setMusicShuffle(enabled: Boolean) {
        dataStore.edit { preferences -> preferences[musicShuffleKey] = enabled }
    }
}
