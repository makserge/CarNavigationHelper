package com.smsoft.carnavigationhelper.vehicle.ui

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.os.Build
import android.provider.Settings
import androidx.activity.compose.BackHandler
import androidx.activity.result.ActivityResultLauncher
import androidx.annotation.StringRes
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Bluetooth
import androidx.compose.material.icons.filled.BluetoothDisabled
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.smsoft.carnavigationhelper.R
import com.smsoft.carnavigationhelper.ui.composable.SettingsDimens
import com.smsoft.carnavigationhelper.ui.composable.fixedSp
import com.smsoft.carnavigationhelper.vehicle.ble.BlePermissions
import com.smsoft.carnavigationhelper.vehicle.ble.PairingUi
import com.smsoft.carnavigationhelper.vehicle.ble.ScannedDevice
import kotlinx.coroutines.delay

// The pairing step screen (design review 2026-12-10): replaces the content of the Vehicle adapter pane while pairing runs.
// Three steps, one ring, one title, one sentence, one primary button per state. The texts and the mapping of the 20 states
// are in PairingView.kt and strings_vehicle.xml.

@StringRes
internal fun pairingTitleRes(state: PairingScreenState): Int = when (state) {
    PairingScreenState.PERMISSION -> R.string.vehicle_pair_t_permission
    PairingScreenState.BT_OFF -> R.string.vehicle_pair_t_bt_off
    PairingScreenState.SEARCHING, PairingScreenState.CLOSED, PairingScreenState.BLOCKED -> R.string.vehicle_pair_t_replug
    PairingScreenState.NONE_FOUND -> R.string.vehicle_pair_t_none
    PairingScreenState.SEARCH_FAILED -> R.string.vehicle_pair_t_search_failed
    PairingScreenState.OTHER, PairingScreenState.REFUSED -> R.string.vehicle_pair_t_other
    PairingScreenState.OLD_BOND, PairingScreenState.OLD_BOND_SETTINGS -> R.string.vehicle_pair_t_old
    PairingScreenState.FOUND, PairingScreenState.FOUND_REPLACE -> R.string.vehicle_pair_t_found
    PairingScreenState.CHOOSE -> R.string.vehicle_pair_t_choose
    PairingScreenState.CONFIRM_REPLACE -> R.string.vehicle_pair_replace_title
    PairingScreenState.PAIRING -> R.string.vehicle_pair_t_confirm
    PairingScreenState.DONE -> R.string.vehicle_pair_t_done
    PairingScreenState.NOT_CONFIRMED -> R.string.vehicle_pair_t_not_confirmed
    PairingScreenState.NO_ANSWER -> R.string.vehicle_pair_t_no_answer
    PairingScreenState.UPDATE -> R.string.vehicle_pair_t_update
}

@StringRes
internal fun pairingHelpRes(state: PairingScreenState): Int = when (state) {
    PairingScreenState.PERMISSION -> R.string.vehicle_pair_h_permission
    PairingScreenState.BT_OFF -> R.string.vehicle_pair_h_bt_off
    PairingScreenState.SEARCHING, PairingScreenState.CLOSED -> R.string.vehicle_pair_h_replug
    PairingScreenState.NONE_FOUND -> R.string.vehicle_pair_h_none
    PairingScreenState.SEARCH_FAILED -> R.string.vehicle_pair_h_search_failed
    PairingScreenState.OTHER -> R.string.vehicle_pair_h_other
    PairingScreenState.BLOCKED -> R.string.vehicle_pair_h_blocked
    PairingScreenState.OLD_BOND -> R.string.vehicle_pair_h_old
    PairingScreenState.OLD_BOND_SETTINGS -> R.string.vehicle_pair_h_old_settings
    PairingScreenState.FOUND -> R.string.vehicle_pair_h_found
    PairingScreenState.CHOOSE -> R.string.vehicle_pair_h_choose
    PairingScreenState.FOUND_REPLACE -> R.string.vehicle_pair_h_found_replace
    PairingScreenState.CONFIRM_REPLACE -> R.string.vehicle_pair_replace_text
    PairingScreenState.PAIRING -> R.string.vehicle_pair_h_confirm
    PairingScreenState.DONE -> R.string.vehicle_pair_h_done
    PairingScreenState.REFUSED -> R.string.vehicle_pair_h_refused
    PairingScreenState.NOT_CONFIRMED -> R.string.vehicle_pair_h_not_confirmed
    PairingScreenState.NO_ANSWER -> R.string.vehicle_pair_h_no_answer
    PairingScreenState.UPDATE -> R.string.vehicle_pair_h_update
}

// The help lines that carry the adapter or pairing name (%1$s)
internal fun pairingHelpTakesName(state: PairingScreenState): Boolean =
    state == PairingScreenState.OLD_BOND_SETTINGS || state == PairingScreenState.FOUND || state == PairingScreenState.DONE

@StringRes
internal fun pairingActionLabelRes(action: PairingAction, state: PairingScreenState): Int = when (action) {
    PairingAction.ALLOW_BLUETOOTH -> R.string.vehicle_allow_bluetooth
    PairingAction.BLUETOOTH_SETTINGS -> if (state == PairingScreenState.BT_OFF) R.string.vehicle_pair_bt_on else R.string.vehicle_pair_bt_settings
    PairingAction.SEARCH -> when (state) {
        PairingScreenState.REFUSED, PairingScreenState.NOT_CONFIRMED, PairingScreenState.NO_ANSWER -> R.string.vehicle_pair_try_again
        else -> R.string.vehicle_pair_search_again
    }
    PairingAction.REMOVE_OLD -> R.string.vehicle_pair_remove_old
    PairingAction.PAIR -> R.string.vehicle_pair_go
    PairingAction.REPLACE -> R.string.vehicle_pair_replace_confirm
    PairingAction.CANCEL_REPLACE -> R.string.vehicle_pair_cancel
    PairingAction.DONE -> R.string.vehicle_pair_done_button
    PairingAction.BACK -> R.string.vehicle_pair_back
}

private enum class RingKind { SPINNER, WARNING, NOTICE, QUIET, EMPTY, WINDOW, CHECK }

// Red only for real errors; "Bluetooth off / permission" is a quiet ring, "old pairing / update" a notice
private fun ringKind(state: PairingScreenState): RingKind = when (state) {
    PairingScreenState.SEARCHING, PairingScreenState.CLOSED, PairingScreenState.OTHER -> RingKind.SPINNER
    PairingScreenState.NONE_FOUND -> RingKind.EMPTY
    // PAIRING: the 30 s countdown to the tap on PAIR & CONNECT in the Android notification
    PairingScreenState.FOUND, PairingScreenState.CHOOSE, PairingScreenState.FOUND_REPLACE, PairingScreenState.CONFIRM_REPLACE,
    PairingScreenState.PAIRING -> RingKind.WINDOW
    PairingScreenState.DONE -> RingKind.CHECK
    PairingScreenState.PERMISSION, PairingScreenState.BT_OFF -> RingKind.QUIET
    PairingScreenState.OLD_BOND, PairingScreenState.OLD_BOND_SETTINGS, PairingScreenState.UPDATE -> RingKind.NOTICE
    PairingScreenState.SEARCH_FAILED, PairingScreenState.BLOCKED, PairingScreenState.REFUSED,
    PairingScreenState.NOT_CONFIRMED, PairingScreenState.NO_ANSWER -> RingKind.WARNING
}

private fun hasPermissions(context: Context, permissions: List<String>): Boolean =
    permissions.all { ContextCompat.checkSelfPermission(context, it) == android.content.pm.PackageManager.PERMISSION_GRANTED }

// Hooks the screen up to the view model: the actions, Back (blocked while Android bonds), the return from the Bluetooth
// settings, the automatic close after a success
@Composable
internal fun PairingTakeover(
    viewModel: VehicleSettingsViewModel,
    pairingState: PairingUi,
    chosen: String?,
    askingPermission: Boolean,
    onChosen: (String?) -> Unit,
    permissionLauncher: ActivityResultLauncher<Array<String>>,
    onAskingPermission: (Boolean) -> Unit,
    onOpenChange: (Boolean) -> Unit,
) {
    val context = LocalContext.current
    // The permission dialog is on top: nothing was searched yet, so the screen does not claim "no adapter found"
    val shown = if (askingPermission) pairingState.copy(scanning = true) else pairingState
    // Debug builds only: the debug receiver can force any state for screenshots (null, and so no effect, in release)
    val preview by PairingPreviewState.state.collectAsState()
    val view = preview?.let { PairingPreviewState.view(it) } ?: shown.toView(chosen)

    // A screen that leaves the composition without Back (settings closed) must not leave the link paused. Not on a configuration
    // change (day/night mode, rotation): the view model and the open flag survive it, and closing would stop a bonding in progress
    DisposableEffect(Unit) {
        val activity = generateSequence(context) { (it as? android.content.ContextWrapper)?.baseContext }
            .filterIsInstance<android.app.Activity>().firstOrNull()
        onDispose { if (activity?.isChangingConfigurations != true) viewModel.closePairing() }
    }

    val leave = {
        viewModel.closePairing()
        onOpenChange(false)
    }
    val search = {
        val needed = BlePermissions.forScan(Build.VERSION.SDK_INT)
        if (hasPermissions(context, needed)) viewModel.startScan()
        else {
            onAskingPermission(true)
            permissionLauncher.launch(needed.toTypedArray())
        }
    }

    // Back from the Android Bluetooth settings: the search runs again by itself
    var inSettings by remember { mutableStateOf(false) }
    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME && inSettings) {
                inSettings = false
                search()
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    // While Android bonds Back does nothing: leaving would stop the listener and Android could finish a bond the app never stores
    BackHandler(enabled = true) { if (view.canLeave) leave() }

    // Success closes by itself after 3 s
    LaunchedEffect(view.state == PairingScreenState.DONE) {
        if (view.state == PairingScreenState.DONE) {
            delay(3_000)
            leave()
        }
    }

    // One tick per second while a countdown can be shown
    var nowMs by remember { mutableLongStateOf(System.currentTimeMillis()) }
    val ticking = ringKind(view.state) == RingKind.WINDOW
    LaunchedEffect(ticking) {
        while (ticking) {
            nowMs = System.currentTimeMillis()
            delay(1_000)
        }
    }
    val windowAddress = view.selected ?: view.adapters.firstOrNull()?.address
    val window = preview?.let { PairingPreviewState.window(it) }
        ?: when {
            view.state == PairingScreenState.PAIRING -> PairingCountdown.window(view.startedAtMs, nowMs)
            ticking -> viewModel.windowView(windowAddress, nowMs)
            else -> WindowView(WindowMode.NONE)
        }

    PairingScreen(
        view = view,
        window = window,
        onChoose = onChosen,
        onBack = { if (view.canLeave) leave() },
        onAction = { action ->
            when (action) {
                PairingAction.ALLOW_BLUETOOTH, PairingAction.SEARCH -> search()
                PairingAction.BLUETOOTH_SETTINGS -> {
                    inSettings = true
                    try {
                        context.startActivity(Intent(Settings.ACTION_BLUETOOTH_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                    } catch (_: ActivityNotFoundException) {
                        inSettings = false
                    }
                }
                PairingAction.REMOVE_OLD -> view.oldAddress?.let { viewModel.removeOldBond(it) }
                PairingAction.PAIR -> view.adapters.firstOrNull { it.address == view.selected }?.let { viewModel.pair(it) }
                PairingAction.REPLACE -> viewModel.confirmReplace()
                PairingAction.CANCEL_REPLACE -> viewModel.cancelReplace()
                PairingAction.DONE -> leave()
                PairingAction.BACK -> if (view.canLeave) leave()
            }
        },
    )
}


/** Stateless: everything it shows comes from [view] and [window]. */
@Composable
internal fun PairingScreen(
    view: PairingView,
    window: WindowView,
    onChoose: (String?) -> Unit,
    onBack: () -> Unit,
    onAction: (PairingAction) -> Unit,
) {
    // The layout follows the room of the pane, not the screen: a landscape phone or a narrow window gets the one-column form
    BoxWithConstraints(Modifier.fillMaxSize()) {
        val wide = PairingLayout.isWide(maxWidth.value, maxHeight.value)
        val ring = PairingLayout.ringSizeDp(wide, maxWidth.value, maxHeight.value).dp
        Column(Modifier.fillMaxSize()) {
            PairingHeader(view.canLeave, onBack)
            Column(
                Modifier.weight(1f).fillMaxWidth().padding(start = SettingsDimens.PagePad, end = SettingsDimens.PagePad, bottom = SettingsDimens.PagePad),
            ) {
                PairingSteps(view.step, view.allDone)
                Spacer(Modifier.height(12.dp))
                if (wide) {
                    Row(Modifier.weight(1f).fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        WindowRing(view, window, ring)
                        Spacer(Modifier.width(24.dp))
                        PairingMessage(view, onChoose, Modifier.weight(1f).verticalScroll(rememberScrollState()), centered = false, wide = true)
                    }
                    PairingActions(view, onAction, fullWidth = false)
                } else {
                    Column(
                        Modifier.weight(1f).fillMaxWidth().verticalScroll(rememberScrollState()),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.Center,
                    ) {
                        WindowRing(view, window, ring)
                        Spacer(Modifier.height(24.dp))
                        PairingMessage(view, onChoose, Modifier.fillMaxWidth(), centered = true, wide = false)
                    }
                    PairingActions(view, onAction, fullWidth = true)
                }
            }
        }
    }
}

@Composable
private fun PairingHeader(backEnabled: Boolean, onBack: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().heightIn(min = 56.dp).padding(start = 8.dp, end = SettingsDimens.PagePad),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        IconButton(modifier = Modifier.size(56.dp), onClick = onBack, enabled = backEnabled) {
            Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = stringResource(R.string.back))
        }
        Text(stringResource(R.string.vehicle_pair_title), style = MaterialTheme.typography.titleLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

// All three labels when they fit (measured with the real font, language and font scale), otherwise only the current one
@Composable
private fun PairingSteps(current: PairingStep, allDone: Boolean) {
    val outline = MaterialTheme.colorScheme.outline
    val labels = listOf(R.string.vehicle_pair_step_replug, R.string.vehicle_pair_step_choose, R.string.vehicle_pair_step_confirm).map { stringResource(it) }
    val style = MaterialTheme.typography.labelLarge
    val measurer = rememberTextMeasurer()
    val density = LocalDensity.current
    val shownIndex = if (allDone) labels.lastIndex else current.ordinal
    val cd = stringResource(R.string.vehicle_pair_step_cd, shownIndex + 1, labels.size, labels[shownIndex])
    BoxWithConstraints(Modifier.fillMaxWidth().semantics(mergeDescendants = true) { contentDescription = cd }) {
        val textDp = with(density) { labels.sumOf { measurer.measure(it, style, maxLines = 1).size.width }.toDp() }
        val all = PairingLayout.allLabelsFit(textDp.value, maxWidth.value)
        val labelMax = PairingLayout.compactLabelMaxDp(maxWidth.value).dp
        Row(Modifier.fillMaxWidth().heightIn(min = 40.dp), verticalAlignment = Alignment.CenterVertically) {
            labels.forEachIndexed { i, label ->
                val done = allDone || i < current.ordinal
                val now = !allDone && i == current.ordinal
                if (i > 0) HorizontalDivider(Modifier.weight(1f).padding(horizontal = 8.dp).widthIn(min = 12.dp), color = MaterialTheme.colorScheme.outlineVariant)
                Box(
                    Modifier.size(32.dp)
                        .background(if (done || now) MaterialTheme.colorScheme.primary else Color.Transparent, CircleShape),
                    contentAlignment = Alignment.Center,
                ) {
                    if (!done && !now) {
                        Canvas(Modifier.size(32.dp)) {
                            drawCircle(outline, radius = size.minDimension / 2 - 1.dp.toPx(), style = Stroke(2.dp.toPx()))
                        }
                    }
                    if (done) Icon(Icons.Default.Check, contentDescription = null, tint = MaterialTheme.colorScheme.onPrimary, modifier = Modifier.size(20.dp))
                    else Text(
                        "${i + 1}",
                        color = if (now) MaterialTheme.colorScheme.onPrimary else MaterialTheme.colorScheme.onSurfaceVariant,
                        style = style,
                        fontSize = fixedSp(18f),
                        lineHeight = fixedSp(22f),
                    )
                }
                if (all || i == shownIndex) {
                    Text(
                        label,
                        modifier = Modifier.padding(start = 8.dp).then(if (all) Modifier else Modifier.widthIn(max = labelMax)),
                        style = style,
                        color = if (now || done) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = if (all) 1 else 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
    }
}

@Composable
private fun WindowRing(view: PairingView, window: WindowView, size: Dp) {
    val kind = ringKind(view.state)
    val track = MaterialTheme.colorScheme.surfaceVariant
    val accent = MaterialTheme.colorScheme.primary
    val warn = MaterialTheme.colorScheme.error
    val notice = MaterialTheme.colorScheme.tertiary
    val stroke = (size.value * PairingLayout.STROKE_FRACTION).dp
    val cd = when {
        view.state == PairingScreenState.PAIRING && window.mode == WindowMode.TIME -> stringResource(R.string.vehicle_pair_ring_cd_confirm, window.secondsLeft)
        kind == RingKind.WINDOW && window.mode == WindowMode.TIME -> stringResource(R.string.vehicle_pair_ring_cd_time, (window.secondsLeft + 59) / 60)
        kind == RingKind.SPINNER -> stringResource(R.string.vehicle_pair_ring_cd_search)
        else -> null
    }
    Box(
        Modifier.size(size).then(if (cd != null) Modifier.semantics { contentDescription = cd } else Modifier),
        contentAlignment = Alignment.Center,
    ) {
        when (kind) {
            RingKind.SPINNER -> CircularProgressIndicator(Modifier.size(size), strokeWidth = stroke, color = accent, trackColor = track)
            else -> {
                // Arc: the time left, or a full ring (open without a number, check mark, notice, warning); a quiet ring is the track only
                val fraction = if (kind == RingKind.WINDOW && window.mode == WindowMode.TIME) window.secondsLeft.toFloat() / window.total else 1f
                val color = when {
                    kind == RingKind.WARNING || (kind == RingKind.WINDOW && window.low) -> warn
                    kind == RingKind.NOTICE -> notice
                    else -> accent
                }
                Canvas(Modifier.size(size)) {
                    val s = stroke.toPx()
                    val d = this.size.minDimension - s
                    val tl = Offset(s / 2, s / 2)
                    drawArc(track, 0f, 360f, false, tl, Size(d, d), style = Stroke(s))
                    if (kind != RingKind.EMPTY && kind != RingKind.QUIET) drawArc(color, -90f, 360f * fraction, false, tl, Size(d, d), style = Stroke(s, cap = StrokeCap.Round))
                }
                val iconSize = size / 2.4f
                when {
                    kind == RingKind.WINDOW && window.mode == WindowMode.TIME ->
                        // Fixed size (not scaled by the font setting) so "10:00" always fits inside the ring
                        Text(
                            stringResource(R.string.vehicle_pair_ring_time, window.secondsLeft / 60, window.secondsLeft % 60),
                            style = MaterialTheme.typography.headlineMedium,
                            fontSize = fixedSp(PairingLayout.countdownTextDp(size.value)),
                            color = if (window.low) warn else MaterialTheme.colorScheme.onSurface,
                            maxLines = 1,
                        )
                    kind == RingKind.WINDOW -> Icon(Icons.Default.Bluetooth, null, Modifier.size(iconSize), tint = accent)
                    kind == RingKind.CHECK -> Icon(Icons.Default.Check, null, Modifier.size(iconSize), tint = accent)
                    kind == RingKind.WARNING -> Icon(Icons.Default.Warning, null, Modifier.size(iconSize), tint = warn)
                    kind == RingKind.NOTICE -> Icon(Icons.Default.Info, null, Modifier.size(iconSize), tint = notice)
                    kind == RingKind.QUIET -> Icon(Icons.Default.BluetoothDisabled, null, Modifier.size(iconSize), tint = MaterialTheme.colorScheme.onSurfaceVariant)
                    kind == RingKind.EMPTY -> Icon(Icons.Default.Search, null, Modifier.size(iconSize), tint = MaterialTheme.colorScheme.onSurfaceVariant)
                    else -> Unit
                }
            }
        }
    }
}

@Composable
private fun PairingMessage(view: PairingView, onChoose: (String?) -> Unit, modifier: Modifier, centered: Boolean, wide: Boolean) {
    val align = if (centered) TextAlign.Center else TextAlign.Start
    Column(
        modifier,
        verticalArrangement = Arrangement.spacedBy(8.dp),
        horizontalAlignment = if (centered) Alignment.CenterHorizontally else Alignment.Start,
    ) {
        Text(
            stringResource(pairingTitleRes(view.state)),
            style = MaterialTheme.typography.headlineSmall,
            textAlign = align,
            maxLines = if (wide) 2 else 3,
            overflow = TextOverflow.Ellipsis,
        )
        val help = pairingHelpRes(view.state)
        Text(
            if (pairingHelpTakesName(view.state)) stringResource(help, view.subject ?: "") else stringResource(help),
            style = MaterialTheme.typography.bodyLarge,
            textAlign = align,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            // The narrow body scrolls, so its help is never cut
            maxLines = if (wide) 3 else Int.MAX_VALUE,
            overflow = TextOverflow.Ellipsis,
        )
        if (view.adapters.isNotEmpty()) {
            Spacer(Modifier.height(4.dp))
            // One adapter: the card shows its name only; several: one card each, the chosen one marked. Narrow: the body scrolls
            val cards = if (wide) Modifier.heightIn(max = 208.dp).verticalScroll(rememberScrollState()) else Modifier.fillMaxWidth()
            Column(cards, verticalArrangement = Arrangement.spacedBy(8.dp)) {
                view.adapters.forEach { AdapterCard(it, view.adapters.size > 1, it.address == view.selected) { onChoose(it.address) } }
            }
        }
    }
}

@Composable
private fun AdapterCard(device: ScannedDevice, choosable: Boolean, selected: Boolean, onClick: () -> Unit) {
    Surface(
        modifier = Modifier.fillMaxWidth().height(64.dp).then(
            if (choosable) Modifier.selectable(selected = selected, role = Role.RadioButton, onClick = onClick) else Modifier,
        ),
        shape = RoundedCornerShape(SettingsDimens.CardRadius),
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
        border = if (selected && choosable) BorderStroke(2.dp, MaterialTheme.colorScheme.primary) else null,
    ) {
        Row(Modifier.padding(horizontal = 16.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(device.label, style = MaterialTheme.typography.titleLarge, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
            if (choosable) RadioButton(selected = selected, onClick = null)
        }
    }
}

@Composable
private fun PairingActions(view: PairingView, onAction: (PairingAction) -> Unit, fullWidth: Boolean) {
    if (view.primary == null && view.secondary == null) {
        if (!fullWidth) Spacer(Modifier.height(SettingsDimens.BarButton))
        return
    }
    val primaryLabel = view.primary?.let { stringResource(pairingActionLabelRes(it, view.state)) }
    val secondaryLabel = view.secondary?.let { stringResource(pairingActionLabelRes(it, view.state)) }
    if (fullWidth) {
        // Narrow: stacked, full width, primary on top; a label may take two lines
        Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            view.primary?.let { a ->
                Button(
                    onClick = { onAction(a) },
                    enabled = view.primaryEnabled,
                    modifier = Modifier.fillMaxWidth().heightIn(min = SettingsDimens.BarButton),
                ) { Text(primaryLabel.orEmpty(), maxLines = 2, textAlign = TextAlign.Center, overflow = TextOverflow.Ellipsis) }
            }
            view.secondary?.let { a ->
                OutlinedButton(
                    onClick = { onAction(a) },
                    modifier = Modifier.fillMaxWidth().heightIn(min = SettingsDimens.ButtonMin),
                    border = BorderStroke(2.dp, MaterialTheme.colorScheme.outline),
                ) { Text(secondaryLabel.orEmpty(), maxLines = 2, textAlign = TextAlign.Center, overflow = TextOverflow.Ellipsis) }
            }
        }
        return
    }
    // The primary button is the filled one at the end; the secondary one is outlined and left of it
    Row(
        Modifier.fillMaxWidth().heightIn(min = SettingsDimens.BarButton),
        horizontalArrangement = Arrangement.spacedBy(16.dp, Alignment.End),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        view.secondary?.let { a ->
            OutlinedButton(
                onClick = { onAction(a) },
                modifier = Modifier.widthIn(min = 140.dp).heightIn(min = SettingsDimens.BarButton),
                border = BorderStroke(2.dp, MaterialTheme.colorScheme.outline),
            ) { Text(secondaryLabel.orEmpty(), maxLines = 2, overflow = TextOverflow.Ellipsis) }
        }
        view.primary?.let { a ->
            Button(onClick = { onAction(a) }, enabled = view.primaryEnabled, modifier = Modifier.widthIn(min = 220.dp).heightIn(min = SettingsDimens.BarButton)) {
                Text(primaryLabel.orEmpty(), maxLines = 2, overflow = TextOverflow.Ellipsis)
            }
        }
    }
}
