package com.smsoft.carnavigationhelper.ui.composable

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.speech.tts.TextToSpeech
import android.widget.Toast
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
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
import com.smsoft.carnavigationhelper.nav.showEngineChoice
import com.smsoft.carnavigationhelper.ui.screen.settings.SettingsViewModel
import kotlinx.coroutines.launch
import java.util.Locale

/**
 * Body of the "Voice prompts" section (the heading is in the tab): the speech engine, the voice of the prompt language
 * (automatic or a chosen one, each with a play button that speaks a sample through the same path as the prompts),
 * buttons to install voices and to open the engine's settings. The list is read again when the screen comes back (a
 * voice may have been installed meanwhile).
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

    // Engine selector only when more than one engine is installed; with 0 or 1 the system default (or the single
    // engine) is used silently. A stored choice still applies if a second engine appears.
    val data = catalog
    val engines = data?.engines.orEmpty()
    if (showEngineChoice(engines)) {
        Text(
            stringResource(R.string.voice_engine_title),
            style = MaterialTheme.typography.bodyLarge,
            modifier = Modifier.padding(top = SettingsDimens.RowGap),
        )
        val defaultLabel = engines.firstOrNull { it.name == data?.defaultEngine }?.label ?: data?.defaultEngine.orEmpty()
        RadioGroup {
            RadioRow(
                text = stringResource(R.string.voice_engine_default, defaultLabel),
                selected = selection.engine == null,
                onClick = { scope.launch { viewModel.setVoiceEngine(null) } },
            )
            engines.forEach { e ->
                RadioRow(text = e.label, selected = selection.engine == e.name, onClick = {
                    scope.launch { viewModel.setVoiceEngine(e.name) }
                })
            }
        }
    }

    Text(
        stringResource(R.string.voice_choice_title),
        style = MaterialTheme.typography.bodyLarge,
        modifier = Modifier.padding(top = SettingsDimens.RowGap),
    )
    if (data == null) {
        Text(
            stringResource(R.string.voice_loading),
            style = MaterialTheme.typography.bodyLarge,
            modifier = Modifier.padding(vertical = 16.dp),
        )
    } else {
        val display = context.resources.configuration.locales[0] ?: Locale.getDefault()
        val all = VoiceLabels.rows(data.voices, language)
        // Only the best woman and the best man; a voice chosen earlier stays in the list so it can be seen and changed
        val shortNames = VoiceLabels.shortlist(data.voices, language).map { it.name }
        val chosen = selection.voiceFor(language)
        val rows = all.filter { it.voice.name in shortNames || it.voice.name == chosen }
        val mainTag = rows.groupingBy { it.localeTag }.eachCount().maxByOrNull { it.value }?.key
        val stored = selection.voiceFor(language)
        val storedExists = stored != null && rows.any { it.voice.name == stored }
        val best = VoiceRanking.best(data.voices, language, networkUp(context), data.engineDefaultVoice)
        val bestRow = all.firstOrNull { it.voice.name == best?.name }
        RadioGroup {
            VoiceRow(
                title = stringResource(R.string.voice_auto),
                subtitle = bestRow?.let { stringResource(R.string.voice_auto_now, title(it, display, it.localeTag != mainTag)) }
                    ?: stringResource(R.string.voice_auto_none),
                selected = !storedExists,
                playCd = stringResource(R.string.voice_play_cd, stringResource(R.string.voice_auto)),
                onSelect = { scope.launch { viewModel.setVoiceName(language, null) } },
                onPlay = { scope.launch { viewModel.previewVoice(language, "") } },
            )
            rows.forEach { row ->
                val title = title(row, display, row.localeTag != mainTag)
                VoiceRow(
                    title = title,
                    subtitle = detail(row),
                    selected = storedExists && row.voice.name == stored,
                    playCd = stringResource(R.string.voice_play_cd, title),
                    onSelect = { scope.launch { viewModel.setVoiceName(language, row.voice.name) } },
                    onPlay = { scope.launch { viewModel.previewVoice(language, row.voice.name) } },
                )
            }
        }
    }

    ActionButtons {
        SettingsButton(
            text = stringResource(R.string.voice_install_more),
            onClick = {
                open(context, Intent(TextToSpeech.Engine.ACTION_INSTALL_TTS_DATA).apply {
                    selection.engine?.let { setPackage(it) }
                }, R.string.voice_install_failed)
            },
        )
        SettingsButton(
            text = stringResource(R.string.voice_engine_settings),
            onClick = { open(context, Intent("com.android.settings.TTS_SETTINGS"), R.string.voice_engine_settings_failed) },
        )
    }
}

// "German (Germany) – Voice 3"
@Composable
private fun title(row: VoiceLabels.Row, display: Locale, withLocale: Boolean): String =
    when (VoiceLabels.genderOf(row.voice)) {
        VoiceLabels.Gender.FEMALE -> stringResource(R.string.voice_woman)
        VoiceLabels.Gender.MALE -> stringResource(R.string.voice_man)
        VoiceLabels.Gender.UNKNOWN -> titleByNumber(row, display, withLocale)
    }

@Composable
private fun titleByNumber(row: VoiceLabels.Row, display: Locale, withLocale: Boolean): String =
    if (withLocale) stringResource(R.string.voice_item, VoiceLabels.localeName(row.localeTag, display), row.number)
    else stringResource(R.string.voice_number, row.number)

// "high quality · offline"
@Composable
private fun detail(row: VoiceLabels.Row): String {
    val quality = stringResource(
        when (row.quality) {
            VoiceLabels.Quality.VERY_HIGH -> R.string.voice_quality_very_high
            VoiceLabels.Quality.HIGH -> R.string.voice_quality_high
            VoiceLabels.Quality.NORMAL -> R.string.voice_quality_normal
            VoiceLabels.Quality.LOW -> R.string.voice_quality_low
        }
    )
    val where = stringResource(if (row.voice.requiresNetwork) R.string.voice_network else R.string.voice_offline)
    return quality + " · " + where
}

// One voice: radio row with the technical name as second line and a 56 dp play button for a sample
@Composable
private fun VoiceRow(
    title: String,
    subtitle: String,
    selected: Boolean,
    playCd: String,
    onSelect: () -> Unit,
    onPlay: () -> Unit,
) {
    RadioRow(
        text = title,
        selected = selected,
        onClick = onSelect,
        secondary = subtitle,
        trailing = {
            IconButton(
                modifier = Modifier.size(SettingsDimens.RowMin).semantics { contentDescription = playCd },
                onClick = onPlay,
            ) {
                Icon(Icons.Default.PlayArrow, contentDescription = null)
            }
        },
    )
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
