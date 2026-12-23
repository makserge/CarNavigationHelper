package com.smsoft.carnavigationhelper.ui.ev

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.smsoft.carnavigationhelper.R
import com.smsoft.carnavigationhelper.nav.ev.BatteryCapacity
import com.smsoft.carnavigationhelper.nav.ev.BatteryPresets
import com.smsoft.carnavigationhelper.nav.ev.BatterySetting
import com.smsoft.carnavigationhelper.nav.ev.EvVehicleChoice
import com.smsoft.carnavigationhelper.nav.ev.MaxCharge
import com.smsoft.carnavigationhelper.ui.composable.NavRow
import com.smsoft.carnavigationhelper.ui.composable.RadioGroup
import com.smsoft.carnavigationhelper.ui.composable.RadioRow
import com.smsoft.carnavigationhelper.ui.composable.SettingsDescription
import com.smsoft.carnavigationhelper.ui.composable.SettingsHeader
import com.smsoft.carnavigationhelper.ui.composable.SettingsTextField
import com.smsoft.carnavigationhelper.ui.composable.SwitchRow

/** Settings rows of the EV trip planner: enable switch, car battery and the entry to the Preferred operators screen. */
@Composable
fun EvSettingsSection(onOpenOperators: () -> Unit, modifier: Modifier = Modifier) {
    val vm: EvSettingsViewModel = hiltViewModel()
    val enabled by vm.enabled.collectAsStateWithLifecycle(initialValue = true)
    val vehicle by vm.vehicle.collectAsStateWithLifecycle(initialValue = EvVehicleChoice.ID3_58)
    Column(modifier.fillMaxWidth()) {
        SettingsHeader(stringResource(R.string.ev_settings_title))
        // The shared switch row: the text never runs under the switch, the same right margin as the other tabs
        SwitchRow(
            title = stringResource(R.string.ev_enable),
            checked = enabled,
            description = stringResource(R.string.ev_enable_hint),
            onChange = vm::setEnabled,
        )
        SettingsHeader(stringResource(R.string.ev_vehicle))
        BatteryChoiceRow(vm, vehicle)
        SettingsHeader(stringResource(R.string.ev_max_charge))
        MaxChargeRow(vm)
        SettingsDescription(stringResource(R.string.ev_max_charge_fewest_hint))
        SettingsHeader(stringResource(R.string.ev_home_price))
        HomePriceField(vm)
        NavRow(title = stringResource(R.string.ev_operators_entry), onClick = onOpenOperators)
    }
}

// Net (gross) kWh presets of the ID.3 and "Custom": one radio row each (big touch targets). Custom shows a field for the
// net capacity: digits only, at most 3, 1..999 kWh; a preset replaces it
@Composable
private fun BatteryChoiceRow(vm: EvSettingsViewModel, vehicle: EvVehicleChoice) {
    val battery by vm.battery.collectAsStateWithLifecycle(initialValue = BatterySetting())
    var customMode by remember { mutableStateOf(false) }
    val custom = customMode || battery.isCustom
    RadioGroup {
        for (preset in BatteryPresets.ALL) {
            val selected = !custom && vehicle == preset.choice
            RadioRow(
                text = stringResource(R.string.ev_vehicle_preset, preset.netKwh, preset.grossKwh),
                selected = selected,
                onClick = {
                    customMode = false
                    vm.setVehicle(preset.choice)
                },
            )
        }
        RadioRow(
            text = stringResource(R.string.ev_vehicle_custom),
            selected = custom,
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
private fun CustomCapacityField(vm: EvSettingsViewModel, battery: BatterySetting) {
    var text by remember(battery.customKwh) { mutableStateOf(BatteryCapacity.displayText(battery.customKwh)) }
    var error by remember { mutableStateOf(false) }
    SettingsTextField(
        value = text,
        onValueChange = {
            val digits = BatteryCapacity.filterDigits(it)
            text = digits
            error = !vm.setCustomKwh(digits)
        },
        label = stringResource(R.string.ev_custom_capacity),
        suffix = stringResource(R.string.ev_custom_capacity_unit),
        isError = error,
        supportingText = if (error) stringResource(R.string.ev_custom_capacity_error) else stringResource(R.string.ev_custom_capacity_hint),
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
    )
}

// The home electricity price (EUR/kWh) for the battery energy of the total trip cost; empty = the default AC tariff
@Composable
private fun HomePriceField(vm: EvSettingsViewModel) {
    val stored by vm.homePrice.collectAsStateWithLifecycle(initialValue = null)
    // The typed text wins once the user typed (a save must not rewrite "0," to "0"); before that the stored price shows
    var typed by remember { mutableStateOf<String?>(null) }
    val shown = typed ?: stored?.let { if (it % 1.0 == 0.0) it.toLong().toString() else it.toString() } ?: ""
    var error by remember { mutableStateOf(false) }
    SettingsTextField(
        value = shown,
        onValueChange = {
            typed = it
            error = !vm.setHomePrice(it)
        },
        label = stringResource(R.string.ev_home_price),
        suffix = stringResource(R.string.ops_unit_kwh),
        isError = error,
        supportingText = stringResource(if (error) R.string.ev_home_price_error else R.string.ev_home_price_hint),
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
    )
}

// The highest SOC a stop may charge to (70/80/90/100 percent); "Fewest stops" may go above it for the last stop only, and a plan that needs more
@Composable
private fun MaxChargeRow(vm: EvSettingsViewModel) {
    val percent by vm.maxChargePercent.collectAsStateWithLifecycle(initialValue = MaxCharge.DEFAULT_PERCENT)
    RadioGroup {
        for (p in MaxCharge.CHOICES) {
            RadioRow(
                text = stringResource(R.string.ev_max_charge_value, p),
                selected = percent == p,
                onClick = { vm.setMaxChargePercent(p) },
                secondary = if (p == MaxCharge.DEFAULT_PERCENT) stringResource(R.string.ev_max_charge_default) else if (p == 100) stringResource(R.string.ev_max_charge_full) else null,
            )
        }
    }
}
