package com.smsoft.carnavigationhelper.vehicle.export

import android.content.Context
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import com.smsoft.carnavigationhelper.R
import com.smsoft.carnavigationhelper.repository.UserPreferencesRepository
import com.smsoft.carnavigationhelper.ui.composable.SettingsTone
import com.smsoft.carnavigationhelper.ui.composable.StatusLine
import com.smsoft.carnavigationhelper.ui.composable.SwitchRow
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import java.text.DateFormat
import java.util.Date
import javax.inject.Inject

@HiltViewModel
class VehicleExportSettingsViewModel @Inject constructor(
    private val settings: VehicleExportSettings,
    private val queue: VehicleSampleQueue,
    preferences: UserPreferencesRepository,
) : ViewModel() {
    val enabled: StateFlow<Boolean> = settings.enabled
    val queued: StateFlow<Int> = queue.queuedRows
    val lastUploadMs: StateFlow<Long> = settings.lastUploadMs
    val lastResult: StateFlow<String> = settings.lastResult

    /** True when the sync address and token (the ones of the music sync and the trips) are set. */
    val configured: Flow<Boolean> = combine(preferences.syncUrlFlow, preferences.syncTokenFlow) { url, token ->
        url.isNotBlank() && token.isNotBlank()
    }

    init {
        // The folder is read off the main thread
        viewModelScope.launch(Dispatchers.IO) { queue.refresh() }
    }

    fun setEnabled(context: Context, value: Boolean) {
        settings.setEnabled(value)
        if (value) {
            VehicleExportScheduler.ensurePeriodic(context)
            VehicleExportScheduler.uploadSoon(context)
        }
    }
}

/** Switch and status line of the vehicle value export; stands in the Home Assistant sync settings below the trips. */
@Composable
fun VehicleExportSettingsSection() {
    val viewModel: VehicleExportSettingsViewModel = hiltViewModel()
    val context = LocalContext.current
    val enabled by viewModel.enabled.collectAsStateWithLifecycle()
    val queued by viewModel.queued.collectAsStateWithLifecycle()
    val lastMs by viewModel.lastUploadMs.collectAsStateWithLifecycle()
    val result by viewModel.lastResult.collectAsStateWithLifecycle()
    val configured by viewModel.configured.collectAsStateWithLifecycle(initialValue = false)
    Column(Modifier.fillMaxWidth()) {
        SwitchRow(
            title = stringResource(R.string.vehicle_export_switch),
            checked = enabled && configured,
            onChange = { viewModel.setEnabled(context, it) },
            description = stringResource(R.string.vehicle_export_what),
            enabled = configured,
        )
        if (enabled && configured) {
            val last = if (lastMs > 0) {
                DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT).format(Date(lastMs))
            } else {
                stringResource(R.string.trips_never)
            }
            StatusLine(stringResource(R.string.vehicle_export_status, queued, last))
            when (result) {
                VehicleExportSettings.RESULT_UNAUTHORIZED -> StatusLine(stringResource(R.string.vehicle_export_unauthorized), SettingsTone.Error)
                VehicleExportSettings.RESULT_NOT_SUPPORTED -> StatusLine(stringResource(R.string.vehicle_export_not_supported), SettingsTone.Error)
                VehicleExportSettings.RESULT_RETRY -> StatusLine(stringResource(R.string.vehicle_export_retry), SettingsTone.Notice)
            }
        }
    }
}
