package com.smsoft.carnavigationhelper.ui.ev

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Icon
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import com.smsoft.carnavigationhelper.ui.composable.ChoiceChips
import com.smsoft.carnavigationhelper.ui.composable.SettingsButton
import com.smsoft.carnavigationhelper.ui.composable.SettingsDescription
import com.smsoft.carnavigationhelper.ui.composable.SettingsDimens
import com.smsoft.carnavigationhelper.ui.composable.SettingsHeader
import com.smsoft.carnavigationhelper.ui.composable.SettingsTextField
import com.smsoft.carnavigationhelper.ui.composable.SettingsTone
import com.smsoft.carnavigationhelper.ui.composable.StatusLine
import com.smsoft.carnavigationhelper.ui.composable.SwitchRow
import com.smsoft.carnavigationhelper.ui.composable.isWideSettings
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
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
        LazyColumn(modifier.fillMaxSize().padding(horizontal = SettingsDimens.PagePad)) {
            item(key = "restrict") { RestrictRow(p, vm) }
            item(key = "cards") { CardsSection(p, vm) }
            item(key = "default") { DefaultTariffSection(p, vm) }
            item(key = "opsHeader") {
                Column(Modifier.padding(bottom = SettingsDimens.RowGap)) {
                    SettingsHeader(stringResource(R.string.ops_operators))
                    val l = listing
                    if (l != null) {
                        StatusLine(
                            stringResource(if (l.builtIn) R.string.ops_builtin_note else R.string.ops_db_note),
                            if (l.builtIn) SettingsTone.Notice else SettingsTone.Neutral,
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
    SwitchRow(
        title = stringResource(R.string.ops_restrict),
        checked = p.restrictToUsable,
        description = stringResource(R.string.ops_restrict_hint),
        onChange = { on -> vm.edit { it.copy(restrictToUsable = on) } },
    )
}

@Composable
private fun CardsSection(p: OperatorPreferences, vm: OperatorsViewModel) {
    var text by rememberSaveable { mutableStateOf("") }
    Column(Modifier.fillMaxWidth()) {
        SettingsHeader(stringResource(R.string.ops_cards))
        for (card in p.ownedCards.sorted()) {
            Row(Modifier.fillMaxWidth().heightIn(min = SettingsDimens.RowMin), verticalAlignment = Alignment.CenterVertically) {
                Text(card, Modifier.weight(1f).padding(end = SettingsDimens.TextEnd), style = MaterialTheme.typography.bodyLarge)
                SettingsButton(
                    text = stringResource(R.string.ops_card_remove),
                    onClick = { vm.edit { it.copy(ownedCards = it.ownedCards - card) } },
                )
            }
        }
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            SettingsTextField(
                value = text,
                onValueChange = { text = it },
                label = stringResource(R.string.ops_card_hint),
                modifier = Modifier.weight(1f),
            )
            Spacer(Modifier.width(SettingsDimens.RowGap))
            SettingsButton(
                text = stringResource(R.string.ops_card_add),
                enabled = text.isNotBlank(),
                modifier = Modifier.padding(top = SettingsDimens.RowGap),
                onClick = {
                    val name = text.trim()
                    vm.edit { it.copy(ownedCards = it.ownedCards + name) }
                    text = ""
                },
            )
        }
    }
}

@Composable
private fun DefaultTariffSection(p: OperatorPreferences, vm: OperatorsViewModel) {
    val d = p.defaultTariff ?: DefaultTariff()
    Column(Modifier.fillMaxWidth()) {
        SettingsHeader(stringResource(R.string.ops_default_tariff))
        SettingsDescription(stringResource(R.string.ops_default_hint))
        PriceFields(
            ac = d.acPerKwh,
            dc = d.dcPerKwh,
            fee = d.sessionFee.takeIf { it > 0.0 },
            onAc = { v -> vm.edit { it.copy(defaultTariff = normalizeDefault(d.copy(acPerKwh = v))) } },
            onDc = { v -> vm.edit { it.copy(defaultTariff = normalizeDefault(d.copy(dcPerKwh = v))) } },
            onFee = { v -> vm.edit { it.copy(defaultTariff = normalizeDefault(d.copy(sessionFee = v ?: 0.0))) } },
        )
    }
}

// The three price fields: side by side on the wide screen, stacked on the phone
@Composable
private fun PriceFields(
    ac: Double?, dc: Double?, fee: Double?,
    onAc: (Double?) -> Unit, onDc: (Double?) -> Unit, onFee: (Double?) -> Unit,
) {
    val acL = stringResource(R.string.ops_ac)
    val dcL = stringResource(R.string.ops_dc)
    val feeL = stringResource(R.string.ops_fee)
    val kwh = stringResource(R.string.ops_unit_kwh)
    val eur = stringResource(R.string.ops_unit_eur)
    if (isWideSettings()) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(SettingsDimens.RowGap)) {
            PriceField(acL, kwh, ac, Modifier.weight(1f), onAc)
            PriceField(dcL, kwh, dc, Modifier.weight(1f), onDc)
            PriceField(feeL, eur, fee, Modifier.weight(1f), onFee)
        }
    } else {
        Column(Modifier.fillMaxWidth()) {
            PriceField(acL, kwh, ac, Modifier, onAc)
            PriceField(dcL, kwh, dc, Modifier, onDc)
            PriceField(feeL, eur, fee, Modifier, onFee)
        }
    }
}

private fun normalizeDefault(d: DefaultTariff): DefaultTariff? =
    if (d.acPerKwh == null && d.dcPerKwh == null && d.sessionFee == 0.0) null else d

@Composable
private fun OperatorRow(op: OperatorInfo, setting: OperatorSetting, onChange: (OperatorSetting) -> Unit) {
    var expanded by rememberSaveable(op.name) { mutableStateOf(false) }
    Column(Modifier.fillMaxWidth().padding(vertical = SettingsDimens.RowGap)) {
        Row(
            Modifier
                .fillMaxWidth()
                .heightIn(min = SettingsDimens.RowMin)
                .clickable(role = Role.Button) { expanded = !expanded },
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(Modifier.weight(1f).padding(end = SettingsDimens.TextEnd)) {
                Text(op.name, style = MaterialTheme.typography.bodyLarge)
                op.points?.let { SettingsDescription(stringResource(R.string.ops_points, it), maxLines = 1) }
            }
            Text(
                stringResource(modeLabel(setting.mode)),
                style = MaterialTheme.typography.bodyLarge,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            // The row opens its options: the chevron says it can be tapped (it turns down while open)
            Icon(
                Icons.AutoMirrored.Filled.KeyboardArrowRight,
                contentDescription = null,
                modifier = Modifier.size(SettingsDimens.Icon).then(if (expanded) Modifier.rotate(90f) else Modifier),
            )
        }
        if (expanded) {
            val modeLabels = OperatorMode.entries.associateWith { stringResource(modeLabel(it)) }
            ChoiceChips(
                options = OperatorMode.entries.toList(),
                selected = setting.mode,
                label = { modeLabels.getValue(it) },
                onSelect = { onChange(setting.copy(mode = it)) },
            )
            val t = setting.tariff ?: Tariff()
            SettingsHeader(stringResource(R.string.ops_tariff_title))
            PriceFields(
                ac = t.acPerKwh,
                dc = t.dcPerKwh,
                fee = t.sessionFee.takeIf { it > 0.0 },
                onAc = { v -> onChange(setting.copy(tariff = normalizeTariff(t.copy(acPerKwh = v)))) },
                onDc = { v -> onChange(setting.copy(tariff = normalizeTariff(t.copy(dcPerKwh = v)))) },
                onFee = { v -> onChange(setting.copy(tariff = normalizeTariff(t.copy(sessionFee = v ?: 0.0)))) },
            )
            var cards by rememberSaveable(op.name) { mutableStateOf(setting.requiredCards.sorted().joinToString(", ")) }
            SettingsTextField(
                value = cards,
                onValueChange = { text ->
                    cards = text
                    onChange(setting.copy(requiredCards = text.split(',').map { it.trim() }.filter { it.isNotEmpty() }.toSet()))
                },
                label = stringResource(R.string.ops_cards_here),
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
private fun PriceField(label: String, unit: String, value: Double?, modifier: Modifier, onValue: (Double?) -> Unit) {
    var text by rememberSaveable(label) { mutableStateOf(value?.let { trimNumber(it) } ?: "") }
    val parsed = OperatorPrefsEdit.parsePrice(text)
    SettingsTextField(
        value = text,
        onValueChange = {
            text = it
            val r = OperatorPrefsEdit.parsePrice(it)
            if (r is OperatorPrefsEdit.Parsed.Value) onValue(r.v)
        },
        label = label,
        suffix = unit,
        isError = parsed is OperatorPrefsEdit.Parsed.Invalid,
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
        modifier = modifier,
    )
}

private fun trimNumber(d: Double): String =
    if (d % 1.0 == 0.0) d.toLong().toString() else d.toString()
