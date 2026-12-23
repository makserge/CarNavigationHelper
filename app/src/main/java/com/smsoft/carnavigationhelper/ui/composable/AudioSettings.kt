package com.smsoft.carnavigationhelper.ui.composable

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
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
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material.icons.filled.ArrowDropDown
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
import androidx.compose.ui.semantics.heading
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
import android.media.AudioManager
import android.os.SystemClock
import androidx.compose.runtime.LaunchedEffect
import com.smsoft.carnavigationhelper.audio.MusicSound
import com.smsoft.carnavigationhelper.audio.MusicSoundRules
import com.smsoft.carnavigationhelper.nav.MusicDuck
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
import com.smsoft.carnavigationhelper.diag.AnnounceDiagLog
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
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

    // The box's media volume, refreshed twice a second
    val context = LocalContext.current
    var boxVolume by remember { mutableStateOf<Pair<Int, Int>?>(null) }
    LaunchedEffect(Unit) {
        val audioManager = context.getSystemService(AudioManager::class.java)
        while (true) {
            boxVolume = audioManager?.let { it.getStreamVolume(AudioManager.STREAM_MUSIC) to it.getStreamMaxVolume(AudioManager.STREAM_MUSIC) }
            delay(500)
        }
    }

    SettingsHeader(stringResource(R.string.audio_music_title))
    // Side by side only on a wide screen (car); a phone gets them one under the other at full width
    val gainSlider: @Composable () -> Unit = {
            SliderRow(
                title = stringResource(R.string.audio_gain_title),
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
            val volume = boxVolume
            if (volume != null && volume.first < volume.second) {
                SettingsDescription(stringResource(R.string.audio_box_volume_hint, volume.first, volume.second))
            }
    }
    val balanceSlider: @Composable () -> Unit = {
            SliderRow(
                title = stringResource(R.string.audio_balance_title),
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
    if (isWideSettings()) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(24.dp)) {
            Column(Modifier.weight(1f)) { gainSlider() }
            Column(Modifier.weight(1f)) { balanceSlider() }
        }
    } else {
        gainSlider()
        balanceSlider()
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

    // The heading and the on/off switch share one line, so the whole equaliser fits the 448 dp high car screen.
    // The switch text is only the content description
    val switchCd = stringResource(R.string.audio_eq_switch)
    Row(
        Modifier.fillMaxWidth().height(SettingsTabs.MIN_ROW_DP.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            stringResource(R.string.audio_eq_title),
            modifier = Modifier.weight(1f).padding(end = SettingsDimens.TextEnd).semantics { heading() },
            style = MaterialTheme.typography.titleMedium,
            color = MaterialTheme.colorScheme.primary,
        )
        Switch(
            modifier = Modifier.semantics { contentDescription = switchCd },
            checked = sound.eqEnabled,
            onCheckedChange = { scope.launch { viewModel.setMusicEqEnabled(it) } },
        )
    }
    // Preset: one menu button (the current preset or "Custom"), Reset beside it: one row on every screen
    var menuOpen by remember { mutableStateOf(false) }
    Row(
        Modifier.fillMaxWidth().padding(vertical = 8.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(Modifier.weight(1f)) {
            SettingsButton(
                text = stringResource(selectedPreset?.let(::presetTitle) ?: R.string.audio_eq_preset_custom),
                icon = Icons.Default.ArrowDropDown,
                enabled = sound.eqEnabled,
                modifier = Modifier.fillMaxWidth(),
                onClick = { menuOpen = true },
            )
            DropdownMenu(expanded = menuOpen, onDismissRequest = { menuOpen = false }) {
                Equalizer.Preset.entries.forEach { preset ->
                    DropdownMenuItem(
                        text = { Text(stringResource(presetTitle(preset)), style = MaterialTheme.typography.bodyLarge) },
                        modifier = Modifier.heightIn(min = 56.dp),
                        onClick = { menuOpen = false; scope.launch { viewModel.setMusicEqBands(preset.bands) } },
                    )
                }
            }
        }
        val resetCd = stringResource(R.string.audio_reset_cd)
        SettingsButton(
            text = stringResource(R.string.audio_reset),
            icon = Icons.Default.RestartAlt,
            modifier = Modifier.semantics { contentDescription = resetCd },
            onClick = { scope.launch { viewModel.resetMusicSound() } },
        )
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
        val narrow = maxWidth < 500.dp
        // Phone: five sliders, each moves two neighbouring bands together (62, 250, 1k, 4k, 16k)
        val bandStyle = labelStyle
        val groups = if (narrow) 5 else Equalizer.BAND_COUNT
        val per = Equalizer.BAND_COUNT / groups
        val columnWidth = if (narrow) maxWidth / groups else SettingsTabs.eqColumnWidthDp(maxWidth.value, Equalizer.BAND_COUNT).dp
        Row(if (narrow) Modifier.fillMaxWidth() else Modifier.fillMaxWidth().horizontalScroll(rememberScrollState())) {
            for (g in 0 until groups) {
                val idx = (g * per until (g + 1) * per).toList()
                val value = idx.map { bands.getOrElse(it) { 0.0 } }.average()
                val label = Equalizer.label(Equalizer.FREQUENCIES_HZ[idx.last()])
                Column(Modifier.width(columnWidth), horizontalAlignment = Alignment.CenterHorizontally) {
                    // Which band it is, then its value: both above the slider, in sight with it
                    Box(Modifier.height(labelHeight), contentAlignment = Alignment.Center) {
                        Text(label, style = bandStyle, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1)
                    }
                    Box(Modifier.height(labelHeight), contentAlignment = Alignment.Center) {
                        Text(
                            Equalizer.formatDb(value),
                            style = bandStyle,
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
                            dragged = Equalizer.normalize(bands).toMutableList().also { list -> idx.forEach { list[it] = v } }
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
    Equalizer.Preset.CLASSICAL -> R.string.audio_eq_preset_classical
    Equalizer.Preset.DANCE -> R.string.audio_eq_preset_dance
    Equalizer.Preset.FOLK -> R.string.audio_eq_preset_folk
    Equalizer.Preset.HEAVY_METAL -> R.string.audio_eq_preset_metal
    Equalizer.Preset.HIP_HOP -> R.string.audio_eq_preset_hiphop
    Equalizer.Preset.JAZZ -> R.string.audio_eq_preset_jazz
    Equalizer.Preset.POP -> R.string.audio_eq_preset_pop
    Equalizer.Preset.ROCK -> R.string.audio_eq_preset_rock
    Equalizer.Preset.FULL_BASS -> R.string.audio_eq_preset_full_bass
    Equalizer.Preset.FULL_TREBLE -> R.string.audio_eq_preset_full_treble
    Equalizer.Preset.FULL_BASS_TREBLE -> R.string.audio_eq_preset_full_bass_treble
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
    val thumbRadius = 11.dp
    Box(
        Modifier
            .fillMaxWidth()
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
            drawLine(zero, Offset(cx - 11.dp.toPx(), y0), Offset(cx + 11.dp.toPx(), y0), strokeWidth = 2.dp.toPx())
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
    SliderRow(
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
    SliderRow(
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
    SliderRow(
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

/** "Keep audio path awake": the switch (default on) with the hint for a car that stays on the box. */
@Composable
internal fun KeepPathAwakeSection(viewModel: SettingsViewModel) {
    val scope = rememberCoroutineScope()
    val enabled by viewModel.keepPathAwake.collectAsStateWithLifecycle(initialValue = true)
    SwitchRow(
        title = stringResource(R.string.keep_path_title),
        checked = enabled,
        description = stringResource(R.string.keep_path_description),
        onChange = { scope.launch { viewModel.setKeepPathAwake(it) } },
    )
}

/**
 * "Audio diagnostics": the last lines of the audio log, share / save a copy / clear. Everything on one screen, no new page.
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
    SettingsDescription(stringResource(R.string.audio_diag_description))
    ActionButtons {
        SettingsButton(
            text = stringResource(if (shown) R.string.audio_diag_hide else R.string.audio_diag_show),
            onClick = {
                shown = !shown
                if (shown) reload()
            },
        )
        if (shown) {
            SettingsButton(text = stringResource(R.string.audio_diag_refresh), onClick = { reload() })
        }
        SettingsButton(
            text = stringResource(R.string.audio_diag_share),
            onClick = {
                scope.launch {
                    val ok = withContext(Dispatchers.IO) { shareDiagnostics(context, diag) }
                    if (!ok) message = context.getString(R.string.audio_diag_failed)
                }
            },
        )
        SettingsButton(
            text = stringResource(R.string.audio_diag_save),
            onClick = {
                scope.launch {
                    val path = withContext(Dispatchers.IO) { saveDiagnosticsCopy(context, diag) }
                    message = if (path != null) context.getString(R.string.audio_diag_saved, path) else context.getString(R.string.audio_diag_failed)
                }
            },
        )
        SettingsButton(
            text = stringResource(R.string.audio_diag_clear),
            onClick = {
                lines = emptyList()
                message = null
                // Deletes the log and the exported copies: off the main thread
                scope.launch { withContext(Dispatchers.IO) { diag.clear() } }
            },
        )
    }
    message?.let { StatusLine(it) }
    if (shown) {
        if (lines.isEmpty()) {
            StatusLine(stringResource(R.string.audio_diag_empty))
        } else {
            LogBox(lines, Modifier.padding(top = SettingsDimens.RowGap))
        }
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

/** "Audio focus for prompts": always / follow the plan (default: none next to the own music) / never. */
@Composable
internal fun FocusModeSection(viewModel: SettingsViewModel) {
    val scope = rememberCoroutineScope()
    val mode by viewModel.focusMode.collectAsStateWithLifecycle(initialValue = com.smsoft.carnavigationhelper.nav.FocusMode.DEFAULT)
    SettingsHeader(stringResource(R.string.focus_mode_title))
    SettingsDescription(stringResource(R.string.focus_mode_description))
    val always = stringResource(R.string.focus_mode_always)
    val plan = stringResource(R.string.focus_mode_plan)
    val never = stringResource(R.string.focus_mode_never)
    ChoiceChips(
        options = com.smsoft.carnavigationhelper.nav.FocusMode.entries,
        selected = mode,
        label = {
            when (it) {
                com.smsoft.carnavigationhelper.nav.FocusMode.ALWAYS -> always
                com.smsoft.carnavigationhelper.nav.FocusMode.PLAN -> plan
                com.smsoft.carnavigationhelper.nav.FocusMode.NEVER -> never
            }
        },
        onSelect = { scope.launch { viewModel.setFocusMode(it) } },
    )
}

/** Experiment, off by default: an inaudible stream on the guidance channel while navigating. */
@Composable
internal fun GuidanceKeepAliveSection(viewModel: SettingsViewModel) {
    val scope = rememberCoroutineScope()
    val enabled by viewModel.guidanceKeepAlive.collectAsStateWithLifecycle(initialValue = false)
    SwitchRow(
        title = stringResource(R.string.guidance_keep_title),
        checked = enabled,
        description = stringResource(R.string.guidance_keep_description),
        onChange = { scope.launch { viewModel.setGuidanceKeepAlive(it) } },
    )
}

/** Test switches of the quiet-prompt experiments (all off = today's behaviour) and the parked test. */
@Composable
internal fun AudioTestSection(viewModel: SettingsViewModel) {
    val scope = rememberCoroutineScope()
    val flags by viewModel.audioTestFlags.collectAsStateWithLifecycle(initialValue = com.smsoft.carnavigationhelper.nav.AudioTestFlags())
    SettingsHeader(stringResource(R.string.audio_test_title))
    SettingsDescription(stringResource(R.string.audio_test_description))
    FocusModeSection(viewModel)
    GuidanceKeepAliveSection(viewModel)
    SwitchRow(
        title = stringResource(R.string.test_keep_loud_title),
        checked = flags.keepAliveLoud,
        description = stringResource(R.string.test_keep_loud_description),
        onChange = { scope.launch { viewModel.setAudioTestFlags(flags.copy(keepAliveLoud = it)) } },
    )
    SwitchRow(
        title = stringResource(R.string.test_no_cold_title),
        checked = flags.skipColdNextToMusic,
        description = stringResource(R.string.test_no_cold_description),
        onChange = { scope.launch { viewModel.setAudioTestFlags(flags.copy(skipColdNextToMusic = it)) } },
    )
    SwitchRow(
        title = stringResource(R.string.test_enh_samples_title),
        checked = flags.enhancerInSamples,
        description = stringResource(R.string.test_enh_samples_description),
        onChange = { scope.launch { viewModel.setAudioTestFlags(flags.copy(enhancerInSamples = it)) } },
    )
    SettingsDescription(stringResource(R.string.parked_test_description))
    ActionButtons {
        SettingsButton(
            text = stringResource(R.string.parked_test_start),
            onClick = { scope.launch { viewModel.startParkedTest() } },
        )
        SettingsButton(
            text = stringResource(R.string.parked_test_stop),
            onClick = { viewModel.stopParkedTest() },
        )
    }
}
