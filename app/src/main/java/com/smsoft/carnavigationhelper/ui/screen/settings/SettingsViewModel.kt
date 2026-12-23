package com.smsoft.carnavigationhelper.ui.screen.settings

import androidx.datastore.preferences.core.Preferences
import androidx.lifecycle.ViewModel
import com.smsoft.carnavigationhelper.audio.Equalizer
import com.smsoft.carnavigationhelper.audio.MusicSound
import com.smsoft.carnavigationhelper.audio.MusicSoundRules
import com.smsoft.carnavigationhelper.data.GeoPoint
import com.smsoft.carnavigationhelper.nav.search.OnlineSearchUrl
import com.smsoft.carnavigationhelper.repository.UserPreferencesRepository
import dagger.hilt.android.lifecycle.HiltViewModel
import com.smsoft.carnavigationhelper.nav.AutoZoomConfig
import com.smsoft.carnavigationhelper.nav.NavLanguage
import com.smsoft.carnavigationhelper.nav.Speaker
import com.smsoft.carnavigationhelper.nav.VoiceTestPhrase
import com.smsoft.carnavigationhelper.nav.search.HistoryEntry
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import javax.inject.Inject

@HiltViewModel
class SettingsViewModel @Inject constructor(
    private val userPreferencesRepository: UserPreferencesRepository,
    private val speaker: Speaker,
) : ViewModel() {

    // ---- Voice: volume, test, announce earlier ----

    /** Voice prompt loudness 0..100 (default 100). */
    val voiceVolume: Flow<Int>
        get() = userPreferencesRepository.voiceVolumeFlow

    suspend fun setVoiceVolume(percent: Int) {
        userPreferencesRepository.setVoiceVolume(percent)
        speaker.setVolume(percent)
    }

    /** Speaks a sample sentence in the chosen prompt language at the saved volume. */
    suspend fun testVoice() {
        val language = NavLanguage.fromTag(userPreferencesRepository.navLanguageFlow.first())
        speaker.setVolume(userPreferencesRepository.voiceVolumeFlow.first())
        speaker.setVoiceSelection(userPreferencesRepository.voiceSelectionFlow.first())
        speaker.stop()
        speaker.speak(VoiceTestPhrase.text(language), language)
    }

    /** Engine and voice per language. */
    val voiceSelection: Flow<com.smsoft.carnavigationhelper.nav.VoiceSelection>
        get() = userPreferencesRepository.voiceSelectionFlow

    suspend fun setVoiceEngine(enginePackage: String?) {
        userPreferencesRepository.setVoiceEngine(enginePackage)
        speaker.setVoiceSelection(userPreferencesRepository.voiceSelectionFlow.first())
    }

    suspend fun setVoiceName(language: NavLanguage, voiceName: String?) {
        userPreferencesRepository.setVoiceName(language, voiceName)
        speaker.setVoiceSelection(userPreferencesRepository.voiceSelectionFlow.first())
    }

    /** Speaks the sample sentence with [voiceName] ("" = automatic) through the same path as the prompts. */
    suspend fun previewVoice(language: NavLanguage, voiceName: String) {
        speaker.setVolume(userPreferencesRepository.voiceVolumeFlow.first())
        speaker.setVoiceSelection(userPreferencesRepository.voiceSelectionFlow.first())
        speaker.preview(VoiceTestPhrase.text(language), language, voiceName)
    }

    /** Delay of the audio path in ms (0..3000). */
    val audioLagMs: Flow<Int>
        get() = userPreferencesRepository.audioLagMsFlow

    suspend fun setAudioLagMs(ms: Int) {
        userPreferencesRepository.setAudioLagMs(ms)
        com.smsoft.carnavigationhelper.nav.AudioLag.currentMs = com.smsoft.carnavigationhelper.nav.AudioLag.clamp(ms)
    }

    /** Keep the audio path to the car awake during a navigation or EV trip (default on). */
    val keepPathAwake: Flow<Boolean>
        get() = userPreferencesRepository.keepPathAwakeFlow

    suspend fun setKeepPathAwake(enabled: Boolean) {
        userPreferencesRepository.setKeepPathAwake(enabled)
        // Applies at once: off stops the keep-alive (trip, grace, hold after a prompt); only a prompt that is open keeps its primer
        speaker.setKeepPathAwake(enabled)
    }

    /** Whether the prompts take the audio focus (default: the plan, none next to the own music). */
    val focusMode: Flow<com.smsoft.carnavigationhelper.nav.FocusMode>
        get() = userPreferencesRepository.focusModeFlow

    suspend fun setFocusMode(mode: com.smsoft.carnavigationhelper.nav.FocusMode) {
        userPreferencesRepository.setFocusMode(mode)
        speaker.setFocusMode(mode)
    }

    val guidanceKeepAlive: Flow<Boolean>
        get() = userPreferencesRepository.guidanceKeepAliveFlow

    suspend fun setGuidanceKeepAlive(enabled: Boolean) {
        userPreferencesRepository.setGuidanceKeepAlive(enabled)
        speaker.setGuidanceKeepAlive(enabled)
    }

    /** Test switches of the quiet-prompt experiments (cold start next to music, boost in samples, keep-alive level). */
    val audioTestFlags: Flow<com.smsoft.carnavigationhelper.nav.AudioTestFlags>
        get() = userPreferencesRepository.audioTestFlagsFlow

    suspend fun setAudioTestFlags(flags: com.smsoft.carnavigationhelper.nav.AudioTestFlags) {
        userPreferencesRepository.setAudioTestFlags(flags)
        speaker.setAudioTestFlags(flags)
    }

    /** Parked test: the same test prompt at gaps of 10 s, 30 s, 90 s and 5 min; each one is logged with its fields. */
    suspend fun startParkedTest() {
        val language = NavLanguage.fromTag(userPreferencesRepository.navLanguageFlow.first())
        speaker.setVolume(userPreferencesRepository.voiceVolumeFlow.first())
        speaker.setVoiceSelection(userPreferencesRepository.voiceSelectionFlow.first())
        speaker.startParkedTest(VoiceTestPhrase.text(language), language)
    }

    fun stopParkedTest() = speaker.stopParkedTest()

    /** Extra voice gain in dB (0..12). */
    val voiceGainDb: Flow<Double>
        get() = userPreferencesRepository.voiceGainDbFlow

    suspend fun setVoiceGainDb(db: Double) {
        userPreferencesRepository.setVoiceGainDb(db)
        speaker.setVoiceGainDb(db)
    }

    // ---- Audio: music level during prompts, gain, balance, equaliser ----

    val musicDuckPercent: Flow<Int>
        get() = userPreferencesRepository.musicDuckPercentFlow

    suspend fun setMusicDuckPercent(percent: Int) {
        userPreferencesRepository.setMusicDuckPercent(percent)
    }

    val musicSound: Flow<MusicSound>
        get() = userPreferencesRepository.musicSoundFlow

    val musicBalancePercent: Flow<Int>
        get() = userPreferencesRepository.musicBalancePercentFlow

    suspend fun setMusicGainDb(db: Double) = userPreferencesRepository.setMusicGainDb(db)

    suspend fun setMusicBalance(percent: Int) = userPreferencesRepository.setMusicBalance(percent)

    suspend fun setMusicEqEnabled(enabled: Boolean) = userPreferencesRepository.setMusicEqEnabled(enabled)

    suspend fun setMusicEqBands(bands: List<Double>) = userPreferencesRepository.setMusicEqBands(bands)

    /** Reset: default gain, centre balance, equaliser on and flat. */
    suspend fun resetMusicSound() {
        userPreferencesRepository.setMusicGainDb(MusicSoundRules.DEFAULT_GAIN_DB)
        userPreferencesRepository.setMusicBalance(0)
        userPreferencesRepository.setMusicEqEnabled(true)
        userPreferencesRepository.setMusicEqBands(Equalizer.FLAT)
    }

    // ---- Map: automatic zoom ----

    val autoZoomEnabled: Flow<Boolean>
        get() = userPreferencesRepository.autoZoomFlow.map { it.enabled }

    /** Enabled flag plus range: farZoom (zoomed out, highway) and nearZoom (zoomed in). */
    val autoZoom: Flow<AutoZoomConfig>
        get() = userPreferencesRepository.autoZoomFlow

    suspend fun setAutoZoomEnabled(enabled: Boolean) {
        userPreferencesRepository.setAutoZoomEnabled(enabled)
    }

    suspend fun setAutoZoomRange(farZoom: Double, nearZoom: Double) {
        userPreferencesRepository.setAutoZoomRange(farZoom, nearZoom)
    }

    // ---- Search history ----

    val searchHistory: Flow<List<HistoryEntry>>
        get() = userPreferencesRepository.searchHistoryFlow

    suspend fun clearSearchHistory() {
        userPreferencesRepository.clearSearchHistory()
    }

    val homePosition: Flow<GeoPoint?>
        get() = userPreferencesRepository.homePositionFlow

    val workPosition: Flow<GeoPoint?>
        get() = userPreferencesRepository.workPositionFlow

    suspend fun setHomePosition(lat: Double, long: Double) {
        userPreferencesRepository.setHomePosition(lat, long)
    }

    suspend fun setWorkPosition(lat: Double, long: Double) {
        userPreferencesRepository.setWorkPosition(lat, long)
    }

    val countdownTimerDelay: Flow<Int>
        get() = userPreferencesRepository.countdownTimerDelayFlow


    val navLanguage: Flow<String>
        get() = userPreferencesRepository.navLanguageFlow

    suspend fun setNavLanguage(tag: String) {
        userPreferencesRepository.setNavLanguage(tag)
    }

    val disabledRoadSources: Flow<Set<String>>
        get() = userPreferencesRepository.disabledRoadSourcesFlow

    suspend fun setRoadSourceEnabled(id: String, enabled: Boolean) {
        userPreferencesRepository.setRoadSourceEnabled(id, enabled)
    }

    val roadEventsEnabled: Flow<Boolean>
        get() = userPreferencesRepository.roadEventsEnabledFlow

    val showSpeedLimit: Flow<Boolean>
        get() = userPreferencesRepository.showSpeedLimitFlow

    val routeOptions: Flow<com.smsoft.carnavigationhelper.nav.RouteOptions>
        get() = userPreferencesRepository.routeOptionsFlow

    suspend fun setRouteType(type: com.smsoft.carnavigationhelper.nav.RouteType) = userPreferencesRepository.setRouteType(type)
    suspend fun setRouteAvoidTolls(avoid: Boolean) = userPreferencesRepository.setRouteAvoidTolls(avoid)
    suspend fun setRouteAvoidUnpaved(avoid: Boolean) = userPreferencesRepository.setRouteAvoidUnpaved(avoid)
    suspend fun setRoutePreferNumbered(prefer: Boolean) = userPreferencesRepository.setRoutePreferNumbered(prefer)
    suspend fun setRouteAvoidFerries(avoid: Boolean) = userPreferencesRepository.setRouteAvoidFerries(avoid)
    suspend fun setRouteAvoidMotorways(avoid: Boolean) = userPreferencesRepository.setRouteAvoidMotorways(avoid)

    suspend fun setShowSpeedLimit(enabled: Boolean) {
        userPreferencesRepository.setShowSpeedLimit(enabled)
    }

    val buildings3d: Flow<Boolean>
        get() = userPreferencesRepository.buildings3dFlow

    suspend fun setBuildings3d(enabled: Boolean) {
        userPreferencesRepository.setBuildings3d(enabled)
    }

    val keepScreenOn: Flow<Boolean>
        get() = userPreferencesRepository.keepScreenOnFlow

    suspend fun setKeepScreenOn(enabled: Boolean) {
        userPreferencesRepository.setKeepScreenOn(enabled)
    }

    suspend fun setRoadEventsEnabled(enabled: Boolean) {
        userPreferencesRepository.setRoadEventsEnabled(enabled)
    }

    val onlineSearchEnabled: Flow<Boolean>
        get() = userPreferencesRepository.onlineSearchEnabledFlow

    val onlineSearchUrl: Flow<String>
        get() = userPreferencesRepository.onlineSearchUrlFlow

    suspend fun setOnlineSearchEnabled(enabled: Boolean) {
        userPreferencesRepository.setOnlineSearchEnabled(enabled)
    }

    // False (nothing saved) when the text is not an http:// or https:// address
    suspend fun setOnlineSearchUrl(text: String): Boolean {
        val normalized = OnlineSearchUrl.normalize(text) ?: return false
        userPreferencesRepository.setOnlineSearchUrl(normalized)
        return true
    }

    suspend fun updateField(key: Preferences.Key<out Any>, value: String) {
        if (value.isNotEmpty()) {
            userPreferencesRepository.setValue(key, value)
        }
    }
}