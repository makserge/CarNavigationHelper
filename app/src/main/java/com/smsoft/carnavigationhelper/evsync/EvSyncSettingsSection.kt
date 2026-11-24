package com.smsoft.carnavigationhelper.evsync

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.smsoft.carnavigationhelper.R
import com.smsoft.carnavigationhelper.repository.UserPreferencesRepository
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import java.text.DateFormat
import java.util.Date
import javax.inject.Inject

@HiltViewModel
class EvSyncSettingsViewModel @Inject constructor(
    private val settings: EvSyncSettings,
    preferences: UserPreferencesRepository,
) : ViewModel() {
    val enabled: StateFlow<Boolean> = settings.enabled
    val lastOkMs: StateFlow<Long> = settings.lastOkMs
    val lastStatus: StateFlow<SyncStatus?> = settings.lastStatus

    /** True when the sync address and token are set (the same ones the music sync uses). */
    val configured: Flow<Boolean> = combine(preferences.syncUrlFlow, preferences.syncTokenFlow) { url, token ->
        url.isNotBlank() && token.isNotBlank()
    }

    fun setEnabled(value: Boolean) = settings.setEnabled(value)
}

// Part of the Settings screen: the switch for the EV settings sync and a status line (last sync or the error)
@Composable
fun EvSyncSettingsSection() {
    val vm: EvSyncSettingsViewModel = hiltViewModel()
    val enabled by vm.enabled.collectAsStateWithLifecycle()
    val configured by vm.configured.collectAsStateWithLifecycle(initialValue = false)
    val lastOk by vm.lastOkMs.collectAsStateWithLifecycle()
    val status by vm.lastStatus.collectAsStateWithLifecycle()
    Column(Modifier.fillMaxWidth().padding(top = 8.dp, end = 16.dp)) {
        Row(Modifier.heightIn(min = 56.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(
                modifier = Modifier.weight(1f).padding(end = 16.dp),
                text = stringResource(R.string.evsync_switch),
            )
            Switch(checked = enabled && configured, enabled = configured, onCheckedChange = vm::setEnabled)
        }
        if (!configured) {
            Text(modifier = Modifier.padding(top = 8.dp), text = stringResource(R.string.evsync_hint))
        } else if (enabled) {
            val error = status?.takeIf { !it.ok }?.let { evSyncErrorRes(it) }
            if (error != null) {
                Text(
                    modifier = Modifier.padding(top = 8.dp),
                    text = stringResource(error),
                    color = MaterialTheme.colorScheme.error,
                )
            }
            val last = if (lastOk > 0) {
                DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT).format(Date(lastOk))
            } else {
                stringResource(R.string.evsync_never)
            }
            Text(modifier = Modifier.padding(top = 8.dp), text = stringResource(R.string.evsync_status, last))
        }
    }
}

private fun evSyncErrorRes(status: SyncStatus): Int = when (status) {
    SyncStatus.UNAUTHORIZED -> R.string.evsync_err_unauthorized
    SyncStatus.NETWORK -> R.string.evsync_err_network
    SyncStatus.SERVER -> R.string.evsync_err_server
    SyncStatus.MALFORMED -> R.string.evsync_err_malformed
    SyncStatus.NOT_SUPPORTED -> R.string.evsync_err_not_supported
    SyncStatus.REJECTED -> R.string.evsync_err_rejected
    SyncStatus.CONFLICT, SyncStatus.LOCAL_CHANGED -> R.string.evsync_err_retry
    else -> R.string.evsync_err_network
}
