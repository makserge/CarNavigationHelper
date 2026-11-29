package com.smsoft.carnavigationhelper.ui.composable

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.RestartAlt
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.LineHeightStyle
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.isSpecified
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.smsoft.carnavigationhelper.R
import com.smsoft.carnavigationhelper.audio.Equalizer
import com.smsoft.carnavigationhelper.audio.MusicSound
import com.smsoft.carnavigationhelper.audio.MusicSoundRules
import com.smsoft.carnavigationhelper.nav.MusicDuck
import com.smsoft.carnavigationhelper.nav.PromptOutputMode
import com.smsoft.carnavigationhelper.nav.VoiceGain
import com.smsoft.carnavigationhelper.ui.screen.settings.LocalSettingsPaneHeight
import com.smsoft.carnavigationhelper.ui.screen.settings.SettingsTabs
import com.smsoft.carnavigationhelper.ui.screen.settings.SettingsViewModel
import android.content.Context
import android.content.Intent
import androidx.compose.foundation.verticalScroll
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.core.content.FileProvider
import com.smsoft.carnavigationhelper.audio.AudioPathTestRunner
import com.smsoft.carnavigationhelper.audio.PathTestPlan
import com.smsoft.carnavigationhelper.diag.AnnounceDiagLog
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.withContext
import kotlinx.coroutines.launch

/** "Music sound": gain and balance side by side, then the equaliser with its switch, presets and reset. */
@Composable
internal fun MusicSoundSection(viewModel: SettingsViewModel) {
    val scope = rememberCoroutineScope()
    val sound by viewModel.musicSound.collectAsStateWithLifecycle(initialValue = MusicSound())
    val balanceStored by viewModel.musicBalancePercent.collectAsStateWithLifecycle(initialValue = 0)
    var gainDrag by remember { mutableStateOf<Float?>(null) }
    var balanceDrag by remember { mutableStateOf<Float?>(null) }
    val gainShown = MusicSoundRules.clampGain((gainDrag ?: sound.gainDb.toFloat()).toDouble())
    val balanceShown = MusicSoundRules.clampBalance(
        Math.round((balanceDrag ?: balanceStored.toFloat()) / MusicSoundRules.BALANCE_STEP) * MusicSoundRules.BALANCE_STEP
    )

    SettingsHeader(stringResource(R.string.audio_music_title))
    Text(
        stringResource(R.string.audio_music_description),
        style = MaterialTheme.typography.bodyMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(24.dp)) {
        Column(Modifier.weight(1f)) {
            SliderSetting(
                title = stringResource(R.string.audio_gain_title),
                description = stringResource(R.string.audio_gain_description),
                valueText = stringResource(R.string.audio_db_value, Equalizer.formatDb(gainShown).removePrefix("+")),
                value = gainShown.toFloat(),
                range = MusicSoundRules.MIN_GAIN_DB.toFloat()..MusicSoundRules.MAX_GAIN_DB.toFloat(),
                steps = SettingsTabs.sliderSteps(MusicSoundRules.MIN_GAIN_DB, MusicSoundRules.MAX_GAIN_DB, MusicSoundRules.GAIN_STEP_DB),
                onValueChange = { gainDrag = it },
                onValueChangeFinished = {
                    val v = gainDrag
                    if (v != null) scope.launch { viewModel.setMusicGainDb(v.toDouble()); gainDrag = null }
                },
            )
        }
        Column(Modifier.weight(1f)) {
            SliderSetting(
                title = stringResource(R.string.audio_balance_title),
                description = stringResource(R.string.audio_balance_description),
                valueText = when {
                    balanceShown < 0 -> stringResource(R.string.audio_balance_left, -balanceShown)
                    balanceShown > 0 -> stringResource(R.string.audio_balance_right, balanceShown)
                    else -> stringResource(R.string.audio_balance_centre)
                },
                value = balanceShown.toFloat(),
                range = MusicSoundRules.BALANCE_MIN.toFloat()..MusicSoundRules.BALANCE_MAX.toFloat(),
                steps = SettingsTabs.sliderSteps(
                    MusicSoundRules.BALANCE_MIN.toDouble(), MusicSoundRules.BALANCE_MAX.toDouble(), MusicSoundRules.BALANCE_STEP.toDouble(),
                ),
                onValueChange = { balanceDrag = it },
                onValueChangeFinished = {
                    val v = balanceDrag
                    if (v != null) scope.launch { viewModel.setMusicBalance(Math.round(v)); balanceDrag = null }
                },
            )
        }
    }
    EqualizerSection(viewModel, sound)
}

@Composable
private fun EqualizerSection(viewModel: SettingsViewModel, sound: MusicSound) {
    val scope = rememberCoroutineScope()
    // The bands while a finger moves one of them; saved when it lifts
    var dragged by remember { mutableStateOf<List<Double>?>(null) }
    val bands = dragged ?: sound.bandsDb
    val selectedPreset = Equalizer.presetOf(bands)

    // The title and the on/off switch share one line, so the whole equaliser fits the 448 dp high car screen
    val switchCd = stringResource(R.string.audio_eq_switch)
    Row(
        Modifier.fillMaxWidth().height(SettingsTabs.MIN_ROW_DP.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            stringResource(R.string.audio_eq_title),
            modifier = Modifier.weight(1f),
            style = MaterialTheme.typography.titleMedium,
            color = MaterialTheme.colorScheme.primary,
        )
        Text(switchCd, modifier = Modifier.padding(end = 16.dp))
        Switch(
            modifier = Modifier.semantics { contentDescription = switchCd },
            checked = sound.eqEnabled,
            onCheckedChange = { scope.launch { viewModel.setMusicEqEnabled(it) } },
        )
    }
    Row(
        Modifier.fillMaxWidth().height(SettingsTabs.MIN_ROW_DP.dp).horizontalScroll(rememberScrollState()),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Equalizer.Preset.entries.forEach { preset ->
            FilterChip(
                modifier = Modifier.heightIn(min = 56.dp),
                selected = preset == selectedPreset,
                enabled = sound.eqEnabled,
                onClick = { scope.launch { viewModel.setMusicEqBands(preset.bands) } },
                label = { Text(stringResource(presetTitle(preset))) },
                // The chosen preset is filled as the selected tab is: clear on the day and on the night colours
                colors = FilterChipDefaults.filterChipColors(
                    selectedContainerColor = MaterialTheme.colorScheme.primary,
                    selectedLabelColor = MaterialTheme.colorScheme.onPrimary,
                ),
            )
        }
        val resetCd = stringResource(R.string.audio_reset_cd)
        OutlinedButton(
            modifier = Modifier.heightIn(min = 56.dp).semantics { contentDescription = resetCd },
            onClick = { scope.launch { viewModel.resetMusicSound() } },
        ) {
            Icon(Icons.Default.RestartAlt, contentDescription = null)
            Text(stringResource(R.string.audio_reset), modifier = Modifier.padding(start = 8.dp))
        }
    }
    // The visible height of the pane; outside of a pane the screen less the pane title
    val paneHeight = LocalSettingsPaneHeight.current.takeIf { it.isSpecified }?.value
        ?: (LocalConfiguration.current.screenHeightDp - SettingsTabs.PANE_HEADER_DP).toFloat()
    val trackHeight = SettingsTabs.eqTrackHeightDp(paneHeight).dp
    val labelHeight = SettingsTabs.EQ_LABEL_LINE_DP.dp
    // Fixed line boxes: the labels take the planned height whatever the font metrics are
    val labelStyle = MaterialTheme.typography.labelMedium.copy(
        lineHeight = SettingsTabs.EQ_LABEL_LINE_DP.sp,
        lineHeightStyle = LineHeightStyle(LineHeightStyle.Alignment.Center, LineHeightStyle.Trim.None),
    )
    BoxWithConstraints(Modifier.fillMaxWidth().padding(top = SettingsTabs.EQ_GAP_DP.dp)) {
        val columnWidth = SettingsTabs.eqColumnWidthDp(maxWidth.value, Equalizer.BAND_COUNT).dp
        Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState())) {
            Equalizer.FREQUENCIES_HZ.forEachIndexed { i, freq ->
                val value = bands.getOrElse(i) { 0.0 }
                val label = Equalizer.label(freq)
                Column(Modifier.width(columnWidth), horizontalAlignment = Alignment.CenterHorizontally) {
                    // Which band it is, then its value: both above the slider, in sight with it
                    Box(Modifier.height(labelHeight), contentAlignment = Alignment.Center) {
                        Text(label, style = labelStyle, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1)
                    }
                    Box(Modifier.height(labelHeight), contentAlignment = Alignment.Center) {
                        Text(
                            Equalizer.formatDb(value),
                            style = labelStyle,
                            fontWeight = FontWeight.Bold,
                            maxLines = 1,
                            color = if (sound.eqEnabled) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    VerticalBandSlider(
                        value = value,
                        enabled = sound.eqEnabled,
                        trackHeight = trackHeight,
                        cd = stringResource(R.string.audio_eq_band_cd, label, Equalizer.formatDb(value)),
                        onChange = { v ->
                            dragged = Equalizer.normalize(bands).toMutableList().also { it[i] = v }
                        },
                        onFinished = {
                            val done = dragged
                            if (done != null) scope.launch { viewModel.setMusicEqBands(done); dragged = null }
                        },
                    )
                }
            }
        }
    }
}

private fun presetTitle(preset: Equalizer.Preset): Int = when (preset) {
    Equalizer.Preset.FLAT -> R.string.audio_eq_preset_flat
    Equalizer.Preset.BASS_BOOST -> R.string.audio_eq_preset_bass
    Equalizer.Preset.VOCAL -> R.string.audio_eq_preset_vocal
    Equalizer.Preset.LOUDNESS -> R.string.audio_eq_preset_loudness
}

// A vertical slider for one band: -12 dB at the bottom, +12 dB at the top, the bar grows from the 0 dB line. A drag
// moves it, a tap jumps to the tapped value. Wide enough for a finger, tall from the screen height
@Composable
private fun VerticalBandSlider(
    value: Double,
    enabled: Boolean,
    trackHeight: Dp,
    cd: String,
    onChange: (Double) -> Unit,
    onFinished: () -> Unit,
) {
    val change by rememberUpdatedState(onChange)
    val finished by rememberUpdatedState(onFinished)
    val active = if (enabled) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outline
    val track = MaterialTheme.colorScheme.surfaceVariant
    val zero = MaterialTheme.colorScheme.onSurfaceVariant
    val range = Equalizer.MAX_DB - Equalizer.MIN_DB
    // The thumb never leaves the box: the usable height is the box minus the thumb
    val thumbRadius = 14.dp
    Box(
        Modifier
            .width(SettingsTabs.MIN_ROW_DP.dp)
            .height(trackHeight)
            .semantics { contentDescription = cd }
            .pointerInput(enabled) {
                if (!enabled) return@pointerInput
                val pad = thumbRadius.toPx()
                fun valueAt(y: Float): Double {
                    val usable = (size.height - 2 * pad).coerceAtLeast(1f)
                    val f = ((y - pad) / usable).coerceIn(0f, 1f)
                    return Equalizer.clampBand(Equalizer.MAX_DB - f * range)
                }
                detectTapGestures(onTap = { change(valueAt(it.y)); finished() })
            }
            .pointerInput(enabled) {
                if (!enabled) return@pointerInput
                val pad = thumbRadius.toPx()
                fun valueAt(y: Float): Double {
                    val usable = (size.height - 2 * pad).coerceAtLeast(1f)
                    val f = ((y - pad) / usable).coerceIn(0f, 1f)
                    return Equalizer.clampBand(Equalizer.MAX_DB - f * range)
                }
                detectVerticalDragGestures(
                    onDragStart = { change(valueAt(it.y)) },
                    onDragEnd = { finished() },
                    onDragCancel = { finished() },
                ) { pointer, _ ->
                    pointer.consume()
                    change(valueAt(pointer.position.y))
                }
            },
    ) {
        Canvas(Modifier.fillMaxSize()) {
            val pad = thumbRadius.toPx()
            val usable = size.height - 2 * pad
            fun yOf(db: Double): Float = pad + ((Equalizer.MAX_DB - db) / range).toFloat() * usable
            val cx = size.width / 2f
            val w = 8.dp.toPx()
            drawRoundRect(track, Offset(cx - w / 2, pad), Size(w, usable), CornerRadius(w / 2, w / 2))
            val y0 = yOf(0.0)
            val yv = yOf(value)
            drawLine(zero, Offset(cx - 14.dp.toPx(), y0), Offset(cx + 14.dp.toPx(), y0), strokeWidth = 2.dp.toPx())
            val top = minOf(y0, yv)
            drawRoundRect(active, Offset(cx - w / 2, top), Size(w, kotlin.math.abs(yv - y0)), CornerRadius(w / 2, w / 2))
            drawCircle(active, radius = pad, center = Offset(cx, yv))
        }
    }
}

/** Extra voice gain 0..12 dB (on the rendered voice, with a limiter after it). */
@Composable
internal fun VoiceGainSection(viewModel: SettingsViewModel) {
    val scope = rememberCoroutineScope()
    val stored by viewModel.voiceGainDb.collectAsStateWithLifecycle(initialValue = VoiceGain.DEFAULT_DB)
    var dragged by remember { mutableStateOf<Float?>(null) }
    val shown = VoiceGain.clamp((dragged ?: stored.toFloat()).toDouble())
    SliderSetting(
        title = stringResource(R.string.voice_gain_title),
        description = stringResource(R.string.voice_gain_description),
        valueText = stringResource(R.string.audio_db_value, Equalizer.formatDb(shown).removePrefix("+")),
        value = shown.toFloat(),
        range = VoiceGain.MIN_DB.toFloat()..VoiceGain.MAX_DB.toFloat(),
        steps = SettingsTabs.sliderSteps(VoiceGain.MIN_DB, VoiceGain.MAX_DB, VoiceGain.STEP_DB),
        onValueChange = { dragged = it },
        onValueChangeFinished = {
            val v = dragged
            if (v != null) scope.launch { viewModel.setVoiceGainDb(v.toDouble()); dragged = null }
        },
    )
}

/** Delay of the audio path: prompts are spoken earlier by it (Android Auto: about 1-2 s). */
@Composable
internal fun AudioLagSection(viewModel: SettingsViewModel) {
    val scope = rememberCoroutineScope()
    val stored by viewModel.audioLagMs.collectAsStateWithLifecycle(initialValue = com.smsoft.carnavigationhelper.nav.AudioLag.DEFAULT_MS)
    var dragged by remember { mutableStateOf<Float?>(null) }
    val shown = com.smsoft.carnavigationhelper.nav.AudioLag.clamp((dragged ?: stored.toFloat()).toInt())
    SliderSetting(
        title = stringResource(R.string.audio_lag_title),
        description = stringResource(R.string.audio_lag_description),
        valueText = stringResource(R.string.audio_lag_value, shown),
        value = shown.toFloat(),
        range = com.smsoft.carnavigationhelper.nav.AudioLag.MIN_MS.toFloat()..com.smsoft.carnavigationhelper.nav.AudioLag.MAX_MS.toFloat(),
        steps = SettingsTabs.sliderSteps(com.smsoft.carnavigationhelper.nav.AudioLag.MIN_MS.toDouble(), com.smsoft.carnavigationhelper.nav.AudioLag.MAX_MS.toDouble(), com.smsoft.carnavigationhelper.nav.AudioLag.STEP_MS.toDouble()),
        onValueChange = { dragged = it },
        onValueChangeFinished = {
            val v = dragged
            if (v != null) scope.launch { viewModel.setAudioLagMs(Math.round(v)); dragged = null }
        },
    )
}

/** "Music level during announcements": level 0..100 %. */
@Composable
internal fun MusicDuckSection(viewModel: SettingsViewModel) {
    val scope = rememberCoroutineScope()
    val stored by viewModel.musicDuckPercent.collectAsStateWithLifecycle(initialValue = MusicDuck.DEFAULT_PERCENT)
    var dragged by remember { mutableStateOf<Float?>(null) }
    val shown = MusicDuck.clamp(Math.round((dragged ?: stored.toFloat()) / MusicDuck.STEP_PERCENT) * MusicDuck.STEP_PERCENT)
    SettingsHeader(stringResource(R.string.audio_duck_title))
    SliderSetting(
        title = stringResource(R.string.audio_duck_title),
        description = stringResource(R.string.audio_duck_description),
        valueText = stringResource(R.string.audio_duck_value, shown),
        value = shown.toFloat(),
        range = MusicDuck.MIN_PERCENT.toFloat()..MusicDuck.MAX_PERCENT.toFloat(),
        steps = SettingsTabs.sliderSteps(MusicDuck.MIN_PERCENT.toDouble(), MusicDuck.MAX_PERCENT.toDouble(), MusicDuck.STEP_PERCENT.toDouble()),
        onValueChange = { dragged = it },
        onValueChangeFinished = {
            val v = dragged
            if (v != null) scope.launch { viewModel.setMusicDuckPercent(Math.round(v)); dragged = null }
        },
    )
}

/**
 * "Prompt output": the navigation stream (default: the prompts play as the guidance voice of a navigation app) or the
 * old BASS output (media stream with the wake pre-roll). Takes effect with the next prompt.
 */
@Composable
internal fun PromptOutputSection(viewModel: SettingsViewModel) {
    val scope = rememberCoroutineScope()
    val mode by viewModel.promptOutput.collectAsStateWithLifecycle(initialValue = PromptOutputMode.DEFAULT)
    SettingsHeader(stringResource(R.string.prompt_output_title))
    Text(
        stringResource(R.string.prompt_output_description),
        style = MaterialTheme.typography.bodyMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
    Row(
        Modifier.fillMaxWidth().height(SettingsTabs.MIN_ROW_DP.dp).horizontalScroll(rememberScrollState()),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        PromptOutputMode.entries.forEach { option ->
            FilterChip(
                modifier = Modifier.heightIn(min = 56.dp),
                selected = option == mode,
                onClick = { scope.launch { viewModel.setPromptOutput(option) } },
                label = {
                    Text(
                        stringResource(
                            when (option) {
                                PromptOutputMode.NAV -> R.string.prompt_output_nav
                                PromptOutputMode.BASS -> R.string.prompt_output_bass
                            },
                        ),
                    )
                },
                colors = FilterChipDefaults.filterChipColors(
                    selectedContainerColor = MaterialTheme.colorScheme.primary,
                    selectedLabelColor = MaterialTheme.colorScheme.onPrimary,
                ),
            )
        }
    }
}

/** "Keep audio path awake during navigation": the switch (default on) with the hint for a car that stays on the box. */
@Composable
internal fun KeepPathAwakeSection(viewModel: SettingsViewModel) {
    val scope = rememberCoroutineScope()
    val enabled by viewModel.keepPathAwake.collectAsStateWithLifecycle(initialValue = true)
    // The switch row carries the title itself (no header above it with the same text)
    Box(Modifier.padding(top = 16.dp)) {
        SwitchRow(
            title = stringResource(R.string.keep_path_title),
            checked = enabled,
            description = stringResource(R.string.keep_path_description),
            onChange = { scope.launch { viewModel.setKeepPathAwake(it) } },
        )
    }
}

/**
 * "Audio diagnostics": the last lines of the audio log, share / save a copy / clear, and the "audio path test" (10 beeps
 * after a chosen pause, with or without the keep-alive). Everything on one screen, no new page.
 */
@Composable
internal fun AudioDiagnosticsSection() {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val diag = remember { AnnounceDiagLog.get(context) }
    var shown by remember { mutableStateOf(false) }
    var lines by remember { mutableStateOf(emptyList<String>()) }
    var message by remember { mutableStateOf<String?>(null) }

    fun reload() {
        scope.launch { lines = withContext(Dispatchers.IO) { diag.tail(LOG_LINES_SHOWN) } }
    }

    SettingsHeader(stringResource(R.string.audio_diag_title))
    Text(
        stringResource(R.string.audio_diag_description),
        style = MaterialTheme.typography.bodyMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
    Row(
        Modifier.fillMaxWidth().padding(top = 8.dp).horizontalScroll(rememberScrollState()),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        OutlinedButton(
            modifier = Modifier.heightIn(min = 56.dp),
            onClick = {
                shown = !shown
                if (shown) reload()
            },
        ) { Text(stringResource(if (shown) R.string.audio_diag_hide else R.string.audio_diag_show)) }
        if (shown) {
            OutlinedButton(modifier = Modifier.heightIn(min = 56.dp), onClick = { reload() }) {
                Text(stringResource(R.string.audio_diag_refresh))
            }
        }
        OutlinedButton(
            modifier = Modifier.heightIn(min = 56.dp),
            onClick = {
                scope.launch {
                    val ok = withContext(Dispatchers.IO) { shareDiagnostics(context, diag) }
                    if (!ok) message = context.getString(R.string.audio_diag_failed)
                }
            },
        ) { Text(stringResource(R.string.audio_diag_share)) }
        OutlinedButton(
            modifier = Modifier.heightIn(min = 56.dp),
            onClick = {
                scope.launch {
                    val path = withContext(Dispatchers.IO) { saveDiagnosticsCopy(context, diag) }
                    message = if (path != null) context.getString(R.string.audio_diag_saved, path) else context.getString(R.string.audio_diag_failed)
                }
            },
        ) { Text(stringResource(R.string.audio_diag_save)) }
        OutlinedButton(
            modifier = Modifier.heightIn(min = 56.dp),
            onClick = {
                lines = emptyList()
                message = null
                // Deletes the log and the exported copies: off the main thread
                scope.launch { withContext(Dispatchers.IO) { diag.clear() } }
            },
        ) { Text(stringResource(R.string.audio_diag_clear)) }
    }
    message?.let { Text(it, modifier = Modifier.padding(top = 4.dp), style = MaterialTheme.typography.bodyMedium) }
    if (shown) {
        Column(
            Modifier
                .fillMaxWidth()
                .padding(top = 8.dp)
                .heightIn(max = 220.dp)
                .verticalScroll(rememberScrollState()),
        ) {
            if (lines.isEmpty()) {
                Text(stringResource(R.string.audio_diag_empty), style = MaterialTheme.typography.bodyMedium)
            } else {
                lines.forEach { line ->
                    Text(
                        line,
                        modifier = Modifier.padding(bottom = 4.dp),
                        style = MaterialTheme.typography.labelSmall.copy(fontFamily = FontFamily.Monospace),
                    )
                }
            }
        }
    }
    AudioPathTestSection(diag)
}

@Composable
private fun AudioPathTestSection(diag: AnnounceDiagLog) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var idleMs by remember { mutableStateOf(PathTestPlan.IDLE_OPTIONS_MS[2]) }
    var withKeeper by remember { mutableStateOf(true) }
    var withWake by remember { mutableStateOf(false) }
    var job by remember { mutableStateOf<Job?>(null) }
    var status by remember { mutableStateOf<AudioPathTestRunner.Status?>(null) }
    val running = job?.isActive == true

    SettingsHeader(stringResource(R.string.audio_test_title))
    Text(
        stringResource(R.string.audio_test_description),
        style = MaterialTheme.typography.bodyMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
    Text(stringResource(R.string.audio_test_idle), modifier = Modifier.padding(top = 8.dp))
    Row(
        Modifier.fillMaxWidth().heightIn(min = 56.dp).horizontalScroll(rememberScrollState()),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        PathTestPlan.IDLE_OPTIONS_MS.forEach { option ->
            FilterChip(
                modifier = Modifier.heightIn(min = 56.dp),
                selected = option == idleMs,
                enabled = !running,
                onClick = { idleMs = option },
                label = {
                    val seconds = (option / 1000).toInt()
                    Text(if (seconds < 60) stringResource(R.string.audio_test_seconds, seconds) else stringResource(R.string.audio_test_minutes, seconds / 60))
                },
                colors = FilterChipDefaults.filterChipColors(
                    selectedContainerColor = MaterialTheme.colorScheme.primary,
                    selectedLabelColor = MaterialTheme.colorScheme.onPrimary,
                ),
            )
        }
    }
    SwitchRow(
        title = stringResource(R.string.audio_test_keeper),
        checked = withKeeper,
        onChange = { if (!running) withKeeper = it },
    )
    SwitchRow(
        title = stringResource(R.string.audio_test_wake),
        checked = withWake,
        onChange = { if (!running) withWake = it },
    )
    Row(
        Modifier.fillMaxWidth().padding(top = 8.dp),
        horizontalArrangement = Arrangement.spacedBy(16.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        OutlinedButton(
            modifier = Modifier.heightIn(min = 56.dp),
            onClick = {
                if (running) {
                    job?.cancel()
                    status = null
                } else {
                    job = scope.launch {
                        try {
                            AudioPathTestRunner(context).run(idleMs, withKeeper, withWake) { status = it }
                        } catch (e: CancellationException) {
                            throw e
                        }
                    }
                }
            },
        ) { Text(stringResource(if (running) R.string.audio_test_cancel else R.string.audio_test_start)) }
        val text = when (val st = status) {
            is AudioPathTestRunner.Status.Waiting -> stringResource(R.string.audio_test_waiting, st.secondsLeft)
            AudioPathTestRunner.Status.Playing -> stringResource(R.string.audio_test_playing)
            AudioPathTestRunner.Status.Done -> stringResource(R.string.audio_test_done)
            AudioPathTestRunner.Status.Failed -> stringResource(R.string.audio_test_failed)
            null -> null
        }
        if (text != null) Text(text, modifier = Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
    }
}

private const val LOG_LINES_SHOWN = 40

// A copy of the whole log in the cache, handed to the share sheet through the app's FileProvider
private fun shareDiagnostics(context: Context, diag: AnnounceDiagLog): Boolean = try {
    // Overwritten on every export, deleted by "Clear"
    val file = diag.shareCopyFile().apply { parentFile?.mkdirs() }
    file.writeText(diag.allText(), Charsets.UTF_8)
    val uri = FileProvider.getUriForFile(context, "${context.packageName}.diagfiles", file)
    val send = Intent(Intent.ACTION_SEND)
        .setType("text/plain")
        .putExtra(Intent.EXTRA_STREAM, uri)
        .putExtra(Intent.EXTRA_SUBJECT, context.getString(R.string.audio_diag_share_title))
        .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    val chooser = Intent.createChooser(send, context.getString(R.string.audio_diag_share_title)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    context.startActivity(chooser)
    true
} catch (_: Exception) {
    false
}

// A copy in the app's folder of the shared storage (Android/data/<app>/files/), reachable over USB without any share app
private fun saveDiagnosticsCopy(context: Context, diag: AnnounceDiagLog): String? = try {
    val file = diag.savedCopyFile() ?: return null
    file.writeText(diag.allText(), Charsets.UTF_8)
    file.absolutePath
} catch (_: Exception) {
    null
}
