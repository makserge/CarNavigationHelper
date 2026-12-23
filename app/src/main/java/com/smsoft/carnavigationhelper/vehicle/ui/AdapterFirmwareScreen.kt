package com.smsoft.carnavigationhelper.vehicle.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.smsoft.carnavigationhelper.R
import com.smsoft.carnavigationhelper.ui.composable.ActionButtons
import com.smsoft.carnavigationhelper.ui.composable.Notice
import com.smsoft.carnavigationhelper.ui.composable.RadioGroup
import com.smsoft.carnavigationhelper.ui.composable.RadioRow
import com.smsoft.carnavigationhelper.ui.composable.SettingsBottomBar
import com.smsoft.carnavigationhelper.ui.composable.SettingsButton
import com.smsoft.carnavigationhelper.ui.composable.SettingsDescription
import com.smsoft.carnavigationhelper.ui.composable.SettingsDimens
import com.smsoft.carnavigationhelper.ui.composable.SettingsHeader
import com.smsoft.carnavigationhelper.ui.composable.SettingsTone
import com.smsoft.carnavigationhelper.ui.composable.StatusLine
import com.smsoft.carnavigationhelper.ui.composable.ThickProgressBar
import com.smsoft.carnavigationhelper.vehicle.ota.OtaBlocker
import com.smsoft.carnavigationhelper.vehicle.ota.OtaFormat
import com.smsoft.carnavigationhelper.vehicle.ota.OtaInfo
import com.smsoft.carnavigationhelper.vehicle.ota.OtaLimits
import com.smsoft.carnavigationhelper.vehicle.ota.OtaOutcome
import com.smsoft.carnavigationhelper.vehicle.ota.OtaPackageEntry
import com.smsoft.carnavigationhelper.vehicle.ota.OtaPackageProblem
import com.smsoft.carnavigationhelper.vehicle.ota.OtaPhase
import com.smsoft.carnavigationhelper.vehicle.ota.OtaProblem
import com.smsoft.carnavigationhelper.vehicle.ota.OtaProgress
import com.smsoft.carnavigationhelper.vehicle.ota.OtaRunPhase
import com.smsoft.carnavigationhelper.vehicle.ota.OtaSource
import com.smsoft.carnavigationhelper.vehicle.ota.OtaVersionText

// Settings > Vehicle > Adapter firmware (over-the-air update of the CAN adapter, OTA_PROTOCOL.md CONTRACT v3).
// Plain and large, like the USB import: the adapter, the packages, the safety box, and the bottom bar with Start / Cancel.
@Composable
fun AdapterFirmwareContent(modifier: Modifier = Modifier) {
    val viewModel: AdapterFirmwareViewModel = hiltViewModel()
    val s by viewModel.state.collectAsStateWithLifecycle()
    LaunchedEffect(Unit) { viewModel.onOpen() }
    val run = s.run

    Column(modifier.fillMaxSize()) {
        Column(
            Modifier
                .weight(1f)
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = SettingsDimens.PagePad, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            SettingsDescription(stringResource(R.string.ota_intro), maxLines = Int.MAX_VALUE)
            when (run.phase) {
                OtaRunPhase.QUEUED, OtaRunPhase.RUNNING -> {
                    RunningCard(run.packageName, run.targetVersion, run.progress, queued = run.phase == OtaRunPhase.QUEUED)
                    Notice(stringResource(R.string.ota_safety_text), SettingsTone.Neutral)
                }
                OtaRunPhase.FINISHED -> ResultCard(run.outcome, run.targetVersion, s.packages)
                OtaRunPhase.IDLE -> {
                    AdapterSection(s, onCheck = viewModel::check)
                    if (s.info?.windowOpen != true) WindowHelp()
                    PackagesSection(
                        s.packages, s.selected, s.info, s.folders, onSelect = viewModel::select, onRescan = viewModel::rescan,
                    )
                    if (s.mockWarning) FwNotice(stringResource(R.string.ota_mock_warning), error = true)
                    SafetySection(s.confirmed, onChange = viewModel::setConfirmed, noVehicleData = s.noVehicleData)
                }
            }
        }
        SettingsBottomBar {
            when (run.phase) {
                OtaRunPhase.QUEUED, OtaRunPhase.RUNNING -> Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    // No Cancel once FINISH is sent: the adapter may activate the new image, a cancel could not undo that
                    val cancelAllowed = run.phase == OtaRunPhase.QUEUED || run.progress.cancelAllowed
                    Text(
                        stringResource(if (cancelAllowed) R.string.ota_do_not_drive else R.string.ota_no_cancel_now),
                        modifier = Modifier.fillMaxWidth(),
                        style = MaterialTheme.typography.bodyLarge,
                    )
                    if (cancelAllowed) {
                        SettingsButton(
                            text = stringResource(R.string.ota_cancel),
                            onClick = viewModel::cancel,
                            modifier = Modifier.fillMaxWidth().heightIn(min = SettingsDimens.BarButton),
                        )
                    }
                }
                OtaRunPhase.FINISHED -> Row(verticalAlignment = Alignment.CenterVertically) {
                    Spacer(Modifier.weight(1f))
                    SettingsButton(
                        text = stringResource(R.string.ota_ok),
                        onClick = viewModel::clearResult,
                        primary = true,
                        modifier = Modifier.heightIn(min = SettingsDimens.BarButton).widthIn(min = 160.dp),
                    )
                }
                OtaRunPhase.IDLE -> androidx.compose.foundation.layout.BoxWithConstraints(Modifier.fillMaxWidth()) {
                    val wide = maxWidth > 600.dp
                    val line: @Composable (Modifier) -> Unit = { m ->
                        Text(
                            text = s.startProblem?.let { problemText(it, 0) } ?: blockerLine(s),
                            modifier = m,
                            style = MaterialTheme.typography.bodyLarge,
                            color = if (s.startProblem != null) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface,
                            maxLines = 3,
                        )
                    }
                    val start: @Composable (Modifier) -> Unit = { m ->
                        SettingsButton(
                            text = stringResource(R.string.ota_start),
                            onClick = viewModel::start,
                            primary = true,
                            enabled = s.blocker == null,
                            modifier = m.heightIn(min = SettingsDimens.BarButton),
                        )
                    }
                    // Wide (car) screens: text and button side by side, the bar stays one row high
                    if (wide) Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                        line(Modifier.weight(1f))
                        start(Modifier.widthIn(min = 200.dp))
                    } else Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        line(Modifier.fillMaxWidth())
                        start(Modifier.fillMaxWidth())
                    }
                }
            }
        }
    }
}

// Neutral (outline) frame for a note, error frame for a problem: the text is always readable without colour
@Composable
private fun FwNotice(text: String, error: Boolean = false) {
    Notice(text, if (error) SettingsTone.Error else SettingsTone.Neutral)
}

@Composable
private fun AdapterSection(s: FirmwareUiState, onCheck: () -> Unit) {
    SettingsHeader(stringResource(R.string.ota_adapter_title))
    val info = s.info
    when {
        s.choice != com.smsoft.carnavigationhelper.vehicle.AdapterChoice.REAL ->
            Text(stringResource(R.string.ota_blocker_mock), style = MaterialTheme.typography.bodyLarge)
        !s.paired -> Text(stringResource(R.string.ota_blocker_not_paired), style = MaterialTheme.typography.bodyLarge)
        else -> {
            StatusLine(stringResource(R.string.vehicle_adapter_paired, s.adapterName ?: ""), SettingsTone.Ok)
            when {
                s.checking -> StatusLine(stringResource(R.string.ota_checking))
                s.checkProblem != null -> FwNotice(problemText(s.checkProblem, s.checkProblemCode), error = true)
                info == null -> StatusLine(stringResource(R.string.ota_not_checked))
                else -> InfoLines(info, s.packages)
            }
            if (s.navigating) StatusLine(stringResource(R.string.ota_blocker_navigating), SettingsTone.Notice)
            ActionButtons {
                SettingsButton(
                    text = stringResource(R.string.ota_check),
                    onClick = onCheck,
                    icon = Icons.Default.Refresh,
                    enabled = s.canCheck,
                )
            }
        }
    }
}

@Composable
private fun InfoLines(info: OtaInfo, packages: List<OtaPackageEntry>) {
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(
            stringResource(R.string.ota_running_version, OtaVersionText.of(info.runningVersion, packages)),
            style = MaterialTheme.typography.titleSmall,
        )
        Text(stringResource(R.string.ota_board, OtaFormat.boardName(info.boardId)), style = MaterialTheme.typography.bodyLarge)
        Text(
            if (info.windowOpen) stringResource(R.string.ota_window_open, (info.windowLeftS + 59) / 60) else stringResource(R.string.ota_window_closed),
            style = MaterialTheme.typography.bodyLarge,
        )
        if (info.pendingVerify) Text(stringResource(R.string.ota_on_trial), style = MaterialTheme.typography.bodyLarge)
        if (!info.keys) Text(stringResource(R.string.ota_problem_no_keys), style = MaterialTheme.typography.bodyLarge)
    }
}

// The window is opened on the adapter itself (OTA_PROTOCOL.md section 7): the exact steps
@Composable
private fun WindowHelp() {
    FwNotice(stringResource(R.string.ota_window_help_title) + "\n" + stringResource(R.string.ota_window_help))
}

@Composable
private fun PackagesSection(
    packages: List<OtaPackageEntry>,
    selected: OtaPackageEntry?,
    info: OtaInfo?,
    folders: List<String>,
    onSelect: (OtaPackageEntry) -> Unit,
    onRescan: () -> Unit,
) {
    SettingsHeader(stringResource(R.string.ota_packages_title))
    if (packages.isEmpty()) {
        Text(stringResource(R.string.ota_no_packages), style = MaterialTheme.typography.bodyLarge)
    }
    RadioGroup { packages.forEach { entry -> PackageRow(entry, entry == selected, info, onSelect) } }
    SettingsDescription(
        stringResource(R.string.ota_folder_hint, OtaFormat.EXTENSION, folders.joinToString("\n")),
        maxLines = Int.MAX_VALUE,
    )
    ActionButtons {
        SettingsButton(text = stringResource(R.string.ota_rescan), onClick = onRescan, icon = Icons.Default.Refresh)
    }
}

@Composable
private fun PackageRow(entry: OtaPackageEntry, selected: Boolean, info: OtaInfo?, onSelect: (OtaPackageEntry) -> Unit) {
    val header = entry.header
    val chip = when {
        entry.problem != null -> packageProblemText(entry.problem)
        header == null -> ""
        info == null -> stringResource(R.string.ota_chip_unchecked)
        header.boardId != info.boardId -> stringResource(R.string.ota_chip_other_board)
        entry.isNewerThan(info) -> stringResource(R.string.ota_chip_newer)
        else -> stringResource(R.string.ota_chip_not_newer)
    }
    RadioRow(
        text = header?.let { stringResource(R.string.ota_pkg_title, it.versionStr, OtaFormat.boardName(it.boardId)) } ?: entry.name,
        selected = selected,
        enabled = entry.usable,
        onClick = { onSelect(entry) },
    )
    // Under the radio text (24 dp button + 12 dp gap): the file details and the state of the package
    Column(Modifier.padding(start = 36.dp, bottom = 4.dp)) {
        SettingsDescription(
            stringResource(R.string.ota_pkg_detail, entry.name, formatBytes(entry.size), sourceText(entry.source)) +
                if (header?.testKey == true) " - " + stringResource(R.string.ota_chip_test_key) else "",
            maxLines = Int.MAX_VALUE,
        )
        if (chip.isNotEmpty()) {
            StatusLine(chip, if (entry.problem != null) SettingsTone.Error else SettingsTone.Neutral)
        }
    }
}

@Composable
private fun sourceText(source: OtaSource): String = stringResource(
    when (source) {
        OtaSource.APP_FILES -> R.string.ota_source_app
        OtaSource.INTERNAL -> R.string.ota_source_internal
        OtaSource.STICK -> R.string.ota_source_stick
    },
)

@Composable
private fun SafetySection(confirmed: Boolean, onChange: (Boolean) -> Unit, noVehicleData: Boolean) {
    SettingsHeader(stringResource(R.string.ota_safety_title))
    Text(stringResource(R.string.ota_safety_text), style = MaterialTheme.typography.bodyLarge)
    if (noVehicleData) StatusLine(stringResource(R.string.ota_no_vehicle_data), SettingsTone.Notice)
    Row(
        Modifier
            .fillMaxWidth()
            .heightIn(min = SettingsDimens.RowMin)
            .toggleable(value = confirmed, role = Role.Checkbox, onValueChange = onChange),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Checkbox(checked = confirmed, onCheckedChange = null)
        Text(stringResource(R.string.ota_confirm), modifier = Modifier.padding(start = 12.dp), style = MaterialTheme.typography.bodyLarge)
    }
}

@Composable
private fun blockerLine(s: FirmwareUiState): String = when (val b = s.blocker) {
    null -> stringResource(R.string.ota_ready)
    OtaBlocker.MOCK_ADAPTER -> stringResource(R.string.ota_blocker_mock)
    OtaBlocker.NOT_PAIRED -> stringResource(R.string.ota_blocker_not_paired)
    OtaBlocker.NAVIGATING -> stringResource(R.string.ota_blocker_navigating)
    OtaBlocker.CAR_ACTIVE -> stringResource(R.string.ota_blocker_car_active)
    OtaBlocker.NOT_CHECKED -> if (s.checking) stringResource(R.string.ota_checking) else stringResource(R.string.ota_blocker_not_checked)
    OtaBlocker.RUNNING -> stringResource(R.string.ota_blocker_running)
    OtaBlocker.NO_PACKAGE -> stringResource(R.string.ota_blocker_no_package)
    OtaBlocker.PACKAGE_INVALID -> stringResource(R.string.ota_blocker_package_invalid)
    OtaBlocker.ADAPTER_REFUSES -> s.adapterProblem?.let { problemText(it, 0) } ?: stringResource(R.string.ota_problem_interlock)
    OtaBlocker.NOT_CONFIRMED -> stringResource(R.string.ota_blocker_not_confirmed)
}

@Composable
private fun RunningCard(name: String, target: String, p: OtaProgress, queued: Boolean) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        SettingsHeader(stringResource(R.string.ota_running_title, target.ifEmpty { name }))
        Text(
            if (queued) stringResource(R.string.ota_phase_queued) else phaseText(p.phase),
            style = MaterialTheme.typography.titleSmall,
            fontWeight = FontWeight.SemiBold,
        )
        ThickProgressBar(if (p.totalBytes > 0 && p.phase == OtaPhase.STREAMING) p.ackedBytes.toFloat() / p.totalBytes else null)
        if (p.totalBytes > 0) {
            Text(
                stringResource(R.string.ota_progress_line, p.percent, formatBytes(p.ackedBytes), formatBytes(p.totalBytes)),
                style = MaterialTheme.typography.titleMedium,
            )
            if (p.bytesPerSec > 0 && p.phase == OtaPhase.STREAMING) {
                Text(
                    stringResource(R.string.ota_speed, formatBytes(p.bytesPerSec)) + (p.etaSec?.let { " - " + etaText(it) } ?: ""),
                    style = MaterialTheme.typography.bodyLarge,
                )
            }
        }
        if (p.resumes > 0) Text(stringResource(R.string.ota_resumes, p.resumes), style = MaterialTheme.typography.bodyMedium)
        // CONTRACT v3: FINISH refused by an interlock; nothing is activated, the client asks again, Cancel is offered
        if (p.phase == OtaPhase.FINISH_WAIT && p.blocker != null) FwNotice(problemText(p.blocker, p.blockerCode), error = true)
    }
}

@Composable
private fun etaText(sec: Long): String =
    if (sec >= 60) stringResource(R.string.ota_eta_min, sec / 60, sec % 60) else stringResource(R.string.ota_eta_s, sec)

@Composable
private fun ResultCard(outcome: OtaOutcome?, target: String, packages: List<OtaPackageEntry>) {
    SettingsHeader(stringResource(R.string.ota_result_title))
    when (outcome) {
        is OtaOutcome.Updated -> FwNotice(stringResource(R.string.ota_result_updated, outcome.versionStr.ifEmpty { outcome.fwVersion.toString() }))
        is OtaOutcome.RolledBack -> FwNotice(stringResource(R.string.ota_result_rolled_back, OtaVersionText.of(outcome.runningVersion, packages)), error = true)
        is OtaOutcome.Unconfirmed -> FwNotice(stringResource(R.string.ota_result_unconfirmed, target.ifEmpty { outcome.fwVersion.toString() }), error = true)
        is OtaOutcome.Activated -> {
            FwNotice(stringResource(R.string.ota_result_activated, target.ifEmpty { outcome.fwVersion.toString() }), error = true)
            if (outcome.reason != null) {
                Text(stringResource(R.string.ota_result_not_restarted, problemText(outcome.reason, outcome.code)), style = MaterialTheme.typography.bodyLarge)
            }
        }
        OtaOutcome.Aborted -> FwNotice(stringResource(R.string.ota_result_aborted))
        is OtaOutcome.Failed -> {
            FwNotice(stringResource(R.string.ota_result_failed, problemText(outcome.problem, outcome.code)), error = true)
            if (outcome.newImageMayRun) Text(stringResource(R.string.ota_result_may_run), style = MaterialTheme.typography.bodyLarge)
            else Text(stringResource(R.string.ota_result_old_kept), style = MaterialTheme.typography.bodyLarge)
        }
        null -> Unit
    }
    // The adapter keeps its CAN polling off while a new image is on trial: the vehicle link asks again by itself
    if (outcome is OtaOutcome.Unconfirmed || outcome is OtaOutcome.Activated || (outcome is OtaOutcome.Failed && outcome.newImageMayRun)) {
        Text(stringResource(R.string.ota_result_live_data_note), style = MaterialTheme.typography.bodyMedium)
    }
}

@Composable
private fun phaseText(phase: OtaPhase): String = stringResource(
    when (phase) {
        OtaPhase.IDLE, OtaPhase.CHECKING -> R.string.ota_phase_checking
        OtaPhase.BEGINNING -> R.string.ota_phase_beginning
        OtaPhase.STREAMING -> R.string.ota_phase_streaming
        OtaPhase.RESUMING -> R.string.ota_phase_resuming
        OtaPhase.FINISH_WAIT -> R.string.ota_phase_finish_wait
        OtaPhase.FINISHING -> R.string.ota_phase_finishing
        OtaPhase.REBOOTING -> R.string.ota_phase_rebooting
        OtaPhase.RECONNECTING -> R.string.ota_phase_reconnecting
        OtaPhase.CONFIRMING -> R.string.ota_phase_confirming
        OtaPhase.DONE -> R.string.ota_phase_done
    },
)

private fun formatBytes(bytes: Long): String = when {
    bytes >= 1024L * 1024L -> "%.1f MB".format(bytes / (1024.0 * 1024.0))
    bytes >= 1024L -> "%.1f KB".format(bytes / 1024.0)
    else -> "$bytes B"
}

@Composable
internal fun problemText(problem: OtaProblem, code: Int): String {
    val hex = "0x" + code.toString(16).padStart(4, '0')
    return when (problem) {
        OtaProblem.PACKAGE_REJECTED -> stringResource(R.string.ota_problem_package_rejected, hex)
        OtaProblem.TRANSFER_ERROR -> stringResource(R.string.ota_problem_transfer_error, hex)
        OtaProblem.FLASH -> stringResource(R.string.ota_problem_flash, hex)
        OtaProblem.DEVICE_ABORTED -> stringResource(R.string.ota_problem_device_aborted, hex)
        OtaProblem.BAD_STATE -> stringResource(R.string.ota_problem_bad_state, hex)
        OtaProblem.DEVICE_ERROR -> stringResource(R.string.ota_problem_device_error, hex)
        OtaProblem.MTU_TOO_SMALL -> stringResource(R.string.ota_problem_mtu_small, code, OtaLimits.MIN_MTU)
        OtaProblem.OTHER_VERSION -> stringResource(R.string.ota_problem_other_version, code.toLong() and 0xFFFFFFFFL)
        OtaProblem.PROTOCOL_ERROR -> stringResource(R.string.ota_problem_protocol_error, hex)
        else -> stringResource(
            when (problem) {
                OtaProblem.WINDOW_CLOSED -> R.string.ota_problem_window_closed
                OtaProblem.LINK_NOT_SECURE -> R.string.ota_problem_link_not_secure
                OtaProblem.BUS_ACTIVE -> R.string.ota_problem_bus_active
                OtaProblem.V12_RUNNING -> R.string.ota_problem_v12_running
                OtaProblem.V12_LOW -> R.string.ota_problem_v12_low
                OtaProblem.BUSY -> R.string.ota_problem_busy
                OtaProblem.NO_KEYS -> R.string.ota_problem_no_keys
                OtaProblem.BOARD_MISMATCH -> R.string.ota_problem_board_mismatch
                OtaProblem.TX_ENABLED -> R.string.ota_problem_tx_enabled
                OtaProblem.MOCK_MISMATCH -> R.string.ota_problem_mock_mismatch
                OtaProblem.NOT_NEWER -> R.string.ota_problem_not_newer
                OtaProblem.KEY_UNKNOWN -> R.string.ota_problem_key_unknown
                OtaProblem.SIGNATURE -> R.string.ota_problem_signature
                OtaProblem.HASH -> R.string.ota_problem_hash
                OtaProblem.FWINFO -> R.string.ota_problem_fwinfo
                OtaProblem.TIMEOUT_IDLE -> R.string.ota_problem_timeout_idle
                OtaProblem.TIMEOUT_TOTAL -> R.string.ota_problem_timeout_total
                OtaProblem.NOT_PAIRED -> R.string.ota_problem_not_paired
                OtaProblem.BLUETOOTH_OFF -> R.string.ota_problem_bluetooth_off
                OtaProblem.PERMISSION_MISSING -> R.string.ota_problem_permission
                OtaProblem.CONNECT_FAILED -> R.string.ota_problem_connect_failed
                OtaProblem.SERVICE_MISSING -> R.string.ota_problem_service_missing
                OtaProblem.LINK_LOST -> R.string.ota_problem_link_lost
                OtaProblem.NO_RESPONSE -> R.string.ota_problem_no_response
                OtaProblem.NOT_CONFIRMED -> R.string.ota_problem_not_confirmed
                OtaProblem.INTERLOCK -> R.string.ota_problem_interlock
                OtaProblem.CAR_ACTIVE -> R.string.ota_blocker_car_active
                OtaProblem.INTERRUPTED -> R.string.ota_problem_interrupted
                OtaProblem.CANCELLED -> R.string.ota_problem_cancelled
                OtaProblem.CHUNK_SIZE -> R.string.ota_problem_chunk_size
                else -> R.string.ota_problem_package_unreadable
            },
        )
    }
}

@Composable
private fun packageProblemText(problem: OtaPackageProblem): String = stringResource(
    when (problem) {
        OtaPackageProblem.TOO_SHORT -> R.string.ota_pkgbad_too_short
        OtaPackageProblem.BAD_MAGIC -> R.string.ota_pkgbad_magic
        OtaPackageProblem.BAD_FORMAT -> R.string.ota_pkgbad_format
        OtaPackageProblem.UNKNOWN_BOARD -> R.string.ota_pkgbad_board
        OtaPackageProblem.BAD_IMAGE_SIZE -> R.string.ota_pkgbad_image_size
        OtaPackageProblem.TRUNCATED -> R.string.ota_pkgbad_truncated
        OtaPackageProblem.SIZE_MISMATCH -> R.string.ota_pkgbad_size_mismatch
        OtaPackageProblem.TX_ENABLED -> R.string.ota_pkgbad_tx
        OtaPackageProblem.BAD_FLAGS -> R.string.ota_pkgbad_flags
        OtaPackageProblem.BAD_FIELDS -> R.string.ota_pkgbad_fields
        OtaPackageProblem.HASH_MISMATCH -> R.string.ota_pkgbad_hash
        OtaPackageProblem.BOARD_MISMATCH -> R.string.ota_chip_other_board
        OtaPackageProblem.UNREADABLE -> R.string.ota_pkgbad_unreadable
    },
)
