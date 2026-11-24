package com.smsoft.carnavigationhelper.ui.ev

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.smsoft.carnavigationhelper.R
import com.smsoft.carnavigationhelper.nav.ev.DefaultTariff
import com.smsoft.carnavigationhelper.nav.ev.OperatorInfo
import com.smsoft.carnavigationhelper.nav.ev.OperatorMode
import com.smsoft.carnavigationhelper.nav.ev.OperatorPrefsEdit
import com.smsoft.carnavigationhelper.nav.ev.OperatorPreferences
import com.smsoft.carnavigationhelper.nav.ev.OperatorSetting
import com.smsoft.carnavigationhelper.nav.ev.Tariff

/** Preferred operators: mode and tariff per operator, owned cards, default tariff, "only usable operators". */
@Composable
fun OperatorsContent(modifier: Modifier = Modifier) {
    val vm: OperatorsViewModel = hiltViewModel()
    val prefs by vm.prefs.collectAsStateWithLifecycle()
    val listing by vm.listing.collectAsStateWithLifecycle()
    run {
        val p = prefs
        if (p == null) {
            Column(modifier.fillMaxSize()) {}
            return@run
        }
        LazyColumn(modifier.fillMaxSize().padding(horizontal = 24.dp)) {
            item(key = "restrict") { RestrictRow(p, vm) }
            item(key = "cards") { CardsSection(p, vm) }
            item(key = "default") { DefaultTariffSection(p, vm) }
            item(key = "opsHeader") {
                Column(Modifier.padding(top = 16.dp, bottom = 8.dp)) {
                    Text(stringResource(R.string.ops_operators), style = MaterialTheme.typography.titleMedium)
                    val l = listing
                    if (l != null) {
                        Text(
                            stringResource(if (l.builtIn) R.string.ops_builtin_note else R.string.ops_db_note),
                            style = MaterialTheme.typography.bodySmall,
                            color = if (l.builtIn) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }
            items(listing?.operators.orEmpty(), key = { "op:" + it.name }) { op ->
                OperatorRow(op, p.setting(op.name) ?: OperatorSetting(), onChange = { s ->
                    vm.edit { OperatorPrefsEdit.withSetting(it, op.name, s) }
                })
                HorizontalDivider()
            }
        }
    }
}

@Composable
private fun RestrictRow(p: OperatorPreferences, vm: OperatorsViewModel) {
    Row(Modifier.fillMaxWidth().padding(top = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(stringResource(R.string.ops_restrict))
            Text(stringResource(R.string.ops_restrict_hint), style = MaterialTheme.typography.bodySmall)
        }
        Switch(checked = p.restrictToUsable, onCheckedChange = { on -> vm.edit { it.copy(restrictToUsable = on) } })
    }
}

@Composable
private fun CardsSection(p: OperatorPreferences, vm: OperatorsViewModel) {
    var text by rememberSaveable { mutableStateOf("") }
    Column(Modifier.padding(top = 16.dp)) {
        Text(stringResource(R.string.ops_cards), style = MaterialTheme.typography.titleMedium)
        for (card in p.ownedCards.sorted()) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text(card, Modifier.weight(1f))
                TextButton(onClick = { vm.edit { it.copy(ownedCards = it.ownedCards - card) } }) {
                    Text(stringResource(R.string.ops_card_remove))
                }
            }
        }
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            OutlinedTextField(
                value = text, onValueChange = { text = it }, singleLine = true,
                label = { Text(stringResource(R.string.ops_card_hint)) }, modifier = Modifier.weight(1f),
            )
            TextButton(
                enabled = text.isNotBlank(),
                onClick = {
                    val name = text.trim()
                    vm.edit { it.copy(ownedCards = it.ownedCards + name) }
                    text = ""
                },
            ) { Text(stringResource(R.string.ops_card_add)) }
        }
    }
}

@Composable
private fun DefaultTariffSection(p: OperatorPreferences, vm: OperatorsViewModel) {
    val d = p.defaultTariff ?: DefaultTariff()
    Column(Modifier.padding(top = 16.dp)) {
        Text(stringResource(R.string.ops_default_tariff), style = MaterialTheme.typography.titleMedium)
        Text(stringResource(R.string.ops_default_hint), style = MaterialTheme.typography.bodySmall)
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            PriceField(stringResource(R.string.ops_ac), d.acPerKwh, Modifier.weight(1f)) { v ->
                vm.edit { it.copy(defaultTariff = normalizeDefault(d.copy(acPerKwh = v))) }
            }
            PriceField(stringResource(R.string.ops_dc), d.dcPerKwh, Modifier.weight(1f)) { v ->
                vm.edit { it.copy(defaultTariff = normalizeDefault(d.copy(dcPerKwh = v))) }
            }
            PriceField(stringResource(R.string.ops_fee), d.sessionFee.takeIf { it > 0.0 }, Modifier.weight(1f)) { v ->
                vm.edit { it.copy(defaultTariff = normalizeDefault(d.copy(sessionFee = v ?: 0.0))) }
            }
        }
    }
}

private fun normalizeDefault(d: DefaultTariff): DefaultTariff? =
    if (d.acPerKwh == null && d.dcPerKwh == null && d.sessionFee == 0.0) null else d

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun OperatorRow(op: OperatorInfo, setting: OperatorSetting, onChange: (OperatorSetting) -> Unit) {
    var expanded by rememberSaveable(op.name) { mutableStateOf(false) }
    Column(Modifier.fillMaxWidth().padding(vertical = 8.dp)) {
        Row(Modifier.fillMaxWidth().clickable { expanded = !expanded }, verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(op.name, style = MaterialTheme.typography.titleMedium)
                op.points?.let { Text(stringResource(R.string.ops_points, it), style = MaterialTheme.typography.bodySmall) }
            }
            Text(stringResource(modeLabel(setting.mode)), style = MaterialTheme.typography.labelLarge)
        }
        if (expanded) {
            Row(Modifier.fillMaxWidth().padding(top = 8.dp), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                for (mode in OperatorMode.entries) {
                    FilterChip(
                        selected = setting.mode == mode,
                        onClick = { onChange(setting.copy(mode = mode)) },
                        label = { Text(stringResource(modeLabel(mode))) },
                    )
                }
            }
            val t = setting.tariff ?: Tariff()
            Text(stringResource(R.string.ops_tariff_title), style = MaterialTheme.typography.labelLarge, modifier = Modifier.padding(top = 8.dp))
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                PriceField(stringResource(R.string.ops_ac), t.acPerKwh, Modifier.weight(1f)) { v ->
                    onChange(setting.copy(tariff = normalizeTariff(t.copy(acPerKwh = v))))
                }
                PriceField(stringResource(R.string.ops_dc), t.dcPerKwh, Modifier.weight(1f)) { v ->
                    onChange(setting.copy(tariff = normalizeTariff(t.copy(dcPerKwh = v))))
                }
                PriceField(stringResource(R.string.ops_fee), t.sessionFee.takeIf { it > 0.0 }, Modifier.weight(1f)) { v ->
                    onChange(setting.copy(tariff = normalizeTariff(t.copy(sessionFee = v ?: 0.0))))
                }
            }
            var cards by rememberSaveable(op.name) { mutableStateOf(setting.requiredCards.sorted().joinToString(", ")) }
            OutlinedTextField(
                value = cards,
                onValueChange = { text ->
                    cards = text
                    onChange(setting.copy(requiredCards = text.split(',').map { it.trim() }.filter { it.isNotEmpty() }.toSet()))
                },
                singleLine = true,
                label = { Text(stringResource(R.string.ops_cards_here)) },
                modifier = Modifier.fillMaxWidth().padding(top = 8.dp),
            )
        }
    }
}

private fun normalizeTariff(t: Tariff): Tariff? =
    if (t.acPerKwh == null && t.dcPerKwh == null && t.perMinute == 0.0 && t.sessionFee == 0.0) null else t

private fun modeLabel(m: OperatorMode): Int = when (m) {
    OperatorMode.PREFER -> R.string.ops_mode_prefer
    OperatorMode.NEUTRAL -> R.string.ops_mode_neutral
    OperatorMode.AVOID -> R.string.ops_mode_avoid
    OperatorMode.EXCLUDE -> R.string.ops_mode_exclude
}

/** A price field: keeps the typed text, reports only valid values (blank = not entered). */
@Composable
private fun PriceField(label: String, value: Double?, modifier: Modifier, onValue: (Double?) -> Unit) {
    var text by rememberSaveable(label) { mutableStateOf(value?.let { trimNumber(it) } ?: "") }
    val parsed = OperatorPrefsEdit.parsePrice(text)
    OutlinedTextField(
        value = text,
        onValueChange = {
            text = it
            val r = OperatorPrefsEdit.parsePrice(it)
            if (r is OperatorPrefsEdit.Parsed.Value) onValue(r.v)
        },
        singleLine = true,
        isError = parsed is OperatorPrefsEdit.Parsed.Invalid,
        label = { Text(label, maxLines = 1) },
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
        modifier = modifier,
    )
}

private fun trimNumber(d: Double): String =
    if (d % 1.0 == 0.0) d.toLong().toString() else d.toString()
