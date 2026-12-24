package com.smsoft.carnavigationhelper.vehicle.ui

import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import com.smsoft.carnavigationhelper.R
import com.smsoft.carnavigationhelper.ui.composable.ActionButtons
import com.smsoft.carnavigationhelper.ui.composable.NavRow
import com.smsoft.carnavigationhelper.ui.composable.SettingsButton
import com.smsoft.carnavigationhelper.ui.composable.SettingsDescription
import com.smsoft.carnavigationhelper.ui.composable.SettingsDimens
import com.smsoft.carnavigationhelper.ui.composable.SettingsTone
import com.smsoft.carnavigationhelper.ui.composable.StatusLine
import com.smsoft.carnavigationhelper.ui.composable.isWideSettings
import com.smsoft.carnavigationhelper.ui.composable.RadioGroup
import com.smsoft.carnavigationhelper.ui.composable.RadioRow
import com.smsoft.carnavigationhelper.ui.composable.SettingsHeader
import com.smsoft.carnavigationhelper.ui.composable.HideSystemBarsInDialog
import com.smsoft.carnavigationhelper.vehicle.AdapterChoice
import com.smsoft.carnavigationhelper.vehicle.SwitchingVehicleLink
import com.smsoft.carnavigationhelper.vehicle.VehicleConfig
import com.smsoft.carnavigationhelper.vehicle.VehicleSettings
import com.smsoft.carnavigationhelper.vehicle.WebSwitchMessage
import com.smsoft.carnavigationhelper.vehicle.LinkState
import com.smsoft.carnavigationhelper.vehicle.WebSwitchRules
import com.smsoft.carnavigationhelper.vehicle.WebSwitchSender
import com.smsoft.carnavigationhelper.vehicle.WebSwitchUi
import com.smsoft.carnavigationhelper.vehicle.ble.AdapterWire
import com.smsoft.carnavigationhelper.vehicle.ble.AdapterForget
import com.smsoft.carnavigationhelper.vehicle.ble.AdapterMismatch
import com.smsoft.carnavigationhelper.vehicle.ble.ForgetOutcome
import com.smsoft.carnavigationhelper.vehicle.ble.ReplacedDetector
import com.smsoft.carnavigationhelper.ui.composable.SwitchRow
import com.smsoft.carnavigationhelper.vehicle.ble.AndroidBondTransport
import com.smsoft.carnavigationhelper.vehicle.ble.AndroidScanTransport
import com.smsoft.carnavigationhelper.vehicle.ble.BleEnvironment
import com.smsoft.carnavigationhelper.vehicle.ble.BlePermissions
import com.smsoft.carnavigationhelper.vehicle.ble.PairingController
import com.smsoft.carnavigationhelper.vehicle.ble.PairingProblem
import com.smsoft.carnavigationhelper.vehicle.ble.PairingUi
import com.smsoft.carnavigationhelper.vehicle.ble.RowState
import androidx.compose.ui.draw.alpha
import com.smsoft.carnavigationhelper.vehicle.ble.ScannedDevice
import com.smsoft.carnavigationhelper.vehicle.ble.Scheduler
import com.smsoft.carnavigationhelper.vehicle.ble.needsQuietLink
import com.smsoft.carnavigationhelper.vehicle.ble.staleBondSnapshot
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import javax.inject.Inject

@HiltViewModel
class VehicleSettingsViewModel @Inject constructor(
    @ApplicationContext private val context: Context,
    private val settings: VehicleSettings,
    private val scheduler: Scheduler,
    env: BleEnvironment,
    private val link: com.smsoft.carnavigationhelper.vehicle.VehicleLink,
    private val switching: SwitchingVehicleLink,
) : ViewModel() {

    val config: StateFlow<VehicleConfig?> = settings.config

    // The vehicle link is paused while the pairing dialog scans or bonds (see needsQuietLink). All of this runs on the
    // main thread (the view model and the pairing scheduler)
    private var pauseHeld = false
    // Between "Pair adapter" and the scan really starting (the link is being taken down): the dialog shows scanning already
    private val preparing = MutableStateFlow(false)
    private var prepareJob: Job? = null
    // The stale-bond address seen when the scan started (pausing the link clears the AUTH_FAILED it is read from)
    private var staleSnapshot: String? = null
    // A pair() posted to the scheduler but not run yet: a state change queued before it must not lift the pause it just took
    private var pairStarting = false
    // onPaired is storing the new adapter: it lifts the pause itself, right before it connects. A flag, not the state's
    // pairedAddress: that stays set after the pairing, and a later scan that cannot start (permission, Bluetooth off) keeps it
    private var handingOver = false
    // The bond generation read from the advertisement of the adapter being paired (stored with the address by onPaired)
    private var pendingGen: Pair<String, Int?>? = null
    // Another device took the adapter over (its advertised bond generation differs from the stored one)
    val replaced = MutableStateFlow(false)
    private val replacedDetector = ReplacedDetector(AndroidScanTransport(context, scheduler), scheduler)
    private var checkedIssue: com.smsoft.carnavigationhelper.vehicle.LinkIssue? = null

    private val bondTransport = AndroidBondTransport(context)

    // What the app has seen of the adapter's pairing window (the ring of the pairing screen)
    private val clock = PairingWindowClock()
    fun windowView(address: String?, nowMs: Long): WindowView = clock.view(nowMs, address)

    private val pairing = PairingController(
        scan = AndroidScanTransport(context, scheduler) { com.smsoft.carnavigationhelper.diag.AnnounceDiagLog.get(context).event(it) },
        bonds = bondTransport,
        hasStored = { settings.config.value?.adapterAddress != null },
        diag = { com.smsoft.carnavigationhelper.diag.AnnounceDiagLog.get(context).event(it) },
        env = env,
        scanPermissionGranted = { hasPermissions(context, BlePermissions.forScan(Build.VERSION.SDK_INT)) },
        scheduler = scheduler,
        onGenKnown = { address, gen -> pendingGen = address to gen },
        onPaired = { address, name ->
            staleSnapshot = null
            replaced.value = false
            handingOver = true
            viewModelScope.launch {
                try {
                    settings.setPaired(address, name, pendingGen?.takeIf { it.first == address }?.second)
                    // The link only knows the new address once the settings flow has it: then it connects at once (it gave up with
                    // NOT_PAIRED before, and nothing woke it again)
                    kotlinx.coroutines.withTimeoutOrNull(3_000) { settings.config.first { it?.adapterAddress == address } }
                } finally {
                    // Unpaused only now, so the link does not come back to the old address first
                    handingOver = false
                    liftPause()
                }
                link.connect()
            }
        },
        // A link that failed with AUTH_FAILED means the phone holds a bond the adapter has lost. The snapshot of startScan,
        // not the live issue: the paused link has no issue any more
        staleBondAddress = { staleSnapshot },
    )

    // While the link is being taken down the dialog already shows the scan, so the button reacts at once
    val pairingState: StateFlow<PairingUi> = combine(pairing.state, preparing) { s, p ->
        if (p) s.copy(scanning = true, devices = emptyList(), problem = null, pairedAddress = null) else s
    }.stateIn(viewModelScope, SharingStarted.Eagerly, PairingUi())

    init {
        viewModelScope.launch {
            link.controlResults.collect { r ->
                val m = WebSwitchRules.message(r)
                if (m != WebSwitchMessage.NONE) _webMessage.value = m
            }
        }
        viewModelScope.launch(Dispatchers.Main) { link.issue.collect { onLinkIssue(it) } }
        // Dispatchers.Main, not the immediate one: the collector runs after the pairing step that changed the state has
        // finished, so a passing state inside one step (pair() stops the scan before it sets pairingAddress) is not seen
        viewModelScope.launch(Dispatchers.Main) {
            pairing.state.collect {
                clock.observe(System.currentTimeMillis(), it.devices)
                liftIfIdle()
            }
        }
    }

    // The scan ended, or the bonding failed, without a new adapter: the link may come back. Paired is left to onPaired
    private fun liftIfIdle() {
        val s = pairing.state.value
        if (!preparing.value && !pairStarting && !handingOver && !s.needsQuietLink()) liftPause()
    }

    // The link failed in the way a replaced device sees it: one short scan tells whether another device has the adapter now
    private fun onLinkIssue(issue: com.smsoft.carnavigationhelper.vehicle.LinkIssue?) {
        if (issue == null) {
            if (link.connectionState.value == com.smsoft.carnavigationhelper.vehicle.LinkState.CONNECTED) replaced.value = false
            return
        }
        val lost = issue.problem == com.smsoft.carnavigationhelper.vehicle.LinkProblem.ADAPTER_NO_ANSWER ||
            issue.problem == com.smsoft.carnavigationhelper.vehicle.LinkProblem.AUTH_FAILED ||
            (issue.problem == com.smsoft.carnavigationhelper.vehicle.LinkProblem.GATT_ERROR && issue.code == 0x3E)
        val cfg = settings.config.value
        val address = cfg?.adapterAddress
        val gen = cfg?.adapterGen
        if (!lost || address == null || gen == null || issue == checkedIssue) return
        if (pairing.state.value.needsQuietLink() || !hasPermissions(context, BlePermissions.forScan(Build.VERSION.SDK_INT))) return
        checkedIssue = issue
        // No scan while an adapter is paired: the replaced check (a scan) is not run any more
    }

    private fun liftPause() {
        if (!pauseHeld) return
        pauseHeld = false
        switching.setPaused(PAUSE_OWNER, false)
    }

    // The release button is offered while the link is up and the adapter says it can do it (older firmware cannot)
    val canRelease: StateFlow<Boolean> = kotlinx.coroutines.flow.combine(link.connectionState, link.deviceInfo) { state, info ->
        state == com.smsoft.carnavigationhelper.vehicle.LinkState.CONNECTED && info?.hasBondRelease == true
    }.stateIn(viewModelScope, kotlinx.coroutines.flow.SharingStarted.WhileSubscribed(5_000), false)

    // ---- Wi-Fi and web page switch of the adapter ----
    val webUi: StateFlow<WebSwitchUi> = combine(link.connectionState, link.deviceInfo, link.status) { state, info, status ->
        WebSwitchRules.ui(state, info, status)
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), WebSwitchUi.HIDDEN)

    private val _webMessage = MutableStateFlow(WebSwitchMessage.NONE)
    val webMessage: StateFlow<WebSwitchMessage> = _webMessage
    private val webSender = WebSwitchSender(send = { link.send(it) }, nowMs = { System.currentTimeMillis() })

    // mode: AdapterWire.WEB_MODE_OFF / ON / ON_ONCE. The state shown follows the Status flags, not this call
    fun setWeb(mode: Int) {
        _webMessage.value = WebSwitchMessage.NONE
        if (webSender.set(mode) == WebSwitchSender.Outcome.TOO_SOON) _webMessage.value = WebSwitchMessage.WAIT
    }

    fun confirmReplace() {
        pairStarting = true
        pairing.confirmReplace()
        scheduler.post {
            pairStarting = false
            liftIfIdle()
        }
    }

    fun cancelReplace() = pairing.cancelReplace()

    // Releases the adapter's bond so another device (the car box, a new phone) can pair: the command goes out, then this app forgets
    // the adapter too. The Android bond of this phone is removed by the user in the Bluetooth settings (the note under the buttons)
    fun releaseAdapter() {
        link.releaseBond()
        viewModelScope.launch {
            kotlinx.coroutines.delay(1_500)    // the write is answered at once; the adapter drops the link 300 ms later
            forget(adapterReleased = true)
        }
    }


    fun setChoice(choice: AdapterChoice) {
        viewModelScope.launch { settings.setChoice(choice) }
    }

    // The link's own direct connect to the stored adapter (pending up to 20 s, retried) stalls the car box's LE scan or
    // takes the adapter's advertisement: the link is paused first, then the scan starts
    fun startScan() {
        // An adapter is paired: no scan at all
        if (settings.config.value?.adapterAddress != null) return
        // Before the pause: pausing disconnects the link, which clears the AUTH_FAILED issue
        staleSnapshot = staleBondSnapshot(
            authFailed = link.issue.value?.problem == com.smsoft.carnavigationhelper.vehicle.LinkProblem.AUTH_FAILED,
            storedAddress = settings.config.value?.adapterAddress,
            previous = staleSnapshot,
        )
        clock.reset(System.currentTimeMillis())
        prepareJob?.cancel()
        preparing.value = true
        pauseHeld = true
        prepareJob = viewModelScope.launch {
            // Not the full OTA wait: a link that does not report down soon only delays the scan, the pause holds anyway
            switching.pauseAndWait(PAUSE_OWNER, timeoutMs = 3_000)
            pairing.startScan()
            // Runs after the scan start on the same scheduler: the controller's state is the real one from here on
            scheduler.post {
                preparing.value = false
                liftIfIdle()
            }
        }
    }

    // An adapter picked after the scan had ended (its timeout lifted the pause and the link came back): the link goes
    // quiet again for the bonding
    fun pair(device: ScannedDevice) {
        if (!pauseHeld) {
            pauseHeld = true
            switching.setPaused(PAUSE_OWNER, true)
        }
        pairStarting = true
        pairing.pair(device)
        // Runs after the pair step on the same scheduler: a step that left nothing to do may not change the state at all (the
        // stale bond picked a second time), so no collector would lift the pause taken above
        scheduler.post {
            pairStarting = false
            liftIfIdle()
        }
    }

    // Dialog closed (or gone): the scan stops and the link is free again
    fun closePairing() {
        clock.reset(System.currentTimeMillis())
        prepareJob?.cancel()
        prepareJob = null
        preparing.value = false
        pairing.close()
        liftPause()
    }

    // Forget: stops the link's retries, clears the stored adapter, removes the Android bond (hidden API, may fail: the user is
    // told). The adapter's own bond stays: it needs a replug or the release (adapter rules)
    val forgetOutcome = MutableStateFlow<ForgetOutcome?>(null)

    fun forget(adapterReleased: Boolean = false) {
        val address = settings.config.value?.adapterAddress
        staleSnapshot = null
        replaced.value = false
        forgetOutcome.value = AdapterForget.forget(
            address = address,
            stopLink = { link.disconnect() },
            clearStored = { viewModelScope.launch { settings.clearPaired() } },
            adapterReleased = adapterReleased,
            bonds = bondTransport,
            diag = { com.smsoft.carnavigationhelper.diag.AnnounceDiagLog.get(context).event(it) },
        )
    }

    fun dismissForgetNote() {
        forgetOutcome.value = null
    }

    fun removeOldBond(address: String) = pairing.removeOldBond(address)

    // The app and Android disagree about the paired adapter (read again whenever the link or the setting changes)
    val mismatch: StateFlow<AdapterMismatch> = combine(settings.config, link.connectionState) { cfg, _ ->
        AdapterForget.mismatch(cfg?.adapterAddress, cfg?.adapterAddress?.let { bondTransport.bondState(it) != com.smsoft.carnavigationhelper.vehicle.ble.BondState.NONE } ?: false)
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), AdapterMismatch.NONE)

    val linkState = link.connectionState
    val linkIssue = link.issue

    override fun onCleared() {
        replacedDetector.cancel()
        prepareJob?.cancel()
        pairing.close()
        liftPause()
    }

    private companion object {
        const val PAUSE_OWNER = "pairing"
    }
}

private fun hasPermissions(context: Context, permissions: List<String>): Boolean =
    permissions.all { ContextCompat.checkSelfPermission(context, it) == PackageManager.PERMISSION_GRANTED }

// Part of the Settings screen: the real adapter with its pairing button of the real adapter, and the
// entry to the dashboard
@Composable
fun VehicleSettingsSection(
    onOpenDashboard: () -> Unit,
    onOpenFirmware: () -> Unit = {},
    /** Whether the pairing screen is open: it takes over the whole pane (the caller hides its own title then). */
    pairingOpen: Boolean = false,
    onPairingOpenChange: (Boolean) -> Unit = {},
    /** The pane the page scrolls in. The pairing screen does not scroll and is drawn outside of it. */
    pane: @Composable (@Composable ColumnScope.() -> Unit) -> Unit = { Column(Modifier.fillMaxWidth(), content = it) },
) {
    val viewModel: VehicleSettingsViewModel = hiltViewModel()
    val config by viewModel.config.collectAsStateWithLifecycle()
    val pairingState by viewModel.pairingState.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val showPairing = pairingOpen
    var askingPermission by remember { mutableStateOf(false) }
    var chosen by rememberSaveable { mutableStateOf<String?>(null) }
    var showRelease by rememberSaveable { mutableStateOf(false) }
    val canRelease by viewModel.canRelease.collectAsStateWithLifecycle()
    val webUi by viewModel.webUi.collectAsStateWithLifecycle()
    val webMessage by viewModel.webMessage.collectAsStateWithLifecycle()
    val linkState by viewModel.linkState.collectAsStateWithLifecycle()
    val linkIssue by viewModel.linkIssue.collectAsStateWithLifecycle()
    val mismatch by viewModel.mismatch.collectAsStateWithLifecycle()
    val forgetOutcome by viewModel.forgetOutcome.collectAsStateWithLifecycle()
    var showForget by rememberSaveable { mutableStateOf(false) }
    var showWebOff by rememberSaveable { mutableStateOf(false) }
    val choice = config?.choice ?: AdapterChoice.REAL
    if (showWebOff) {
        AlertDialog(
            onDismissRequest = { showWebOff = false },
            title = { HideSystemBarsInDialog(); Text(stringResource(R.string.vehicle_web_off_title)) },
            text = { Text(stringResource(R.string.vehicle_web_off_text)) },
            confirmButton = {
                TextButton(onClick = {
                    showWebOff = false
                    viewModel.setWeb(AdapterWire.WEB_MODE_OFF)
                }) { Text(stringResource(R.string.vehicle_web_off_confirm)) }
            },
            dismissButton = { TextButton(onClick = { showWebOff = false }) { Text(stringResource(R.string.vehicle_close)) } },
        )
    }
    if (showForget) {
        AlertDialog(
            onDismissRequest = { showForget = false },
            title = { HideSystemBarsInDialog(); Text(stringResource(R.string.vehicle_forget_title)) },
            text = { Text(stringResource(R.string.vehicle_forget_text)) },
            confirmButton = {
                TextButton(onClick = {
                    showForget = false
                    viewModel.forget()
                }) { Text(stringResource(R.string.vehicle_forget_confirm)) }
            },
            dismissButton = { TextButton(onClick = { showForget = false }) { Text(stringResource(R.string.vehicle_close)) } },
        )
    }
    if (showRelease) {
        AlertDialog(
            onDismissRequest = { showRelease = false },
            title = { HideSystemBarsInDialog(); Text(stringResource(R.string.vehicle_release_title)) },
            text = { Text(stringResource(R.string.vehicle_release_text)) },
            confirmButton = {
                TextButton(onClick = {
                    showRelease = false
                    viewModel.releaseAdapter()
                }) { Text(stringResource(R.string.vehicle_release_confirm)) }
            },
            dismissButton = { TextButton(onClick = { showRelease = false }) { Text(stringResource(R.string.vehicle_close)) } },
        )
    }

    val permissionLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        // startScan shows PERMISSION_MISSING itself when the answer was no
        askingPermission = false
        viewModel.startScan()
    }

    if (showPairing) {
        PairingTakeover(viewModel, pairingState, chosen, askingPermission, { chosen = it }, permissionLauncher, { askingPermission = it }, onPairingOpenChange)
        return
    }
    pane {
        // Bluetooth, or the same adapter wired to the CM4 box; everything below the choice is Bluetooth only
        SettingsHeader(stringResource(R.string.vehicle_adapter_title))
        RadioGroup {
            RadioRow(stringResource(R.string.vehicle_adapter_real), choice == AdapterChoice.REAL, { viewModel.setChoice(AdapterChoice.REAL) })
            RadioRow(stringResource(R.string.vehicle_adapter_uart), choice == AdapterChoice.UART, { viewModel.setChoice(AdapterChoice.UART) })
        }
        if (choice == AdapterChoice.REAL) {
            val address = config?.adapterAddress
            val name = config?.adapterName ?: address
            if (address == null) {
                // Not paired: the button opens the pairing dialog, which is the only place that scans
                StatusLine(stringResource(R.string.vehicle_adapter_none), SettingsTone.Neutral)
                ActionButtons {
                    SettingsButton(
                        text = stringResource(R.string.vehicle_pair_button),
                        primary = true,
                        onClick = {
                            onPairingOpenChange(true)
                            val needed = BlePermissions.forScan(Build.VERSION.SDK_INT)
                            if (hasPermissions(context, needed)) viewModel.startScan()
                            else {
                                askingPermission = true
                                permissionLauncher.launch(needed.toTypedArray())
                            }
                        },
                    )
                }
            } else {
                // Paired: only this row. No scan, no list of other adapters
                val connected = linkState == com.smsoft.carnavigationhelper.vehicle.LinkState.CONNECTED
                val linkLine = when {
                    connected -> stringResource(R.string.vehicle_link_connected)
                    linkIssue != null -> stringResource(R.string.vehicle_link_not_connected_err, issueText(linkIssue!!))
                    else -> stringResource(R.string.vehicle_link_not_connected)
                }
                StatusLine(
                    stringResource(R.string.vehicle_adapter_row, name ?: address, AdapterForget.addressTail(address)) + "\n" + linkLine,
                    if (connected) SettingsTone.Ok else SettingsTone.Neutral,
                )
                if (mismatch == AdapterMismatch.APP_ONLY) {
                    Text(
                        stringResource(R.string.vehicle_mismatch_app_only),
                        color = MaterialTheme.colorScheme.error,
                        modifier = Modifier.padding(top = SettingsDimens.RowGap),
                    )
                }
                ActionButtons {
                    SettingsButton(text = stringResource(R.string.vehicle_forget_button), onClick = { showForget = true })
                    if (canRelease) {
                        SettingsButton(text = stringResource(R.string.vehicle_release_button), onClick = { showRelease = true })
                    }
                }
            }
            forgetOutcome?.let { o ->
                if (address == null) {
                    if (o.adapterHoldsBond) SettingsDescription(stringResource(R.string.vehicle_forget_adapter_holds), modifier = Modifier.padding(top = SettingsDimens.RowGap), maxLines = Int.MAX_VALUE)
                    if (!o.osBondGone) Text(stringResource(R.string.vehicle_forget_os_failed), color = MaterialTheme.colorScheme.error)
                }
            }
        }
        if (choice == AdapterChoice.REAL && webUi.visible) {
            SwitchRow(
                title = stringResource(R.string.vehicle_web_switch),
                checked = !webUi.off,
                onChange = { on -> if (on) viewModel.setWeb(AdapterWire.WEB_MODE_ON) else showWebOff = true },
                description = stringResource(
                    when {
                        webUi.off -> R.string.vehicle_web_off
                        webUi.apUp -> R.string.vehicle_web_on_up
                        else -> R.string.vehicle_web_on_down
                    },
                    webUi.network,
                ),
            )
            if (webUi.onceOffered) {
                ActionButtons {
                    SettingsButton(text = stringResource(R.string.vehicle_web_once), onClick = { viewModel.setWeb(AdapterWire.WEB_MODE_ON_ONCE) })
                }
            }
            val msg = when (webMessage) {
                WebSwitchMessage.BUSY -> R.string.vehicle_web_busy
                WebSwitchMessage.FAILED -> R.string.vehicle_web_failed
                WebSwitchMessage.WAIT -> R.string.vehicle_web_wait
                WebSwitchMessage.NONE -> null
            }
            if (msg != null) Text(stringResource(msg), color = MaterialTheme.colorScheme.error)
        }
        Spacer(Modifier.height(SettingsDimens.RowGap))
        NavRow(title = stringResource(R.string.vehicle_open_dashboard), onClick = onOpenDashboard)
        // Adapter firmware update (OTA): only for the real adapter
        if (choice == AdapterChoice.REAL) {
            NavRow(
                title = stringResource(R.string.ota_row_title),
                description = stringResource(R.string.ota_row_hint),
                onClick = onOpenFirmware,
            )
        }
    }
}
