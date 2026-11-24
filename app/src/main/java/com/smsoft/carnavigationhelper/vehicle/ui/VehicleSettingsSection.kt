package com.smsoft.carnavigationhelper.vehicle.ui

import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.selection.selectable
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import com.smsoft.carnavigationhelper.R
import com.smsoft.carnavigationhelper.vehicle.AdapterChoice
import com.smsoft.carnavigationhelper.vehicle.VehicleConfig
import com.smsoft.carnavigationhelper.vehicle.VehicleSettings
import com.smsoft.carnavigationhelper.vehicle.ble.AndroidBondTransport
import com.smsoft.carnavigationhelper.vehicle.ble.AndroidScanTransport
import com.smsoft.carnavigationhelper.vehicle.ble.BleEnvironment
import com.smsoft.carnavigationhelper.vehicle.ble.BlePermissions
import com.smsoft.carnavigationhelper.vehicle.ble.PairingController
import com.smsoft.carnavigationhelper.vehicle.ble.PairingProblem
import com.smsoft.carnavigationhelper.vehicle.ble.PairingUi
import com.smsoft.carnavigationhelper.vehicle.ble.ScannedDevice
import com.smsoft.carnavigationhelper.vehicle.ble.Scheduler
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import javax.inject.Inject

@HiltViewModel
class VehicleSettingsViewModel @Inject constructor(
    @ApplicationContext private val context: Context,
    private val settings: VehicleSettings,
    scheduler: Scheduler,
    env: BleEnvironment,
    link: com.smsoft.carnavigationhelper.vehicle.VehicleLink,
) : ViewModel() {

    val config: StateFlow<VehicleConfig?> = settings.config

    private val pairing = PairingController(
        scan = AndroidScanTransport(context, scheduler),
        bonds = AndroidBondTransport(context),
        env = env,
        scanPermissionGranted = { hasPermissions(context, BlePermissions.forScan(Build.VERSION.SDK_INT)) },
        scheduler = scheduler,
        onPaired = { address, name -> viewModelScope.launch { settings.setPaired(address, name) } },
        // A link that failed with AUTH_FAILED means the phone holds a bond the adapter has lost
        staleBondAddress = {
            if (link.issue.value?.problem == com.smsoft.carnavigationhelper.vehicle.LinkProblem.AUTH_FAILED) {
                settings.config.value?.adapterAddress
            } else null
        },
    )

    val pairingState: StateFlow<PairingUi> = pairing.state

    fun setChoice(choice: AdapterChoice) {
        viewModelScope.launch { settings.setChoice(choice) }
    }

    fun startScan() = pairing.startScan()
    fun pair(device: ScannedDevice) = pairing.pair(device)
    fun closePairing() = pairing.close()

    fun forget() {
        viewModelScope.launch { settings.clearPaired() }
    }

    override fun onCleared() {
        pairing.close()
    }
}

private fun hasPermissions(context: Context, permissions: List<String>): Boolean =
    permissions.all { ContextCompat.checkSelfPermission(context, it) == PackageManager.PERMISSION_GRANTED }

// Part of the Settings screen: "Vehicle adapter" Mock (default) / Real, the pairing button of the real adapter, and the
// entry to the dashboard
@Composable
fun VehicleSettingsSection(onOpenDashboard: () -> Unit, onOpenFirmware: () -> Unit = {}) {
    val viewModel: VehicleSettingsViewModel = hiltViewModel()
    val config by viewModel.config.collectAsStateWithLifecycle()
    val pairingState by viewModel.pairingState.collectAsStateWithLifecycle()
    val context = LocalContext.current
    var showPairing by rememberSaveable { mutableStateOf(false) }
    val choice = config?.choice ?: AdapterChoice.MOCK

    val permissionLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        // startScan shows PERMISSION_MISSING itself when the answer was no
        viewModel.startScan()
    }

    Column(Modifier.padding(top = 16.dp, end = 16.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(stringResource(R.string.vehicle_adapter_title), style = MaterialTheme.typography.titleMedium)
        AdapterOption(R.string.vehicle_adapter_mock, choice == AdapterChoice.MOCK) { viewModel.setChoice(AdapterChoice.MOCK) }
        AdapterOption(R.string.vehicle_adapter_real, choice == AdapterChoice.REAL) { viewModel.setChoice(AdapterChoice.REAL) }
        if (choice == AdapterChoice.REAL) {
            val name = config?.adapterName ?: config?.adapterAddress
            Text(
                if (name == null) stringResource(R.string.vehicle_adapter_none)
                else stringResource(R.string.vehicle_adapter_paired, name),
                modifier = Modifier.padding(start = 8.dp),
            )
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                Button(modifier = Modifier.heightIn(min = 56.dp), onClick = {
                    showPairing = true
                    val needed = BlePermissions.forScan(Build.VERSION.SDK_INT)
                    if (hasPermissions(context, needed)) viewModel.startScan()
                    else permissionLauncher.launch(needed.toTypedArray())
                }) { Text(stringResource(R.string.vehicle_pair_button)) }
                if (name != null) {
                    TextButton(modifier = Modifier.heightIn(min = 56.dp), onClick = viewModel::forget) { Text(stringResource(R.string.vehicle_forget_button)) }
                }
            }
            if (name != null) {
                Text(stringResource(R.string.vehicle_forget_note), style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(start = 8.dp))
            }
        }
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clickable(onClick = onOpenDashboard)
                .heightIn(min = 56.dp)
                .padding(top = 12.dp, bottom = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(stringResource(R.string.vehicle_open_dashboard), modifier = Modifier.weight(1f))
            Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, contentDescription = null)
        }
        // Adapter firmware update (OTA): only for the real adapter
        if (choice == AdapterChoice.REAL) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable(onClick = onOpenFirmware)
                    .heightIn(min = 56.dp)
                    .padding(top = 12.dp, bottom = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(Modifier.weight(1f)) {
                    Text(stringResource(R.string.ota_row_title))
                    Text(stringResource(R.string.ota_row_hint), style = MaterialTheme.typography.bodySmall)
                }
                Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, contentDescription = null)
            }
        }
    }

    if (showPairing) {
        PairingDialog(
            state = pairingState,
            onPair = viewModel::pair,
            onScanAgain = {
                val needed = BlePermissions.forScan(Build.VERSION.SDK_INT)
                if (hasPermissions(context, needed)) viewModel.startScan() else permissionLauncher.launch(needed.toTypedArray())
            },
            onClose = {
                viewModel.closePairing()
                showPairing = false
            },
        )
    }
}

@Composable
private fun AdapterOption(label: Int, selected: Boolean, onSelect: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().heightIn(min = 56.dp).selectable(selected = selected, onClick = onSelect).padding(vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        RadioButton(selected = selected, onClick = null)
        Text(stringResource(label), modifier = Modifier.padding(start = 8.dp))
    }
}

@Composable
private fun PairingDialog(
    state: PairingUi,
    onPair: (ScannedDevice) -> Unit,
    onScanAgain: () -> Unit,
    onClose: () -> Unit,
) {
    val context = LocalContext.current
    AlertDialog(
        onDismissRequest = onClose,
        title = { Text(stringResource(R.string.vehicle_pair_title)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(stringResource(R.string.vehicle_pair_hint), style = MaterialTheme.typography.bodyMedium)
                when {
                    state.pairedAddress != null -> {
                        val shown = state.devices.firstOrNull { it.address == state.pairedAddress }?.label ?: state.pairedAddress
                        Text(stringResource(R.string.vehicle_pair_done, shown), style = MaterialTheme.typography.titleMedium)
                    }
                    state.pairingAddress != null ->
                        Text(stringResource(R.string.vehicle_pair_pairing), style = MaterialTheme.typography.titleMedium)
                    state.scanning -> Text(stringResource(R.string.vehicle_pair_scanning))
                }
                state.problem?.let {
                    Text(
                        stringResource(
                            when (it) {
                                PairingProblem.PERMISSION_MISSING -> R.string.vehicle_problem_permission
                                PairingProblem.BLUETOOTH_OFF -> R.string.vehicle_problem_bt_off
                                PairingProblem.SCAN_FAILED -> R.string.vehicle_problem_scan_failed
                                PairingProblem.BOND_FAILED -> R.string.vehicle_problem_bond_failed
                                PairingProblem.STALE_BOND -> R.string.vehicle_stale_bond_text
                            },
                        ),
                        color = MaterialTheme.colorScheme.error,
                    )
                }
                if (state.problem == PairingProblem.STALE_BOND) {
                    Button(onClick = {
                        try {
                            context.startActivity(
                                android.content.Intent(android.provider.Settings.ACTION_BLUETOOTH_SETTINGS)
                                    .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
                            )
                        } catch (_: android.content.ActivityNotFoundException) {
                        }
                    }) { Text(stringResource(R.string.vehicle_open_bluetooth_settings)) }
                }
                if (state.devices.isEmpty() && !state.scanning && state.problem == null && state.pairedAddress == null) {
                    Text(stringResource(R.string.vehicle_pair_none_found))
                }
                state.devices.forEach { device ->
                    Text(
                        device.label,
                        style = MaterialTheme.typography.titleLarge,
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { onPair(device) }
                            .padding(vertical = 10.dp),
                    )
                }
            }
        },
        confirmButton = { TextButton(onClick = onScanAgain) { Text(stringResource(R.string.vehicle_pair_scan_again)) } },
        dismissButton = { TextButton(onClick = onClose) { Text(stringResource(R.string.vehicle_close)) } },
    )
}
