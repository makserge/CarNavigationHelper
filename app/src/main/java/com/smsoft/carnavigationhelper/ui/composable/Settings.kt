package com.smsoft.carnavigationhelper.ui.composable

import android.Manifest
import android.annotation.SuppressLint
import android.content.ActivityNotFoundException
import android.content.pm.PackageManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.widthIn
import com.google.android.gms.location.CurrentLocationRequest
import com.google.android.gms.location.LocationServices
import com.google.android.gms.location.Priority
import com.smsoft.carnavigationhelper.ui.screen.main.LOCATION_REQUEST_DURATION_MS
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Switch
import androidx.compose.ui.focus.onFocusChanged
import com.smsoft.carnavigationhelper.nav.search.OnlineSearchUrl
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.datastore.preferences.core.Preferences
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.smsoft.carnavigationhelper.R
import com.smsoft.carnavigationhelper.data.GeoPoint
import com.smsoft.carnavigationhelper.nav.AndroidSpeaker
import com.smsoft.carnavigationhelper.nav.NavLanguage
import com.smsoft.carnavigationhelper.repository.UserPreferencesRepository.Companion.COUNTDOWN_TIMER_DELAY
import com.smsoft.carnavigationhelper.repository.UserPreferencesRepository.Companion.HOME_POSITION_LAT
import com.smsoft.carnavigationhelper.repository.UserPreferencesRepository.Companion.HOME_POSITION_LONG
import com.smsoft.carnavigationhelper.repository.UserPreferencesRepository.Companion.WORK_POSITION_LAT
import com.smsoft.carnavigationhelper.repository.UserPreferencesRepository.Companion.WORK_POSITION_LONG
import com.smsoft.carnavigationhelper.repository.UserPreferencesRepository.Companion.isValidValue
import com.smsoft.carnavigationhelper.ui.screen.settings.SettingsViewModel
import androidx.compose.material.icons.automirrored.filled.VolumeUp
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Slider
import com.smsoft.carnavigationhelper.nav.AutoZoom
import com.smsoft.carnavigationhelper.nav.AutoZoomConfig
import com.smsoft.carnavigationhelper.ui.screen.settings.SettingsTabs
import kotlinx.coroutines.launch

/** Tab "Navigation": countdown, screen, home and work, online search, recent destinations. */
@Composable
fun NavigationSettingsTab(viewModel: SettingsViewModel) {
    val scope = rememberCoroutineScope()

    // null until the stored values are loaded, the number fields show them until the user types
    val homePosition by viewModel.homePosition.collectAsStateWithLifecycle<GeoPoint?>(
        initialValue = null
    )
    val workPosition by viewModel.workPosition.collectAsStateWithLifecycle<GeoPoint?>(
        initialValue = null
    )
    val countdownTimerDelay by viewModel.countdownTimerDelay.collectAsStateWithLifecycle<Int?>(
        initialValue = null
    )
    var fillCount by rememberSaveable { mutableIntStateOf(0) }

    NumberField(
        label = stringResource(R.string.countdown_timer),
        storedValue = countdownTimerDelay?.toString(),
        prefKey = COUNTDOWN_TIMER_DELAY,
        keyboardType = KeyboardType.Number,
        onValueChange = {
            scope.launch {
                viewModel.updateField(COUNTDOWN_TIMER_DELAY, it)
            }
        },
    )
    KeepScreenOnSection(viewModel)

    SettingsHeader(stringResource(R.string.settings_home_work_title))
    @Composable
    fun CoordinatePair(
        latLabel: String, latValue: String?, latKey: Preferences.Key<out Any>,
        longLabel: String, longValue: String?, longKey: Preferences.Key<out Any>,
        isHome: Boolean,
    ) {
        @Composable
        fun field(label: String, value: String?, prefKey: Preferences.Key<out Any>, modifier: Modifier) {
            // Own saved state per field. A new fill count drops typed text
            key(prefKey.name, fillCount) {
                NumberField(
                    label = label,
                    storedValue = value,
                    prefKey = prefKey,
                    keyboardType = KeyboardType.Decimal,
                    modifier = modifier,
                    onValueChange = { scope.launch { viewModel.updateField(prefKey, it) } },
                )
            }
        }
        // Latitude and longitude side by side on every screen (a coordinate is short)
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(16.dp)) {
            field(latLabel, latValue, latKey, Modifier.weight(1f))
            field(longLabel, longValue, longKey, Modifier.weight(1f))
        }
        ActionButtons {
            UseCurrentLocationButton(
                label = stringResource(if (isHome) R.string.use_current_location_home else R.string.use_current_location_work),
                onFix = { lat, long ->
                    scope.launch {
                        if (isHome) viewModel.setHomePosition(lat, long) else viewModel.setWorkPosition(lat, long)
                        fillCount++
                    }
                },
            )
        }
    }
    CoordinatePair(
        stringResource(R.string.home_lat), homePosition?.latitude?.toString(), HOME_POSITION_LAT,
        stringResource(R.string.home_long), homePosition?.longitude?.toString(), HOME_POSITION_LONG,
        isHome = true,
    )
    CoordinatePair(
        stringResource(R.string.work_lat), workPosition?.latitude?.toString(), WORK_POSITION_LAT,
        stringResource(R.string.work_long), workPosition?.longitude?.toString(), WORK_POSITION_LONG,
        isHome = false,
    )
    if (homePosition == null || workPosition == null) {
        StatusLine(stringResource(R.string.home_work_not_set), SettingsTone.Notice)
    }
    GpsSourceSetting()
    OnlineSearchSection(viewModel)
    SearchHistorySection(viewModel)
}

/**
 * Tab "Voice & audio" in four sections: music sound, voice prompts (language, voice, volume, gain, test, music level),
 * advanced audio (delay, output, keep awake) and diagnostics. The order is fixed here, each section body lives in its
 * own composable.
 */
@Composable
fun VoiceSettingsTab(viewModel: SettingsViewModel) {
    MusicSoundSection(viewModel)
    SettingsHeader(stringResource(R.string.settings_voice_prompts_title))
    VoiceLanguageSection(viewModel)
    VoiceChoiceSection(viewModel)
    VoiceVolumeSection(viewModel)
    VoiceGainSection(viewModel)
    VoiceTestButton(viewModel)
    MusicDuckSection(viewModel)
    SettingsHeader(stringResource(R.string.settings_audio_advanced_title))
    AudioLagSection(viewModel)
    KeepPathAwakeSection(viewModel)
    AudioTestSection(viewModel)
    AudioDiagnosticsSection()
}

/** Tab "Map": automatic zoom with its range, 3D buildings, speed limit sign, route type. */
@Composable
fun MapSettingsTab(viewModel: SettingsViewModel) {
    AutoZoomSection(viewModel)
    SettingsHeader(stringResource(R.string.settings_map_display_title))
    Buildings3dSection(viewModel)
    SpeedLimitSection(viewModel)
    SettingsHeader(stringResource(R.string.settings_route_title))
    RouteTypeSection(viewModel)
}

/** Tab "Road events": the switch with what is sent, then one switch per regional source. */
@Composable
fun RoadEventsSettingsTab(viewModel: SettingsViewModel) {
    RoadEventsSection(viewModel)
}

// Loudness of the prompts 0..100 % in steps of 5
@Composable
private fun VoiceVolumeSection(viewModel: SettingsViewModel) {
    val scope = rememberCoroutineScope()
    val stored by viewModel.voiceVolume.collectAsStateWithLifecycle(initialValue = 100)
    // The slider position while the finger is down, null otherwise
    var dragged by remember { mutableStateOf<Float?>(null) }
    val shown = Math.round(dragged ?: stored.toFloat())
    SliderRow(
        title = stringResource(R.string.voice_volume_title),
        valueText = stringResource(R.string.voice_volume_value, shown),
        value = shown.toFloat(),
        range = 0f..100f,
        steps = 19,
        onValueChange = { dragged = it },
        onValueChangeFinished = {
            val value = dragged
            if (value != null) scope.launch { viewModel.setVoiceVolume(Math.round(value)); dragged = null }
        },
    )
}

// The button that speaks a sample prompt with the current language and volume
@Composable
private fun VoiceTestButton(viewModel: SettingsViewModel) {
    val scope = rememberCoroutineScope()
    ActionButtons {
        SettingsButton(
            text = stringResource(R.string.voice_test),
            icon = Icons.AutoMirrored.Filled.VolumeUp,
            onClick = { scope.launch { viewModel.testVoice() } },
        )
    }
}

// Automatic zoom: the switch and the two ends of the range (kept 0.5 apart by the repository)
@Composable
private fun AutoZoomSection(viewModel: SettingsViewModel) {
    val scope = rememberCoroutineScope()
    val config by viewModel.autoZoom.collectAsStateWithLifecycle(initialValue = AutoZoomConfig())
    var far by remember { mutableStateOf<Float?>(null) }
    var near by remember { mutableStateOf<Float?>(null) }
    val farShown = SettingsTabs.snapZoom(far ?: config.farZoom.toFloat())
    val nearShown = SettingsTabs.snapZoom(near ?: config.nearZoom.toFloat())
    SwitchRow(
        title = stringResource(R.string.auto_zoom_title),
        description = stringResource(R.string.auto_zoom_description),
        checked = config.enabled,
        onChange = { scope.launch { viewModel.setAutoZoomEnabled(it) } },
    )
    SliderRow(
        title = stringResource(R.string.auto_zoom_far_title),
        description = stringResource(R.string.auto_zoom_far_description),
        valueText = formatZoom(farShown),
        value = farShown.toFloat(),
        range = AutoZoom.FAR_RANGE.start.toFloat()..AutoZoom.FAR_RANGE.endInclusive.toFloat(),
        steps = SettingsTabs.zoomSteps(AutoZoom.FAR_RANGE.start, AutoZoom.FAR_RANGE.endInclusive),
        enabled = config.enabled,
        onValueChange = { far = it },
        onValueChangeFinished = {
            val value = far
            if (value != null) scope.launch {
                viewModel.setAutoZoomRange(SettingsTabs.snapZoom(value), config.nearZoom)
                far = null
            }
        },
    )
    SliderRow(
        title = stringResource(R.string.auto_zoom_near_title),
        description = stringResource(R.string.auto_zoom_near_description),
        valueText = formatZoom(nearShown),
        value = nearShown.toFloat(),
        range = AutoZoom.NEAR_RANGE.start.toFloat()..AutoZoom.NEAR_RANGE.endInclusive.toFloat(),
        steps = SettingsTabs.zoomSteps(AutoZoom.NEAR_RANGE.start, AutoZoom.NEAR_RANGE.endInclusive),
        enabled = config.enabled,
        onValueChange = { near = it },
        onValueChangeFinished = {
            val value = near
            if (value != null) scope.launch {
                viewModel.setAutoZoomRange(config.farZoom, SettingsTabs.snapZoom(value))
                near = null
            }
        },
    )
}

private fun formatZoom(zoom: Double): String = "%.1f".format(java.util.Locale.getDefault(), zoom)

// Recent destinations of the search: how many are stored, and the button that removes them all
@Composable
private fun SearchHistorySection(viewModel: SettingsViewModel) {
    val scope = rememberCoroutineScope()
    val history by viewModel.searchHistory.collectAsStateWithLifecycle(initialValue = emptyList())
    SettingsHeader(stringResource(R.string.search_history_title))
    StatusLine(stringResource(R.string.search_history_count, history.size))
    ActionButtons {
        SettingsButton(
            text = stringResource(R.string.search_history_clear),
            icon = Icons.Default.Delete,
            enabled = history.isNotEmpty(),
            onClick = { scope.launch { viewModel.clearSearchHistory() } },
        )
    }
}

// Sets home or work from one fresh GPS fix (the last known one when no fix arrives in time). Asks for the
// location permission first; without it a message is shown and nothing is saved
@SuppressLint("MissingPermission")
@Composable
private fun UseCurrentLocationButton(label: String, onFix: (Double, Double) -> Unit) {
    val context = LocalContext.current
    var busy by remember { mutableStateOf(false) }
    fun locate() {
        busy = true
        val client = LocationServices.getFusedLocationProviderClient(context)
        val request = CurrentLocationRequest.Builder()
            .setPriority(Priority.PRIORITY_HIGH_ACCURACY)
            .setDurationMillis(LOCATION_REQUEST_DURATION_MS)
            .build()
        fun done(location: android.location.Location?) {
            busy = false
            if (location != null) {
                onFix(location.latitude, location.longitude)
            } else {
                android.widget.Toast.makeText(context, R.string.location_unavailable, android.widget.Toast.LENGTH_LONG).show()
            }
        }
        try {
            client.getCurrentLocation(request, null).addOnCompleteListener { task ->
                val current = if (task.isSuccessful) task.result else null
                if (current != null) {
                    done(current)
                } else {
                    client.lastLocation
                        .addOnSuccessListener { done(it) }
                        .addOnFailureListener { done(null) }
                }
            }
        } catch (_: SecurityException) {
            done(null)
        }
    }
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) {
            locate()
        } else {
            android.widget.Toast.makeText(context, R.string.location_permission_needed, android.widget.Toast.LENGTH_LONG).show()
        }
    }
    SettingsButton(
        text = label,
        enabled = !busy,
        onClick = {
            val granted = context.checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) ==
                PackageManager.PERMISSION_GRANTED
            if (granted) locate() else launcher.launch(Manifest.permission.ACCESS_FINE_LOCATION)
        },
    )
}

@Composable
private fun NumberField(
    label: String,
    storedValue: String?,
    prefKey: Preferences.Key<out Any>,
    keyboardType: KeyboardType,
    onValueChange: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    // Only the typed text is kept here, the stored value is shown until the user types. Showing the
    // stored value while typing would reformat it ("48" -> "48.0"). The repository saves only valid values
    var text by rememberSaveable { mutableStateOf<String?>(null) }
    val typed = text
    SettingsTextField(
        modifier = modifier,
        value = typed ?: storedValue ?: "",
        onValueChange = {
            text = it
            onValueChange(it)
        },
        label = label,
        isError = typed != null && !isValidValue(prefKey, typed),
        keyboardOptions = KeyboardOptions(keyboardType = keyboardType),
    )
}

// Opt-in online fallback of the address search. The address is saved when the field loses focus
@Composable
private fun OnlineSearchSection(viewModel: SettingsViewModel) {
    val scope = rememberCoroutineScope()
    val enabled by viewModel.onlineSearchEnabled.collectAsStateWithLifecycle(initialValue = false)
    val stored by viewModel.onlineSearchUrl.collectAsStateWithLifecycle(initialValue = "")
    var text by rememberSaveable { mutableStateOf<String?>(null) }
    var hadFocus by remember { mutableStateOf(false) }
    val typed = text
    val invalid = typed != null && OnlineSearchUrl.normalize(typed) == null
    SettingsHeader(stringResource(R.string.online_search_title))
    SwitchRow(
        title = stringResource(R.string.online_search_switch),
        description = stringResource(R.string.online_search_privacy),
        checked = enabled,
        onChange = { scope.launch { viewModel.setOnlineSearchEnabled(it) } },
    )
    SettingsTextField(
        modifier = Modifier.onFocusChanged { focus ->
            if (hadFocus && !focus.isFocused) {
                val current = text
                if (current != null) scope.launch { if (viewModel.setOnlineSearchUrl(current)) text = null }
            }
            hadFocus = focus.isFocused
        },
        value = typed ?: stored,
        onValueChange = { text = it },
        label = stringResource(R.string.online_search_url_label),
        isError = invalid,
        supportingText = if (invalid) stringResource(R.string.online_search_invalid) else null,
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
    )
}

// Language of the voice prompts (English or German) with a hint and an install button when the phone has no offline
// voice for it. The check runs again each time the screen is shown again, e.g. after the voice was installed
@Composable
private fun VoiceLanguageSection(viewModel: SettingsViewModel) {
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    val language = NavLanguage.fromTag(
        viewModel.navLanguage.collectAsStateWithLifecycle(initialValue = NavLanguage.ENGLISH.tag).value
    )
    var resumes by remember { mutableIntStateOf(0) }
    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) resumes++
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }
    val speaker = remember(resumes) { AndroidSpeaker(context) }
    DisposableEffect(speaker) { onDispose { speaker.release() } }
    // null while the engine is starting
    var voiceAvailable by remember(speaker, language) { mutableStateOf<Boolean?>(null) }
    DisposableEffect(speaker, language) {
        speaker.whenReady { voiceAvailable = speaker.isVoiceAvailable(language) }
        onDispose { }
    }

    val english = stringResource(R.string.voice_language_english)
    val german = stringResource(R.string.voice_language_german)
    Text(
        modifier = Modifier.padding(top = SettingsDimens.RowGap),
        text = stringResource(R.string.voice_language),
        style = MaterialTheme.typography.bodyLarge,
    )
    ChoiceChips(
        options = listOf(NavLanguage.ENGLISH, NavLanguage.GERMAN),
        selected = language,
        label = { if (it == NavLanguage.GERMAN) german else english },
        onSelect = { scope.launch { viewModel.setNavLanguage(it.tag) } },
    )
    if (voiceAvailable == false) {
        StatusLine(stringResource(R.string.voice_missing), SettingsTone.Notice)
        ActionButtons {
            SettingsButton(
                text = stringResource(R.string.voice_install),
                primary = true,
                onClick = {
                    try {
                        context.startActivity(speaker.installVoiceIntent())
                    } catch (_: ActivityNotFoundException) {
                        android.widget.Toast.makeText(context, R.string.voice_install_failed, android.widget.Toast.LENGTH_LONG).show()
                    }
                },
            )
        }
    }
}

// 3D buildings on the map (turn off on weak devices)
@Composable
private fun Buildings3dSection(viewModel: SettingsViewModel) {
    val scope = rememberCoroutineScope()
    val enabled by viewModel.buildings3d.collectAsStateWithLifecycle(initialValue = true)
    SwitchRow(
        title = stringResource(R.string.settings_buildings_3d),
        checked = enabled,
        onChange = { scope.launch { viewModel.setBuildings3d(it) } },
    )
}

// Fastest / Balanced (default) / Shortest, then toll, field road, ferry and motorway switches; the heading "Route" is the label
@Composable
private fun RouteTypeSection(viewModel: SettingsViewModel) {
    val scope = rememberCoroutineScope()
    val options by viewModel.routeOptions.collectAsStateWithLifecycle(initialValue = com.smsoft.carnavigationhelper.nav.RouteOptions.DEFAULT)
    val fastest = stringResource(R.string.settings_route_fastest)
    val balanced = stringResource(R.string.settings_route_balanced)
    val shortest = stringResource(R.string.settings_route_shortest)
    ChoiceChips(
        options = com.smsoft.carnavigationhelper.nav.RouteType.entries,
        selected = options.type,
        label = {
            when (it) {
                com.smsoft.carnavigationhelper.nav.RouteType.FASTEST -> fastest
                com.smsoft.carnavigationhelper.nav.RouteType.BALANCED -> balanced
                com.smsoft.carnavigationhelper.nav.RouteType.SHORTEST -> shortest
            }
        },
        onSelect = { scope.launch { viewModel.setRouteType(it) } },
    )
    SwitchRow(
        title = stringResource(R.string.settings_route_avoid_tolls),
        description = stringResource(R.string.settings_route_avoid_tolls_hint),
        checked = options.avoidTolls,
        onChange = { scope.launch { viewModel.setRouteAvoidTolls(it) } },
    )
    SwitchRow(
        title = stringResource(R.string.settings_route_avoid_unpaved),
        checked = options.avoidUnpaved,
        onChange = { scope.launch { viewModel.setRouteAvoidUnpaved(it) } },
    )
    // Not used for the route type Shortest (RouteOptions.refinesNumbered): shown switched off and locked there
    SwitchRow(
        title = stringResource(R.string.settings_route_prefer_numbered),
        description = stringResource(R.string.settings_route_prefer_numbered_hint),
        checked = options.refinesNumbered,
        onChange = { scope.launch { viewModel.setRoutePreferNumbered(it) } },
        enabled = options.type != com.smsoft.carnavigationhelper.nav.RouteType.SHORTEST,
    )
    SwitchRow(
        title = stringResource(R.string.settings_route_avoid_ferries),
        checked = options.avoidFerries,
        onChange = { scope.launch { viewModel.setRouteAvoidFerries(it) } },
    )
    SwitchRow(
        title = stringResource(R.string.settings_route_avoid_motorways),
        checked = options.avoidMotorways,
        onChange = { scope.launch { viewModel.setRouteAvoidMotorways(it) } },
    )
}

// Speed limit sign next to the speed badge
@Composable
private fun SpeedLimitSection(viewModel: SettingsViewModel) {
    val scope = rememberCoroutineScope()
    val enabled by viewModel.showSpeedLimit.collectAsStateWithLifecycle(initialValue = true)
    SwitchRow(
        title = stringResource(R.string.settings_show_speed_limit),
        checked = enabled,
        onChange = { scope.launch { viewModel.setShowSpeedLimit(it) } },
    )
}

// Keep the screen on while the own navigation runs
@Composable
private fun KeepScreenOnSection(viewModel: SettingsViewModel) {
    val scope = rememberCoroutineScope()
    val enabled by viewModel.keepScreenOn.collectAsStateWithLifecycle(initialValue = true)
    SwitchRow(
        title = stringResource(R.string.settings_keep_screen_on),
        checked = enabled,
        onChange = { scope.launch { viewModel.setKeepScreenOn(it) } },
    )
}

// Road events (roadworks, warnings, closures) from the Autobahn open API during own navigation
@Composable
private fun RoadEventsSection(viewModel: SettingsViewModel) {
    val scope = rememberCoroutineScope()
    val enabled by viewModel.roadEventsEnabled.collectAsStateWithLifecycle(initialValue = true)
    // No heading: the tab title and the switch say the same
    SwitchRow(
        title = stringResource(R.string.road_events_switch),
        description = stringResource(R.string.road_events_privacy),
        checked = enabled,
        onChange = { scope.launch { viewModel.setRoadEventsEnabled(it) } },
    )
    // One switch per regional source; the sources used on a route are chosen from its area
    val disabled by viewModel.disabledRoadSources.collectAsStateWithLifecycle(initialValue = emptySet())
    SettingsHeader(stringResource(R.string.road_sources_title))
    SettingsDescription(stringResource(R.string.road_sources_hint))
    for (info in com.smsoft.carnavigationhelper.nav.events.RoadSources.info) {
        SwitchRow(
            title = info.name,
            description = info.attribution,
            checked = info.id !in disabled,
            onChange = { scope.launch { viewModel.setRoadSourceEnabled(info.id, it) } },
        )
    }
}
