package com.smsoft.carnavigationhelper.ui.composable

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.speech.tts.TextToSpeech
import android.widget.Toast
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.smsoft.carnavigationhelper.R
import com.smsoft.carnavigationhelper.nav.NavLanguage
import com.smsoft.carnavigationhelper.nav.TtsCatalog
import com.smsoft.carnavigationhelper.nav.TtsCatalogData
import com.smsoft.carnavigationhelper.nav.VoiceLabels
import com.smsoft.carnavigationhelper.nav.VoiceRanking
import com.smsoft.carnavigationhelper.nav.VoiceSelection
import com.smsoft.carnavigationhelper.ui.screen.settings.SettingsTabs
import com.smsoft.carnavigationhelper.ui.screen.settings.SettingsViewModel
import kotlinx.coroutines.launch
import java.util.Locale

// Text of this section: at least 18 sp, readable on the car screen
@Composable
private fun rowText(): TextStyle = MaterialTheme.typography.bodyLarge.copy(fontSize = 18.sp, lineHeight = 24.sp)

/**
 * "Voice": the speech engine, the voice of the prompt language (automatic or a chosen one, each with a play button
 * that speaks a sample through the same path as the prompts), buttons to install voices and to open the engine's
 * settings. The list is read again when the screen comes back (a voice may have been
 * installed meanwhile).
 */
@Composable
internal fun VoiceChoiceSection(viewModel: SettingsViewModel) {
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    val selection by viewModel.voiceSelection.collectAsStateWithLifecycle(initialValue = VoiceSelection())
    val language = NavLanguage.fromTag(viewModel.navLanguage.collectAsStateWithLifecycle(initialValue = NavLanguage.ENGLISH.tag).value)

    var resumes by remember { mutableIntStateOf(0) }
    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event -> if (event == Lifecycle.Event.ON_RESUME) resumes++ }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }
    var catalog by remember { mutableStateOf<TtsCatalogData?>(null) }
    DisposableEffect(selection.engine, resumes) {
        val reader = TtsCatalog(context, selection.engine) { catalog = it }
        onDispose { reader.release() }
    }
    val style = rowText()

    SettingsHeader(stringResource(R.string.voice_choice_title))

    // Engine: the system default always (so it is visible which one speaks); the single engines only when there is a
    // real choice (more than one installed, or one chosen earlier)
    val data = catalog
    val engines = data?.engines.orEmpty()
    if (engines.isNotEmpty()) {
        Text(stringResource(R.string.voice_engine_title), style = style, modifier = Modifier.padding(top = 8.dp))
        val defaultLabel = engines.firstOrNull { it.name == data?.defaultEngine }?.label ?: data?.defaultEngine.orEmpty()
        ChoiceRow(
            text = stringResource(R.string.voice_engine_default, defaultLabel),
            selected = selection.engine == null,
            style = style,
        ) { scope.launch { viewModel.setVoiceEngine(null) } }
        if (engines.size > 1 || selection.engine != null) engines.forEach { e ->
            ChoiceRow(text = e.label, selected = selection.engine == e.name, style = style) {
                scope.launch { viewModel.setVoiceEngine(e.name) }
            }
        }
    }

    val languageName = stringResource(if (language == NavLanguage.GERMAN) R.string.voice_language_german else R.string.voice_language_english)
    Text(
        stringResource(R.string.voice_list_description, languageName),
        style = MaterialTheme.typography.bodyMedium.copy(fontSize = 18.sp),
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.padding(top = 8.dp),
    )
    if (data == null) {
        Text(stringResource(R.string.voice_loading), style = style, modifier = Modifier.padding(vertical = 16.dp))
    } else {
        val display = context.resources.configuration.locales[0] ?: Locale.getDefault()
        val rows = VoiceLabels.rows(data.voices, language)
        val stored = selection.voiceFor(language)
        val storedExists = stored != null && rows.any { it.voice.name == stored }
        val best = VoiceRanking.best(data.voices, language, networkUp(context), data.engineDefaultVoice)
        val bestRow = rows.firstOrNull { it.voice.name == best?.name }
        VoiceRow(
            title = stringResource(R.string.voice_auto),
            subtitle = bestRow?.let { stringResource(R.string.voice_auto_now, label(it, display)) }
                ?: stringResource(R.string.voice_auto_none),
            selected = !storedExists,
            style = style,
            playCd = stringResource(R.string.voice_play_cd, stringResource(R.string.voice_auto)),
            onSelect = { scope.launch { viewModel.setVoiceName(language, null) } },
            onPlay = { scope.launch { viewModel.previewVoice(language, "") } },
        )
        rows.forEach { row ->
            val title = label(row, display)
            VoiceRow(
                title = title,
                subtitle = row.voice.name,
                selected = storedExists && row.voice.name == stored,
                style = style,
                playCd = stringResource(R.string.voice_play_cd, title),
                onSelect = { scope.launch { viewModel.setVoiceName(language, row.voice.name) } },
                onPlay = { scope.launch { viewModel.previewVoice(language, row.voice.name) } },
            )
        }
    }

    FlowRow(
        modifier = Modifier.fillMaxWidth().padding(top = 8.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        OutlinedButton(
            modifier = Modifier.heightIn(min = 56.dp),
            onClick = {
                open(context, Intent(TextToSpeech.Engine.ACTION_INSTALL_TTS_DATA).apply {
                    selection.engine?.let { setPackage(it) }
                }, R.string.voice_install_failed)
            },
        ) { Text(stringResource(R.string.voice_install_more), style = style) }
        OutlinedButton(
            modifier = Modifier.heightIn(min = 56.dp),
            onClick = { open(context, Intent("com.android.settings.TTS_SETTINGS"), R.string.voice_engine_settings_failed) },
        ) { Text(stringResource(R.string.voice_engine_settings), style = style) }
    }

}

// "German (Germany) – Voice 3 · high quality · offline"
@Composable
private fun label(row: VoiceLabels.Row, display: Locale): String {
    val quality = stringResource(
        when (row.quality) {
            VoiceLabels.Quality.VERY_HIGH -> R.string.voice_quality_very_high
            VoiceLabels.Quality.HIGH -> R.string.voice_quality_high
            VoiceLabels.Quality.NORMAL -> R.string.voice_quality_normal
            VoiceLabels.Quality.LOW -> R.string.voice_quality_low
        }
    )
    val where = stringResource(if (row.voice.requiresNetwork) R.string.voice_network else R.string.voice_offline)
    return stringResource(R.string.voice_item, VoiceLabels.localeName(row.localeTag, display), row.number) + " · " + quality + " · " + where
}

@Composable
private fun ChoiceRow(text: String, selected: Boolean, style: TextStyle, onClick: () -> Unit) {
    Row(
        modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp).clickable(onClick = onClick),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        RadioButton(selected = selected, onClick = null)
        Text(modifier = Modifier.padding(start = 8.dp), text = text, style = style)
    }
}

@Composable
private fun VoiceRow(
    title: String,
    subtitle: String,
    selected: Boolean,
    style: TextStyle,
    playCd: String,
    onSelect: () -> Unit,
    onPlay: () -> Unit,
) {
    Row(
        modifier = Modifier.fillMaxWidth().heightIn(min = SettingsTabs.MIN_ROW_DP.dp).clickable(onClick = onSelect),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        RadioButton(selected = selected, onClick = null)
        Column(Modifier.weight(1f).padding(start = 8.dp, top = 4.dp, bottom = 4.dp)) {
            Text(title, style = style)
            Text(subtitle, style = style, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        IconButton(
            modifier = Modifier.size(56.dp).semantics { contentDescription = playCd },
            onClick = onPlay,
        ) {
            Icon(Icons.Default.PlayArrow, contentDescription = null)
        }
    }
}

private fun open(context: Context, intent: Intent, failed: Int) {
    try {
        context.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    } catch (_: ActivityNotFoundException) {
        Toast.makeText(context, failed, Toast.LENGTH_LONG).show()
    } catch (_: SecurityException) {
        Toast.makeText(context, failed, Toast.LENGTH_LONG).show()
    }
}

private fun networkUp(context: Context): Boolean = try {
    val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
    cm.getNetworkCapabilities(cm.activeNetwork)?.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) == true
} catch (_: Exception) {
    false
}
