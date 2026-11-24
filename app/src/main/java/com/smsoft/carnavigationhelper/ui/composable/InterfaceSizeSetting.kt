package com.smsoft.carnavigationhelper.ui.composable

import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.ui.semantics.Role
import com.smsoft.carnavigationhelper.nav.ColourMode
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import com.smsoft.carnavigationhelper.R
import com.smsoft.carnavigationhelper.nav.NavLayout
import com.smsoft.carnavigationhelper.repository.UserPreferencesRepository
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import kotlin.math.roundToInt
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.launch

/** Reads and saves the settings "Interface size" and "Map and interface colours". */
@HiltViewModel
class InterfaceSizeViewModel @Inject constructor(
    private val preferences: UserPreferencesRepository,
) : ViewModel() {
    val percent: Flow<Int> = preferences.interfaceSizeFlow
    val colourMode: Flow<String> = preferences.colourModeFlow

    fun set(percent: Int) {
        viewModelScope.launch { preferences.setInterfaceSize(percent) }
    }

    fun setColourMode(mode: ColourMode) {
        viewModelScope.launch { preferences.setColourMode(mode.tag) }
    }
}

/**
 * Setting "Map and interface colours" (tab "Map"): Automatic (by sunrise and sunset at the position), Day or Night.
 * It switches the map style, the cards over the map and the app theme together.
 */
@Composable
fun ColourModeSetting() {
    val viewModel: InterfaceSizeViewModel = hiltViewModel()
    val tag by viewModel.colourMode.collectAsStateWithLifecycle(initialValue = ColourMode.AUTO.tag)
    val selected = ColourMode.fromTag(tag)
    Text(modifier = Modifier.padding(top = 16.dp), text = stringResource(R.string.settings_colours_title))
    Text(
        stringResource(R.string.settings_colours_description),
        style = MaterialTheme.typography.bodyMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
    Row(Modifier.fillMaxWidth().selectableGroup(), verticalAlignment = Alignment.CenterVertically) {
        for (mode in ColourMode.entries) {
            Row(
                Modifier
                    .heightIn(min = 56.dp)
                    .selectable(selected = mode == selected, role = Role.RadioButton, onClick = { viewModel.setColourMode(mode) })
                    .padding(end = 24.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                RadioButton(selected = mode == selected, onClick = null)
                Text(
                    modifier = Modifier.padding(start = 8.dp),
                    text = stringResource(
                        when (mode) {
                            ColourMode.AUTO -> R.string.settings_colours_auto
                            ColourMode.DAY -> R.string.settings_colours_day
                            ColourMode.NIGHT -> R.string.settings_colours_night
                        }
                    ),
                )
            }
        }
    }
}

/**
 * Setting "Interface size" (tab "Map"): 85 to 150 % in steps of 5. It multiplies the scale of everything over the map
 * and the size of the map labels, so the sizes can be tuned on the car screen itself. The value is saved when the
 * finger lifts.
 */
@Composable
fun InterfaceSizeSetting() {
    val viewModel: InterfaceSizeViewModel = hiltViewModel()
    val saved by viewModel.percent.collectAsStateWithLifecycle(initialValue = NavLayout.INTERFACE_PERCENT_DEFAULT)
    // While the finger is on the slider its own value is shown, after that the saved one
    var dragged by remember { mutableStateOf<Float?>(null) }
    val shown = NavLayout.interfacePercent((dragged ?: saved.toFloat()).roundToInt())
    Row(
        modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp).padding(top = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(modifier = Modifier.weight(1f).padding(end = 16.dp), text = stringResource(R.string.settings_interface_size))
        Text(
            text = stringResource(R.string.settings_interface_size_value, shown),
            style = MaterialTheme.typography.titleMedium,
        )
    }
    Text(
        stringResource(R.string.settings_interface_size_description),
        style = MaterialTheme.typography.bodyMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
    Slider(
        modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp),
        value = dragged ?: saved.toFloat(),
        onValueChange = { dragged = it },
        onValueChangeFinished = {
            dragged?.let { viewModel.set(NavLayout.interfacePercent(it.roundToInt())) }
            dragged = null
        },
        valueRange = NavLayout.INTERFACE_PERCENT_MIN.toFloat()..NavLayout.INTERFACE_PERCENT_MAX.toFloat(),
        steps = (NavLayout.INTERFACE_PERCENT_MAX - NavLayout.INTERFACE_PERCENT_MIN) / NavLayout.INTERFACE_PERCENT_STEP - 1,
    )
}
