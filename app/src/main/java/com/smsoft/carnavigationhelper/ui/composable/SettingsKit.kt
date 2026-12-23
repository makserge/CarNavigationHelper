@file:OptIn(ExperimentalLayoutApi::class)

package com.smsoft.carnavigationhelper.ui.composable

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.remember
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.text.TextStyle

/** The only place for the sizes of the settings pages (see the design rules: one padding, one row height). */
internal object SettingsDimens {
    /** Smallest height of any row and button (touch use on the car screen). */
    val RowMin = 56.dp
    /** Left and right padding of every settings page. */
    val PagePad = 24.dp
    /** Gap between stacked controls. */
    val RowGap = 8.dp
    /** Space above a section heading. */
    val SectionTop = 24.dp
    /** Space between the text of a row and its control. */
    val TextEnd = 16.dp
    /** Height of a normal button. */
    val ButtonMin = 56.dp
    /** Height of the single action in a bottom bar (USB import, firmware). */
    val BarButton = 64.dp
    /** Widest a text field gets. */
    val FieldMax = 480.dp
    /** Corner radius of cards. */
    val CardRadius = 16.dp
    /** Size of the chevron and similar row icons. */
    val Icon = 28.dp
    /** Screen width in dp from which the wide (car) layout is used. */
    const val WideFrom = 600
}

/** True on the wide (car) screen, false on a phone. The one threshold for all settings pages. */
@Composable
internal fun isWideSettings(): Boolean = LocalConfiguration.current.screenWidthDp >= SettingsDimens.WideFrom

/** State of a message: neutral, good, to be noticed, or an error. */
internal enum class SettingsTone { Neutral, Ok, Notice, Error }

@Composable
private fun SettingsTone.color(): Color = when (this) {
    SettingsTone.Neutral -> MaterialTheme.colorScheme.onSurfaceVariant
    SettingsTone.Ok -> MaterialTheme.colorScheme.primary
    SettingsTone.Notice -> MaterialTheme.colorScheme.tertiary
    SettingsTone.Error -> MaterialTheme.colorScheme.error
}

/** Title of a group of settings inside a tab: titleMedium, primary colour, marked as a heading for screen readers. */
@Composable
fun SettingsHeader(text: String) {
    Text(
        modifier = Modifier
            .padding(top = SettingsDimens.SectionTop, bottom = 4.dp)
            .semantics { heading() },
        text = text,
        style = MaterialTheme.typography.titleMedium,
        color = MaterialTheme.colorScheme.primary,
    )
}

/** The only way to show a description: bodyMedium, muted colour, at most two lines. */
@Composable
internal fun SettingsDescription(text: String, modifier: Modifier = Modifier, maxLines: Int = Int.MAX_VALUE) {
    Text(
        modifier = modifier,
        text = text,
        style = MaterialTheme.typography.bodyMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        maxLines = maxLines,
        overflow = TextOverflow.Ellipsis,
    )
}

/** Row with a title (and optional description) at the left and a switch at the right; the whole row toggles. */
@Composable
internal fun SwitchRow(
    title: String,
    checked: Boolean,
    onChange: (Boolean) -> Unit,
    description: String? = null,
    enabled: Boolean = true,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = SettingsDimens.RowMin)
            .toggleable(value = checked, enabled = enabled, role = Role.Switch, onValueChange = onChange)
            .padding(vertical = SettingsDimens.RowGap),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f).padding(end = SettingsDimens.TextEnd)) {
            Text(title, style = MaterialTheme.typography.bodyLarge)
            if (description != null) SettingsDescription(description)
        }
        Switch(checked = checked, onCheckedChange = null, enabled = enabled)
    }
}

/**
 * Title with the value (unit included) at the right, optional description, then a full-width slider. The caller
 * saves the value in [onValueChangeFinished] (when the finger lifts).
 */
@Composable
internal fun SliderRow(
    title: String,
    valueText: String,
    value: Float,
    range: ClosedFloatingPointRange<Float>,
    steps: Int,
    onValueChange: (Float) -> Unit,
    onValueChangeFinished: () -> Unit,
    description: String? = null,
    enabled: Boolean = true,
) {
    Row(
        modifier = Modifier.fillMaxWidth().heightIn(min = SettingsDimens.RowMin).padding(top = SettingsDimens.RowGap),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            modifier = Modifier.weight(1f).padding(end = SettingsDimens.TextEnd),
            text = title,
            style = MaterialTheme.typography.bodyLarge,
        )
        Text(text = valueText, style = MaterialTheme.typography.titleMedium)
    }
    if (description != null) SettingsDescription(description)
    Slider(
        modifier = Modifier.fillMaxWidth().heightIn(min = SettingsDimens.RowMin),
        value = value,
        onValueChange = onValueChange,
        onValueChangeFinished = onValueChangeFinished,
        valueRange = range,
        steps = steps,
        enabled = enabled,
    )
}

/** Column that makes its [RadioRow]s one accessibility group. */
@Composable
internal fun RadioGroup(content: @Composable ColumnScope.() -> Unit) {
    Column(Modifier.fillMaxWidth().selectableGroup(), content = content)
}

/**
 * Row with a radio button; the whole row is the touch target. [secondary] is an optional one-line second text,
 * [trailing] an optional control at the right (for example a 56 dp sample button).
 */
@Composable
internal fun RadioRow(
    text: String,
    selected: Boolean,
    onClick: () -> Unit,
    secondary: String? = null,
    enabled: Boolean = true,
    trailing: (@Composable () -> Unit)? = null,
) {
    Row(
        modifier = Modifier.fillMaxWidth().heightIn(min = SettingsDimens.RowMin),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Row(
            modifier = Modifier
                .weight(1f)
                .heightIn(min = SettingsDimens.RowMin)
                .selectable(selected = selected, enabled = enabled, role = Role.RadioButton, onClick = onClick)
                .padding(vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            RadioButton(selected = selected, onClick = null, enabled = enabled)
            Column(Modifier.weight(1f).padding(start = 12.dp)) {
                Text(text, style = MaterialTheme.typography.bodyLarge)
                if (secondary != null) SettingsDescription(secondary, maxLines = 1)
            }
        }
        if (trailing != null) trailing()
    }
}

/** 2 to 4 short options as chips that wrap; selected chip in primary / onPrimary. Labels up to about 14 characters. */
@Composable
internal fun <T> ChoiceChips(
    options: List<T>,
    selected: T,
    label: (T) -> String,
    onSelect: (T) -> Unit,
    enabled: Boolean = true,
) {
    FlowRow(
        modifier = Modifier.fillMaxWidth().padding(top = SettingsDimens.RowGap),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        options.forEach { option ->
            // The look of the settings buttons: pill shape, 2 dp outline, the chosen one filled like a primary button
            FilterChip(
                modifier = Modifier.heightIn(min = SettingsDimens.ButtonMin),
                selected = option == selected,
                enabled = enabled,
                onClick = { onSelect(option) },
                shape = androidx.compose.foundation.shape.CircleShape,
                label = { Text(label(option), style = MaterialTheme.typography.bodyLarge) },
                colors = FilterChipDefaults.filterChipColors(
                    selectedContainerColor = MaterialTheme.colorScheme.primary,
                    selectedLabelColor = MaterialTheme.colorScheme.onPrimary,
                ),
                border = FilterChipDefaults.filterChipBorder(
                    enabled = enabled,
                    selected = option == selected,
                    borderColor = MaterialTheme.colorScheme.outline,
                    selectedBorderColor = MaterialTheme.colorScheme.primary,
                    borderWidth = 2.dp,
                    selectedBorderWidth = 2.dp,
                ),
            )
        }
    }
}

/**
 * Row that opens another page: title, optional description and value, chevron at the right. [emphasized] is the
 * filled card look of the USB import entry (primaryContainer, radius 16, at least 72 dp).
 */
@Composable
internal fun NavRow(
    title: String,
    onClick: () -> Unit,
    description: String? = null,
    value: String? = null,
    emphasized: Boolean = false,
) {
    val shape = RoundedCornerShape(SettingsDimens.CardRadius)
    val base = Modifier.fillMaxWidth()
    val modifier = if (emphasized) {
        base
            .heightIn(min = 72.dp)
            .clip(shape)
            .background(MaterialTheme.colorScheme.primaryContainer)
            .clickable(role = Role.Button, onClick = onClick)
            .padding(horizontal = 16.dp, vertical = SettingsDimens.RowGap)
    } else {
        base
            .heightIn(min = SettingsDimens.RowMin)
            .clickable(role = Role.Button, onClick = onClick)
            .padding(vertical = SettingsDimens.RowGap)
    }
    Row(modifier = modifier, verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f).padding(end = SettingsDimens.TextEnd)) {
            Text(
                title,
                style = MaterialTheme.typography.bodyLarge,
                color = if (emphasized) MaterialTheme.colorScheme.onPrimaryContainer else MaterialTheme.colorScheme.onSurface,
            )
            if (description != null) SettingsDescription(description)
        }
        if (value != null) {
            Text(
                modifier = Modifier.padding(end = 4.dp),
                text = value,
                style = MaterialTheme.typography.bodyLarge,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Icon(
            Icons.AutoMirrored.Filled.KeyboardArrowRight,
            contentDescription = null,
            modifier = Modifier.size(SettingsDimens.Icon),
        )
    }
}

/** One line of state. Notice and Error get a warning icon in front, so the state is not shown by colour alone. */
@Composable
internal fun StatusLine(text: String, tone: SettingsTone = SettingsTone.Neutral, modifier: Modifier = Modifier) {
    Row(modifier = modifier.fillMaxWidth().padding(top = 4.dp), verticalAlignment = Alignment.Top) {
        if (tone == SettingsTone.Notice || tone == SettingsTone.Error) {
            Icon(
                Icons.Default.Warning,
                contentDescription = null,
                tint = tone.color(),
                modifier = Modifier.padding(end = 8.dp).size(24.dp),
            )
        }
        Text(text = text, style = MaterialTheme.typography.bodyMedium, color = tone.color())
    }
}

/** An error text with one outlined button that fixes it (permission, switched-on server that does not run). */
@Composable
internal fun ProblemNote(text: String, actionLabel: String, onAction: () -> Unit) {
    Column(Modifier.fillMaxWidth()) {
        StatusLine(text, SettingsTone.Error)
        Row(Modifier.padding(top = SettingsDimens.RowGap)) {
            SettingsButton(text = actionLabel, onClick = onAction)
        }
    }
}

/**
 * Button of a settings page, at least 56 dp high. [primary] is a filled button, otherwise an outlined one with a
 * 2 dp outline border (visible at night). One-line label, optional 24 dp icon.
 */
@Composable
internal fun SettingsButton(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    primary: Boolean = false,
    icon: androidx.compose.ui.graphics.vector.ImageVector? = null,
    enabled: Boolean = true,
) {
    val m = (if (LocalFullWidthButtons.current) modifier.fillMaxWidth() else modifier)
        .heightIn(min = SettingsDimens.ButtonMin)
    val content: @Composable RowScope.() -> Unit = {
        if (icon != null) {
            Icon(icon, contentDescription = null, modifier = Modifier.size(24.dp))
            Box(Modifier.size(8.dp))
        }
        Text(text, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
    if (primary) {
        Button(onClick = onClick, modifier = m, enabled = enabled, content = content)
    } else {
        OutlinedButton(
            onClick = onClick,
            modifier = m,
            enabled = enabled,
            border = BorderStroke(2.dp, MaterialTheme.colorScheme.outline),
            content = content,
        )
    }
}

/** True inside the column of [ActionButtons] on a phone: buttons then fill the width. */
private val LocalFullWidthButtons = androidx.compose.runtime.compositionLocalOf { false }

/**
 * Group of [SettingsButton]s: a full-width column on the phone, a wrapping row on the wide screen. At most one
 * primary button, first.
 */
@Composable
internal fun ActionButtons(content: @Composable () -> Unit) {
    if (isWideSettings()) {
        FlowRow(
            modifier = Modifier.fillMaxWidth().padding(top = SettingsDimens.RowGap),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) { content() }
    } else {
        Column(
            modifier = Modifier.fillMaxWidth().padding(top = SettingsDimens.RowGap),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            androidx.compose.runtime.CompositionLocalProvider(LocalFullWidthButtons provides true) { content() }
        }
    }
}

/** Outlined text field of a settings page, at most 480 dp wide, one line. Example values belong in [placeholder]. */
@Composable
internal fun SettingsTextField(
    value: String,
    onValueChange: (String) -> Unit,
    label: String,
    modifier: Modifier = Modifier,
    isError: Boolean = false,
    supportingText: String? = null,
    keyboardOptions: KeyboardOptions = KeyboardOptions.Default,
    keyboardActions: KeyboardActions = KeyboardActions.Default,
    suffix: String? = null,
    placeholder: String? = null,
    trailingIcon: (@Composable () -> Unit)? = null,
    visualTransformation: VisualTransformation = VisualTransformation.None,
    enabled: Boolean = true,
) {
    OutlinedTextField(
        modifier = modifier.widthIn(max = SettingsDimens.FieldMax).fillMaxWidth().padding(top = SettingsDimens.RowGap),
        value = value,
        onValueChange = onValueChange,
        label = { Text(label) },
        isError = isError,
        enabled = enabled,
        supportingText = if (supportingText != null) ({ Text(supportingText) }) else null,
        keyboardOptions = keyboardOptions,
        keyboardActions = keyboardActions,
        suffix = if (suffix != null) ({ Text(suffix) }) else null,
        placeholder = if (placeholder != null) ({ Text(placeholder) }) else null,
        trailingIcon = trailingIcon,
        visualTransformation = visualTransformation,
        singleLine = true,
    )
}

/** Card for grouped content: surfaceContainer, radius 16, padding 16. */
@Composable
internal fun SettingsCard(modifier: Modifier = Modifier, content: @Composable ColumnScope.() -> Unit) {
    Surface(
        modifier = modifier.fillMaxWidth(),
        color = MaterialTheme.colorScheme.surfaceContainer,
        shape = RoundedCornerShape(SettingsDimens.CardRadius),
    ) {
        Column(Modifier.padding(16.dp), content = content)
    }
}

/** Framed warning that must be read: 2 dp border in the tone colour, radius 12, bodyLarge text. */
@Composable
internal fun Notice(text: String, tone: SettingsTone = SettingsTone.Notice) {
    val color = if (tone == SettingsTone.Neutral) MaterialTheme.colorScheme.outline else tone.color()
    Box(
        Modifier
            .fillMaxWidth()
            .border(BorderStroke(2.dp, color), RoundedCornerShape(12.dp))
            .padding(12.dp)
    ) {
        Text(
            text,
            style = MaterialTheme.typography.bodyLarge,
            color = if (tone == SettingsTone.Error) color else MaterialTheme.colorScheme.onSurface,
        )
    }
}

/** Small state label (2 dp border, or filled), radius 10, 18 sp. Replaces the old Badge and StatusChip. */
@Composable
internal fun SettingsBadge(text: String, tone: SettingsTone = SettingsTone.Neutral, filled: Boolean = false) {
    val color = if (tone == SettingsTone.Neutral) MaterialTheme.colorScheme.outline else tone.color()
    val shape = RoundedCornerShape(10.dp)
    val m = if (filled) Modifier.clip(shape).background(color) else Modifier.border(BorderStroke(2.dp, color), shape)
    Text(
        modifier = m.padding(horizontal = 8.dp, vertical = 2.dp),
        text = text,
        style = MaterialTheme.typography.labelMedium,
        color = if (filled) MaterialTheme.colorScheme.surface else MaterialTheme.colorScheme.onSurface,
        maxLines = 1,
    )
}

/** Bar at the bottom of a page with the one big action: surfaceContainerLow, divider on top, padding 24 / 8. */
@Composable
internal fun SettingsBottomBar(content: @Composable ColumnScope.() -> Unit) {
    Surface(color = MaterialTheme.colorScheme.surfaceContainerLow) {
        Column {
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
            Column(
                Modifier.fillMaxWidth().padding(horizontal = SettingsDimens.PagePad, vertical = SettingsDimens.RowGap),
                content = content,
            )
        }
    }
}

/** Thick (14 dp) progress bar; [fraction] null = indeterminate. */
@Composable
internal fun ThickProgressBar(fraction: Float?, modifier: Modifier = Modifier) {
    val m = modifier.fillMaxWidth().height(14.dp).clip(RoundedCornerShape(7.dp))
    if (fraction == null) {
        LinearProgressIndicator(modifier = m)
    } else {
        LinearProgressIndicator(progress = { fraction.coerceIn(0f, 1f) }, modifier = m)
    }
}

/**
 * Log lines in a card: monospace 14 sp, at most 280 dp high, scrolls both ways. The only place where text smaller
 * than 18 sp is allowed.
 */
@Composable
internal fun LogBox(lines: List<String>, modifier: Modifier = Modifier) {
    val listState = androidx.compose.foundation.lazy.rememberLazyListState()
    // Opens at the newest line and follows new lines while the user has not scrolled up
    val atEnd by remember { derivedStateOf { val last = listState.layoutInfo.visibleItemsInfo.lastOrNull(); last == null || last.index >= listState.layoutInfo.totalItemsCount - 1 } }
    var follow by remember { mutableStateOf(true) }
    LaunchedEffect(listState.isScrollInProgress, atEnd) { if (!listState.isScrollInProgress) follow = atEnd }
    LaunchedEffect(lines.size) {
        if (lines.isNotEmpty() && follow) listState.scrollToItem(lines.size - 1)
    }
    androidx.compose.foundation.lazy.LazyColumn(
        state = listState,
        modifier = modifier
            .fillMaxWidth()
            .heightIn(max = 280.dp)
            .clip(RoundedCornerShape(12.dp))
            .background(MaterialTheme.colorScheme.surfaceContainer)
            .horizontalScroll(rememberScrollState()),
        contentPadding = PaddingValues(12.dp),
    ) {
        items(lines.size) { i ->
            Text(lines[i], style = TextStyle(fontFamily = FontFamily.Monospace, fontSize = 14.sp, color = MaterialTheme.colorScheme.onSurface), softWrap = false)
        }
    }
}
