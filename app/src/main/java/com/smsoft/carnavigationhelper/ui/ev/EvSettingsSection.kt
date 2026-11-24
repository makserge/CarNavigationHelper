package com.smsoft.carnavigationhelper.ui.ev

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.selection.selectable
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.material3.OutlinedTextField
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.smsoft.carnavigationhelper.R
import com.smsoft.carnavigationhelper.nav.ev.BatteryCapacity
import com.smsoft.carnavigationhelper.nav.ev.BatteryPresets
import com.smsoft.carnavigationhelper.nav.ev.BatterySetting
import com.smsoft.carnavigationhelper.nav.ev.EvVehicleChoice

/** Settings rows of the EV trip planner: enable switch, car battery and the entry to the Preferred operators screen. */
@Composable
fun EvSettingsSection(onOpenOperators: () -> Unit, modifier: Modifier = Modifier) {
    val vm: EvSettingsViewModel = hiltViewModel()
    val enabled by vm.enabled.collectAsStateWithLifecycle(initialValue = true)
    val vehicle by vm.vehicle.collectAsStateWithLifecycle(initialValue = EvVehicleChoice.ID3_58)
    Column(modifier.fillMaxWidth().padding(top = 16.dp)) {
        Text(stringResource(R.string.ev_settings_title), style = MaterialTheme.typography.titleMedium)
        Row(Modifier.fillMaxWidth().heightIn(min = 56.dp).padding(top = 8.dp, end = 16.dp), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(stringResource(R.string.ev_enable))
                Text(stringResource(R.string.ev_enable_hint), style = MaterialTheme.typography.bodySmall)
            }
            Switch(checked = enabled, onCheckedChange = vm::setEnabled)
        }
        Text(stringResource(R.string.ev_vehicle), modifier = Modifier.padding(top = 12.dp))
        BatteryChoiceRow(vm, vehicle)
        Row(
            Modifier.fillMaxWidth().clickable(onClick = onOpenOperators).heightIn(min = 56.dp).padding(top = 16.dp, bottom = 16.dp, end = 16.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(stringResource(R.string.ev_operators_entry), modifier = Modifier.weight(1f))
            Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, contentDescription = null)
        }
    }
}

// Net (gross) kWh presets of the ID.3 and "Custom": one radio row each (big touch targets). Custom shows a field for the
// net capacity: digits only, at most 3, 1..999 kWh; a preset replaces it
@Composable
private fun BatteryChoiceRow(vm: EvSettingsViewModel, vehicle: EvVehicleChoice) {
    val battery by vm.battery.collectAsStateWithLifecycle(initialValue = BatterySetting())
    var customMode by remember { mutableStateOf(false) }
    val custom = customMode || battery.isCustom
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
        for (preset in BatteryPresets.ALL) {
            val selected = !custom && vehicle == preset.choice
            ChoiceRadio(
                selected = selected,
                label = stringResource(R.string.ev_vehicle_preset, preset.netKwh, preset.grossKwh),
                onClick = {
                    customMode = false
                    vm.setVehicle(preset.choice)
                },
            )
        }
        ChoiceRadio(
            selected = custom,
            label = stringResource(R.string.ev_vehicle_custom),
            onClick = {
                customMode = true
                // The field starts with the capacity in use, so "Custom" is a valid choice at once
                if (!battery.isCustom) vm.setCustomKwh(BatteryCapacity.displayText(battery.usableKwh))
            },
        )
    }
    if (custom) CustomCapacityField(vm, battery)
}

@Composable
private fun ChoiceRadio(selected: Boolean, label: String, onClick: () -> Unit) {
    Row(
        Modifier.heightIn(min = 56.dp).selectable(selected = selected, role = Role.RadioButton, onClick = onClick).padding(end = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        RadioButton(selected = selected, onClick = null)
        Text(label, modifier = Modifier.padding(start = 4.dp))
    }
}

@Composable
private fun CustomCapacityField(vm: EvSettingsViewModel, battery: BatterySetting) {
    var text by remember(battery.customKwh) { mutableStateOf(BatteryCapacity.displayText(battery.customKwh)) }
    var error by remember { mutableStateOf(false) }
    OutlinedTextField(
        modifier = Modifier.width(220.dp).heightIn(min = 72.dp).padding(top = 8.dp),
        value = text,
        onValueChange = {
            val digits = BatteryCapacity.filterDigits(it)
            text = digits
            error = !vm.setCustomKwh(digits)
        },
        singleLine = true,
        textStyle = MaterialTheme.typography.titleLarge,
        label = { Text(stringResource(R.string.ev_custom_capacity)) },
        suffix = { Text(stringResource(R.string.ev_custom_capacity_unit)) },
        isError = error,
        supportingText = {
            Text(if (error) stringResource(R.string.ev_custom_capacity_error) else stringResource(R.string.ev_custom_capacity_hint))
        },
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
    )
}
