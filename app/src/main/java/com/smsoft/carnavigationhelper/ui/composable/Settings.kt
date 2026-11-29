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

/** Tab "Navigation": countdown, home and work, online search, display options, recent destinations. */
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

    val fields = listOf(
        Triple(stringResource(R.string.home_lat), homePosition?.latitude?.toString(), HOME_POSITION_LAT),
        Triple(stringResource(R.string.home_long), homePosition?.longitude?.toString(), HOME_POSITION_LONG),
        Triple(stringResource(R.string.work_lat), workPosition?.latitude?.toString(), WORK_POSITION_LAT),
        Triple(stringResource(R.string.work_long), workPosition?.longitude?.toString(), WORK_POSITION_LONG),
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
    SettingsHeader(stringResource(R.string.settings_home_work_title))
    fields.forEachIndexed { index, (label, value, prefKey) ->
        // Own saved state per field, the fields are created in a loop. A new fill count drops typed text
        key(prefKey.name, fillCount) {
            NumberField(
                label = label,
                storedValue = value,
                prefKey = prefKey,
                keyboardType = KeyboardType.Decimal,
                onValueChange = {
                    scope.launch {
                        viewModel.updateField(prefKey, it)
                    }
                },
            )
        }
        if (index == 1 || index == 3) {
            val isHome = index == 1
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
    if (homePosition == null || workPosition == null) {
        Text(
            modifier = Modifier.padding(top = 8.dp, end = 24.dp),
            text = stringResource(R.string.home_work_not_set),
        )
    }
    OnlineSearchSection(viewModel)
    SearchHistorySection(viewModel)
    SettingsHeader(stringResource(R.string.settings_display_title))
    KeepScreenOnSection(viewModel)
}

/**
 * Tab "Voice & audio": the sound of the music (gain, balance, equaliser), then the voice prompts (language, voice, volume
 * and gain with a test button, music level during prompts).
 */
@Composable
fun VoiceSettingsTab(viewModel: SettingsViewModel) {
    MusicSoundSection(viewModel)
    VoiceLanguageSection(viewModel)
    VoiceChoiceSection(viewModel)
    VoiceVolumeSection(viewModel)
    VoiceGainSection(viewModel)
    AudioLagSection(viewModel)
    MusicDuckSection(viewModel)
    PromptOutputSection(viewModel)
    KeepPathAwakeSection(viewModel)
    AudioDiagnosticsSection()
}

/** Tab "Map": automatic zoom with its range, 3D buildings, speed limit sign. */
@Composable
fun MapSettingsTab(viewModel: SettingsViewModel) {
    AutoZoomSection(viewModel)
    SettingsHeader(stringResource(R.string.settings_map_display_title))
    Buildings3dSection(viewModel)
    SpeedLimitSection(viewModel)
}

/** Tab "Road events": the switch, what is sent, and the limit to German Autobahn roads. */
@Composable
fun RoadEventsSettingsTab(viewModel: SettingsViewModel) {
    RoadEventsSection(viewModel)
}

/** Title of a group of settings inside a tab. */
@Composable
fun SettingsHeader(text: String) {
    Text(
        modifier = Modifier.padding(top = 24.dp, bottom = 4.dp),
        text = text,
        style = MaterialTheme.typography.titleMedium,
        color = MaterialTheme.colorScheme.primary,
    )
}

// A row with a text (and an optional second line) and a switch at the right
@Composable
internal fun SwitchRow(title: String, checked: Boolean, description: String? = null, onChange: (Boolean) -> Unit) {
    Row(
        modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp).padding(top = 8.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(Modifier.weight(1f).padding(end = 16.dp)) {
            Text(title)
            if (description != null) {
                Text(description, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
        Switch(checked = checked, onCheckedChange = onChange)
    }
}

// Title with the current value at the right, a description and a slider. The value is saved when the finger lifts
@Composable
internal fun SliderSetting(
    title: String,
    description: String,
    valueText: String,
    value: Float,
    range: ClosedFloatingPointRange<Float>,
    steps: Int,
    enabled: Boolean = true,
    onValueChange: (Float) -> Unit,
    onValueChangeFinished: () -> Unit,
) {
    Row(
        modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp).padding(top = 8.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(modifier = Modifier.weight(1f).padding(end = 16.dp), text = title)
        Text(text = valueText, style = MaterialTheme.typography.titleMedium)
    }
    Text(description, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
    Slider(
        modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp),
        value = value,
        onValueChange = onValueChange,
        onValueChangeFinished = onValueChangeFinished,
        valueRange = range,
        steps = steps,
        enabled = enabled,
    )
}

// Loudness of the prompts 0..100 % in steps of 5, and the button that speaks a sample
@Composable
private fun VoiceVolumeSection(viewModel: SettingsViewModel) {
    val scope = rememberCoroutineScope()
    val stored by viewModel.voiceVolume.collectAsStateWithLifecycle(initialValue = 100)
    // The slider position while the finger is down, null otherwise
    var dragged by remember { mutableStateOf<Float?>(null) }
    val shown = Math.round(dragged ?: stored.toFloat())
    SettingsHeader(stringResource(R.string.voice_volume_title))
    SliderSetting(
        title = stringResource(R.string.voice_volume_title),
        description = stringResource(R.string.voice_volume_description),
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
    Row(
        modifier = Modifier.fillMaxWidth().padding(top = 8.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Button(
            modifier = Modifier.heightIn(min = 56.dp),
            onClick = { scope.launch { viewModel.testVoice() } },
        ) {
            Icon(Icons.AutoMirrored.Filled.VolumeUp, contentDescription = null)
            Text(stringResource(R.string.voice_test), modifier = Modifier.padding(start = 8.dp))
        }
        Text(
            modifier = Modifier.weight(1f).padding(start = 16.dp),
            text = stringResource(R.string.voice_test_description),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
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
    SettingsHeader(stringResource(R.string.auto_zoom_title))
    SwitchRow(
        title = stringResource(R.string.auto_zoom_title),
        description = stringResource(R.string.auto_zoom_description),
        checked = config.enabled,
        onChange = { scope.launch { viewModel.setAutoZoomEnabled(it) } },
    )
    SliderSetting(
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
    SliderSetting(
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
    Text(
        text = stringResource(R.string.search_history_description),
        style = MaterialTheme.typography.bodyMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
    Row(modifier = Modifier.fillMaxWidth().padding(top = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        OutlinedButton(
            modifier = Modifier.heightIn(min = 56.dp),
            enabled = history.isNotEmpty(),
            onClick = { scope.launch { viewModel.clearSearchHistory() } },
        ) {
            Icon(Icons.Default.Delete, contentDescription = null)
            Text(stringResource(R.string.search_history_clear), modifier = Modifier.padding(start = 8.dp))
        }
        Text(
            modifier = Modifier.padding(start = 16.dp),
            text = stringResource(R.string.search_history_count, history.size),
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
    Button(
        modifier = Modifier.padding(top = 8.dp).heightIn(min = 56.dp),
        enabled = !busy,
        onClick = {
            val granted = context.checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) ==
                PackageManager.PERMISSION_GRANTED
            if (granted) locate() else launcher.launch(Manifest.permission.ACCESS_FINE_LOCATION)
        },
    ) {
        Text(label)
    }
}

@Composable
private fun NumberField(
    label: String,
    storedValue: String?,
    prefKey: Preferences.Key<out Any>,
    keyboardType: KeyboardType,
    onValueChange: (String) -> Unit,
) {
    // Only the typed text is kept here, the stored value is shown until the user types. Showing the
    // stored value while typing would reformat it ("48" -> "48.0"). The repository saves only valid values
    var text by rememberSaveable { mutableStateOf<String?>(null) }
    val typed = text
    OutlinedTextField(
        modifier = Modifier.fillMaxWidth().widthIn(max = 480.dp).padding(top = 16.dp),
        value = typed ?: storedValue ?: "",
        onValueChange = {
            text = it
            onValueChange(it)
        },
        label = { Text(label) },
        isError = typed != null && !isValidValue(prefKey, typed),
        keyboardOptions = KeyboardOptions(keyboardType = keyboardType),
        singleLine = true,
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
    Row(
        modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp).padding(top = 8.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(modifier = Modifier.weight(1f).padding(end = 16.dp), text = stringResource(R.string.online_search_switch))
        Switch(checked = enabled, onCheckedChange = { scope.launch { viewModel.setOnlineSearchEnabled(it) } })
    }
    OutlinedTextField(
        modifier = Modifier
            .fillMaxWidth()
            .widthIn(max = 480.dp)
            .padding(top = 8.dp)
            .onFocusChanged { focus ->
                if (hadFocus && !focus.isFocused) {
                    val current = text
                    if (current != null) scope.launch { if (viewModel.setOnlineSearchUrl(current)) text = null }
                }
                hadFocus = focus.isFocused
            },
        value = typed ?: stored,
        onValueChange = { text = it },
        label = { Text(stringResource(R.string.online_search_url_label)) },
        isError = invalid,
        supportingText = if (invalid) {
            { Text(stringResource(R.string.online_search_invalid)) }
        } else {
            null
        },
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
        singleLine = true,
    )
    Text(
        modifier = Modifier.padding(top = 8.dp, end = 16.dp),
        text = stringResource(R.string.online_search_privacy),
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

    SettingsHeader(stringResource(R.string.voice_language))
    listOf(
        NavLanguage.ENGLISH to R.string.voice_language_english,
        NavLanguage.GERMAN to R.string.voice_language_german,
    ).forEach { (option, label) ->
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clickable { scope.launch { viewModel.setNavLanguage(option.tag) } }
                .heightIn(min = 56.dp)
                .padding(vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            RadioButton(selected = option == language, onClick = null)
            Text(modifier = Modifier.padding(start = 8.dp), text = stringResource(label))
        }
    }
    if (voiceAvailable == false) {
        Text(
            modifier = Modifier.padding(top = 8.dp, end = 16.dp),
            text = stringResource(R.string.voice_missing),
        )
        Button(
            modifier = Modifier.padding(top = 8.dp).heightIn(min = 56.dp),
            onClick = {
                try {
                    context.startActivity(speaker.installVoiceIntent())
                } catch (_: ActivityNotFoundException) {
                    android.widget.Toast.makeText(context, R.string.voice_install_failed, android.widget.Toast.LENGTH_LONG).show()
                }
            },
        ) {
            Text(stringResource(R.string.voice_install))
        }
    }
}

// 3D buildings on the map (turn off on weak devices)
@Composable
private fun Buildings3dSection(viewModel: SettingsViewModel) {
    val scope = rememberCoroutineScope()
    val enabled by viewModel.buildings3d.collectAsStateWithLifecycle(initialValue = true)
    Row(
        modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp).padding(top = 8.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(modifier = Modifier.weight(1f).padding(end = 16.dp), text = stringResource(R.string.settings_buildings_3d))
        Switch(checked = enabled, onCheckedChange = { scope.launch { viewModel.setBuildings3d(it) } })
    }
}

// Speed limit sign next to the speed badge
@Composable
private fun SpeedLimitSection(viewModel: SettingsViewModel) {
    val scope = rememberCoroutineScope()
    val enabled by viewModel.showSpeedLimit.collectAsStateWithLifecycle(initialValue = true)
    Row(
        modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp).padding(top = 8.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(modifier = Modifier.weight(1f).padding(end = 16.dp), text = stringResource(R.string.settings_show_speed_limit))
        Switch(checked = enabled, onCheckedChange = { scope.launch { viewModel.setShowSpeedLimit(it) } })
    }
}

// Keep the screen on while the own navigation runs
@Composable
private fun KeepScreenOnSection(viewModel: SettingsViewModel) {
    val scope = rememberCoroutineScope()
    val enabled by viewModel.keepScreenOn.collectAsStateWithLifecycle(initialValue = true)
    Row(
        modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp).padding(top = 8.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(modifier = Modifier.weight(1f).padding(end = 16.dp), text = stringResource(R.string.settings_keep_screen_on))
        Switch(checked = enabled, onCheckedChange = { scope.launch { viewModel.setKeepScreenOn(it) } })
    }
}

// Road events (roadworks, warnings, closures) from the Autobahn open API during own navigation
@Composable
private fun RoadEventsSection(viewModel: SettingsViewModel) {
    val scope = rememberCoroutineScope()
    val enabled by viewModel.roadEventsEnabled.collectAsStateWithLifecycle(initialValue = true)
    Row(
        modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp).padding(top = 8.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(modifier = Modifier.weight(1f).padding(end = 16.dp), text = stringResource(R.string.road_events_switch))
        Switch(checked = enabled, onCheckedChange = { scope.launch { viewModel.setRoadEventsEnabled(it) } })
    }
    Text(
        modifier = Modifier.padding(top = 8.dp, end = 16.dp),
        text = stringResource(R.string.road_events_privacy),
    )
    // One switch per regional source; the sources used on a route are chosen from its area
    val disabled by viewModel.disabledRoadSources.collectAsStateWithLifecycle(initialValue = emptySet())
    Text(
        modifier = Modifier.padding(top = 16.dp, end = 16.dp),
        text = stringResource(R.string.road_sources_title),
        fontWeight = androidx.compose.ui.text.font.FontWeight.Bold,
    )
    Text(modifier = Modifier.padding(top = 4.dp, end = 16.dp), text = stringResource(R.string.road_sources_hint))
    for (info in com.smsoft.carnavigationhelper.nav.events.RoadSources.info) {
        Row(
            modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp).padding(top = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(modifier = Modifier.weight(1f).padding(end = 16.dp)) {
                Text(text = info.name)
                Text(text = info.attribution, style = androidx.compose.material3.MaterialTheme.typography.bodySmall)
            }
            Switch(
                checked = info.id !in disabled,
                onCheckedChange = { scope.launch { viewModel.setRoadSourceEnabled(info.id, it) } },
            )
        }
    }
}
