package com.smsoft.carnavigationhelper.ui.composable

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import com.smsoft.carnavigationhelper.R
import com.smsoft.carnavigationhelper.nav.GpsSource
import com.smsoft.carnavigationhelper.nav.GpsSourceControl
import com.smsoft.carnavigationhelper.nav.GpsSourceRules
import com.smsoft.carnavigationhelper.nav.GpsSourceStatus
import com.smsoft.carnavigationhelper.repository.UserPreferencesRepository
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch

/** Reads and saves the setting "GPS source"; [GpsSourceControl] hands it to AARE. */
@HiltViewModel
class GpsSourceViewModel @Inject constructor(
    private val preferences: UserPreferencesRepository,
    control: GpsSourceControl,
) : ViewModel() {
    val detected: Flow<Boolean> = control.detected
    val source: Flow<GpsSource> = preferences.gpsSourceFlow
    val status: StateFlow<GpsSourceStatus> = control.status

    fun set(source: GpsSource) {
        viewModelScope.launch { preferences.setGpsSource(source) }
    }
}

/** Setting "GPS source" (tab "Navigation"): the car position or the BN-220. Not shown without a detected BN-220. */
@Composable
fun GpsSourceSetting() {
    val viewModel: GpsSourceViewModel = hiltViewModel()
    val detected by viewModel.detected.collectAsStateWithLifecycle(initialValue = false)
    if (!detected) return
    val selected by viewModel.source.collectAsStateWithLifecycle(initialValue = null)
    val status by viewModel.status.collectAsStateWithLifecycle()
    SettingsHeader(stringResource(R.string.settings_gps_source_title))
    Text(
        stringResource(R.string.settings_gps_source_description),
        style = MaterialTheme.typography.bodyMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
    Column(Modifier.fillMaxWidth().selectableGroup()) {
        for (source in GpsSource.entries) {
            Row(
                Modifier
                    .fillMaxWidth()
                    .heightIn(min = 56.dp)
                    .selectable(selected = source == selected, role = Role.RadioButton, onClick = { viewModel.set(source) }),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                RadioButton(selected = source == selected, onClick = null)
                Text(
                    modifier = Modifier.padding(start = 8.dp),
                    text = stringResource(
                        when (source) {
                            GpsSource.CAR -> R.string.settings_gps_source_car
                            GpsSource.BN220 -> R.string.settings_gps_source_bn220
                        }
                    ),
                )
            }
        }
    }
    if (selected?.let { GpsSourceRules.showRefused(it, status) } == true) {
        Text(stringResource(R.string.settings_gps_source_refused), color = MaterialTheme.colorScheme.error)
    }
}
