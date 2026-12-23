package com.smsoft.carnavigationhelper.trips

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import com.smsoft.carnavigationhelper.ui.composable.SettingsTone
import com.smsoft.carnavigationhelper.ui.composable.StatusLine
import com.smsoft.carnavigationhelper.ui.composable.SwitchRow
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.smsoft.carnavigationhelper.R
import com.smsoft.carnavigationhelper.repository.UserPreferencesRepository
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.StateFlow
import java.text.DateFormat
import java.util.Date
import javax.inject.Inject

@HiltViewModel
class TripsSettingsViewModel @Inject constructor(
    private val settings: TripSettings,
    store: TripStore,
    preferences: UserPreferencesRepository,
) : ViewModel() {
    val enabled: StateFlow<Boolean> = settings.uploadEnabled
    val pending: StateFlow<Int> = store.pendingCount
    val lastUploadMs: StateFlow<Long> = settings.lastUploadMs
    val includeTrack: StateFlow<Boolean> = settings.includeTrack

    /** True when the sync address is plain http (token and trips unencrypted). */
    val plainHttp: Flow<Boolean> = preferences.syncUrlFlow.map { TripUrl.isPlainHttp(it) }

    init {
        // The queue file is read off the main thread
        viewModelScope.launch(Dispatchers.IO) { store.refresh() }
    }

    /** True when the sync address and token are set (the same ones the music sync uses). */
    val configured: Flow<Boolean> = combine(preferences.syncUrlFlow, preferences.syncTokenFlow) { url, token ->
        url.isNotBlank() && token.isNotBlank()
    }

    fun setEnabled(value: Boolean) = settings.setUploadEnabled(value)
    fun setIncludeTrack(value: Boolean) = settings.setIncludeTrack(value)
}

// Part of the Settings screen: the switch for the trip upload and a line with the pending count and last upload
@Composable
fun TripsSettingsSection() {
    val viewModel: TripsSettingsViewModel = hiltViewModel()
    val enabled by viewModel.enabled.collectAsStateWithLifecycle()
    val pending by viewModel.pending.collectAsStateWithLifecycle()
    val lastMs by viewModel.lastUploadMs.collectAsStateWithLifecycle()
    val configured by viewModel.configured.collectAsStateWithLifecycle(initialValue = false)
    val includeTrack by viewModel.includeTrack.collectAsStateWithLifecycle()
    val plainHttp by viewModel.plainHttp.collectAsStateWithLifecycle(initialValue = false)
    Column(Modifier.fillMaxWidth()) {
        SwitchRow(
            title = stringResource(R.string.trips_upload_switch),
            checked = enabled && configured,
            onChange = viewModel::setEnabled,
            description = stringResource(R.string.trips_upload_what),
            enabled = configured,
        )
        if (!configured) {
            StatusLine(stringResource(R.string.trips_upload_hint), SettingsTone.Notice)
        }
        if (configured && plainHttp) {
            StatusLine(stringResource(R.string.trips_http_warning), SettingsTone.Error)
        }
        SwitchRow(
            title = stringResource(R.string.trips_include_track),
            checked = includeTrack,
            onChange = viewModel::setIncludeTrack,
            description = stringResource(R.string.trips_include_track_hint),
        )
        val last = if (lastMs > 0) {
            DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT).format(Date(lastMs))
        } else {
            stringResource(R.string.trips_never)
        }
        StatusLine(stringResource(R.string.trips_status, pending, last))
        // The vehicle values (same address and token), switched on separately
        com.smsoft.carnavigationhelper.vehicle.export.VehicleExportSettingsSection()
    }
}
