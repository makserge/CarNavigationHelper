package com.smsoft.carnavigationhelper.vehicle.ble

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import java.util.UUID

data class ScannedDevice(
    val address: String,
    val name: String?,
    val rssi: Int,
    /** What the adapter advertises about its bond and pairing window (null: not seen, or not an adapter record). */
    val adv: Advertisement? = null,
) {
    // The list shows devices by name; an unnamed one by its address
    val label: String get() = name?.takeIf { it.isNotBlank() } ?: address
}

enum class BondState { NONE, BONDING, BONDED }

interface ScanListener {
    fun onResult(device: ScannedDevice)
    fun onFailed(code: Int)
}

interface ScanTransport {
    // Scans for devices advertising the service. false when the scan could not start
    fun start(serviceUuid: UUID, listener: ScanListener): Boolean
    fun stop()
}

interface BondTransport {
    // Bond state changes of any device, until stop()
    fun start(listener: (address: String, state: BondState) -> Unit)
    fun stop()
    fun bondState(address: String): BondState

    // Starts bonding: the system shows its confirm dialog (LE Secure Connections, Just Works, no code)
    fun createBond(address: String): Boolean

    // The status of the link that failed during the last createBond of [address] (HCI reason, 62 = the adapter never answered;
    // -1 = Android refused to start bonding), null when the link held
    fun lastLinkFailure(address: String): Int? = null

    // Removes the Android bond of [address] (BluetoothDevice.removeBond is hidden API: reflection). false when it did not work
    fun removeBond(address: String): Boolean = false

    // Devices Android holds a bond with whose name looks like a CarNav adapter (the adapter may not advertise at all)
    fun bondedAdapters(): List<ScannedDevice> = emptyList()
}

enum class PairingProblem {
    PERMISSION_MISSING, BLUETOOTH_OFF, SCAN_FAILED, BOND_FAILED,

    // The link to the adapter came up but it did not answer, or nothing happened for a long time: the adapter is probably
    // paired with another device (it accepts one bond only), or is out of range
    ADAPTER_NO_ANSWER,

    // The phone still holds a bond the adapter has forgotten (adapter reset): only "Forget device" in the Android
    // Bluetooth settings helps (there is no public API to remove a bond)
    STALE_BOND,

    // The bonding failed at once (BONDING -> NONE within 2 s, Android status 9 / hciReason 85, shown by Android as "wrong PIN"):
    // the adapter answered Pairing Failed because it still holds a bond (one-bond policy)
    REFUSED,
}

// How the pairing dialog shows one listed device
enum class RowState {
    SELECTABLE,

    // Android already has a bond with it: label, not clickable
    PAIRED,

    // The one being bonded now
    BUSY,

    // Any other row while one is being bonded or the dialog is done
    DISABLED,

    // Bonded here but the adapter forgot it: stays tappable (the tap explains the fix)
    STALE,

    // The adapter is paired with another device and no replace window is open: not selectable, the help text says how
    OTHER,

    // The adapter refuses pairings until it is unplugged and plugged in again
    BLOCKED,

    // The advertisement has another format than this app knows: update the app or the adapter, no pairing offered
    UPDATE_UNKNOWN,

    // No bond and no window (the adapter is normally silent then): nothing to pair with until it is replugged
    CLOSED,

    // Android holds a bond but this app has no adapter stored (forgotten): a tap removes the Android bond, then pairing is clean
    OLD_BOND,
}

data class PairingUi(
    val scanning: Boolean = false,
    val devices: List<ScannedDevice> = emptyList(),
    val pairingAddress: String? = null,
    val problem: PairingProblem? = null,
    val pairedAddress: String? = null,
    /** Listed devices Android already has a bond with. */
    val bonded: Set<String> = emptySet(),
    /** The stored adapter whose bond the adapter lost (see PairingProblem.STALE_BOND), or null. */
    val staleAddress: String? = null,
    /** The adapter that is paired with another device and has its replace window open: the user is asked before it is replaced. */
    val confirmReplace: String? = null,
    /** The app has no adapter stored: a bond Android still holds is an old one (OLD_BOND rows). */
    val orphanBonds: Boolean = false,
    /** Bonded CarNav devices (Android's list), shown as OLD_BOND rows when the scan did not see them. */
    val oldBonds: List<ScannedDevice> = emptyList(),
    /** Devices whose bonding failed twice since the screen was opened: no third try until it is reopened. */
    val exhausted: Set<String> = emptySet(),
    /** Removing the Android bond failed: the user does it in the Android Bluetooth settings. */
    val removeFailed: Boolean = false,
    /** When the bonding request started (wall clock of the controller's [PairingController] nowMs): the countdown of the confirm screen starts here. */
    val pairingStartedAtMs: Long? = null,
) {
    // One state value out of the flags: BONDING(pairingAddress), PAIRED(pairedAddress), else SCANNING / IDLE
    val busy: Boolean get() = pairingAddress != null
    val done: Boolean get() = pairedAddress != null

    fun rowState(address: String): RowState = when {
        pairingAddress != null -> if (address == pairingAddress) RowState.BUSY else RowState.DISABLED
        pairedAddress != null -> if (address == pairedAddress) RowState.PAIRED else RowState.DISABLED
        address in exhausted -> RowState.BLOCKED
        address in bonded -> when {
            address == staleAddress -> RowState.STALE
            orphanBonds -> RowState.OLD_BOND
            else -> RowState.PAIRED
        }
        else -> advRow(devices.firstOrNull { it.address == address }?.adv)
    }

    // From the advertisement alone (no OS bond): nothing seen = selectable as before
    private fun advRow(adv: Advertisement?): RowState = when {
        adv == null -> RowState.SELECTABLE
        adv.compat != AdvCompat.OK -> RowState.UPDATE_UNKNOWN
        adv.blocked -> RowState.BLOCKED
        adv.windowOpen || adv.replaceOpen -> RowState.SELECTABLE
        adv.bonded -> RowState.OTHER
        else -> RowState.CLOSED
    }

    // Pairing this one takes the adapter away from the device it is paired with now
    fun replacesOtherDevice(address: String): Boolean =
        devices.firstOrNull { it.address == address }?.adv?.let { it.bonded && it.replaceOpen } == true
}

// The app's own vehicle link must stay quiet (paused) while the dialog scans or bonds: its pending direct connect to the
// stored adapter stalls the car box's LE scan or takes the adapter's advertisement away. Paired is not included: the
// caller lifts the pause itself right before it connects to the new adapter
fun PairingUi.needsQuietLink(): Boolean = scanning || pairingAddress != null

// The stale-bond address as the pairing dialog should remember it. Taken before the link is paused: pausing disconnects the
// link and that clears its AUTH_FAILED issue. A scan again while paused sees no issue, so the earlier snapshot is kept as
// long as it is still the stored adapter
fun staleBondSnapshot(authFailed: Boolean, storedAddress: String?, previous: String?): String? = when {
    storedAddress == null -> null
    authFailed -> storedAddress
    previous == storedAddress -> previous
    else -> null
}

// The pairing button of the settings: scan by service UUID, list the devices by name, bond the chosen one. The bond
// itself (confirmed in the system dialog) is done by Android; when it reports BONDED the address is handed to
// onPaired, which stores it. Logic only: scanning and bonding are behind ScanTransport / BondTransport (fakes in tests).
class PairingController(
    private val scan: ScanTransport,
    private val bonds: BondTransport,
    private val env: BleEnvironment,
    private val scanPermissionGranted: () -> Boolean,
    private val scheduler: Scheduler,
    private val onPaired: (address: String, name: String?) -> Unit,
    /** The bond generation to remember for the new adapter (from its advertisement), called right before [onPaired]. */
    private val onGenKnown: (address: String, gen: Int?) -> Unit = { _, _ -> },
    /** One scan run (Android may start 5 scans per 30 s: one run per 30 s is safe). */
    private val scanTimeoutMs: Long = 30_000,
    /** The scan repeats in runs of [scanTimeoutMs] until this much time has passed since it was started (the replug takes the user a while). */
    private val totalScanMs: Long = 600_000,
    /** The address whose link failed with AUTH_FAILED (the adapter lost its bond), or null. */
    private val staleBondAddress: () -> String? = { null },
    /**
     * The bonding is given this long (Android itself abandons a bond nobody confirmed after 30 s): without any bonding activity
     * the adapter did not answer; with activity the user did not confirm in time. [dialogTimeoutMs] is extra grace after it.
     */
    private val pairTimeoutMs: Long = BOND_WINDOW_MS,
    private val dialogTimeoutMs: Long = 0,
    /** Nothing found this long after the scan started: the scan is restarted once per dialog session (0 = never). */
    private val restartAfterMs: Long = 8_000,
    private val nowMs: () -> Long = { System.currentTimeMillis() },
    /** Whether the app has an adapter stored. null = not asked (old behaviour). With true no scan runs at all. */
    private val hasStored: (() -> Boolean)? = null,
    private val diag: (String) -> Unit = {},
) {
    private val failCounts = HashMap<String, Int>()
    private val _state = MutableStateFlow(PairingUi())
    val state: StateFlow<PairingUi> = _state.asStateFlow()
    private var scanTimer: Cancelable? = null
    private var sawBonding = false
    private var pairTimer: Cancelable? = null
    private var restartTimer: Cancelable? = null
    // When the scan of this session was started by the user (the repeated runs end [totalScanMs] after it)
    private var scanSessionStartedAt = 0L
    // The one restart of this dialog session is used up (reset by close())
    private var restarted = false
    private var listening = false

    // When createBond was called for the running attempt (null: adopted from a bonding started elsewhere)
    private var bondStartedAt: Long? = null

    private val scanListener = object : ScanListener {
        override fun onResult(device: ScannedDevice) {
            scheduler.post {
                _state.update { s ->
                    val others = s.devices.filter { it.address != device.address }
                    // A later result may lack the name (scan response not seen): keep the name already known
                    val known = s.devices.firstOrNull { it.address == device.address }?.name
                    val knownAdv = s.devices.firstOrNull { it.address == device.address }?.adv
                    // The advertising packet and the scan response arrive apart: the manufacturer data may be in either
                    val merged = device.copy(name = device.name ?: known, adv = device.adv ?: knownAdv)
                    val bondedNow = if (bonds.bondState(device.address) == BondState.BONDED) s.bonded + device.address else s.bonded - device.address
                    s.copy(
                        devices = (others + merged).sortedWith(compareBy({ it.label.lowercase() }, { -it.rssi })),
                        bonded = bondedNow, staleAddress = staleBondAddress(),
                    )
                }
            }
        }

        override fun onFailed(code: Int) {
            scheduler.post {
                stopScanInternal()
                _state.update { it.copy(problem = PairingProblem.SCAN_FAILED) }
            }
        }
    }

    fun startScan() {
        scheduler.post {
            when {
                // Not while a bond attempt runs, and not once the dialog is done: the list and the result stay as they are
                _state.value.busy || _state.value.done -> Unit
                // An adapter is paired already: nothing to search for
                hasStored?.invoke() == true -> Unit
                !scanPermissionGranted() -> _state.update { it.copy(problem = PairingProblem.PERMISSION_MISSING) }
                !env.bluetoothEnabled() -> _state.update { it.copy(problem = PairingProblem.BLUETOOTH_OFF) }
                else -> {
                    stopScanInternal()
                    // Hears a bond completed elsewhere (Android settings) while the dialog scans
                    startListening()
                    val orphan = hasStored?.invoke() == false
                    val old = if (orphan) bonds.bondedAdapters() else emptyList()
                    _state.update {
                        it.copy(
                            scanning = true, devices = emptyList(), problem = null, pairedAddress = null, bonded = old.map { d -> d.address }.toSet(), confirmReplace = null,
                            orphanBonds = orphan, removeFailed = false,
                            oldBonds = old,
                        )
                    }
                    if (!scan.start(BleVehicleLink.UUID_SERVICE, scanListener)) {
                        _state.update { it.copy(scanning = false, problem = PairingProblem.SCAN_FAILED) }
                    } else {
                        scanSessionStartedAt = nowMs()
                        scanTimer = scheduler.postDelayed(minOf(scanTimeoutMs, totalScanMs)) { onScanRunEnd() }
                        if (!restarted && restartAfterMs > 0) restartTimer = scheduler.postDelayed(restartAfterMs) { restartIfEmpty() }
                    }
                }
            }
        }
    }

    // A 30 s run is over: the scan runs again until [totalScanMs] has passed, as long as nothing is being bonded and nothing went wrong
    private fun onScanRunEnd() {
        scanTimer = null
        val s = _state.value
        val left = totalScanMs - (nowMs() - scanSessionStartedAt)
        if (left <= 0 || !s.scanning || s.busy || s.done || s.problem != null || hasStored?.invoke() == true) return stopScanInternal()
        scan.stop()
        if (!scan.start(BleVehicleLink.UUID_SERVICE, scanListener)) {
            stopScanInternal()
            _state.update { it.copy(problem = PairingProblem.SCAN_FAILED) }
            return
        }
        scanTimer = scheduler.postDelayed(minOf(scanTimeoutMs, left)) { onScanRunEnd() }
    }

    // Some controllers report nothing for a scan that was started while the radio was still busy (the link's connect had just
    // been cancelled): a fresh start helps, as "Scan again" did. Once only, and only when nothing was found
    private fun restartIfEmpty() {
        restartTimer = null
        val s = _state.value
        if (restarted || !s.scanning || s.devices.isNotEmpty()) return
        restarted = true
        scan.stop()
        if (!scan.start(BleVehicleLink.UUID_SERVICE, scanListener)) {
            stopScanInternal()
            _state.update { it.copy(problem = PairingProblem.SCAN_FAILED) }
        }
    }

    fun stopScan() {
        scheduler.post { stopScanInternal() }
    }

    private fun stopScanInternal() {
        scanTimer?.cancel()
        scanTimer = null
        restartTimer?.cancel()
        restartTimer = null
        scan.stop()
        _state.update { it.copy(scanning = false) }
    }

    private fun startListening() {
        if (listening) return
        listening = true
        bonds.start { address, bond -> scheduler.post { onBondChange(address, bond) } }
    }

    private fun stopListening() {
        listening = false
        bonds.stop()
    }

    private fun armPairTimer(address: String) {
        pairTimer?.cancel()
        pairTimer = scheduler.postDelayed(pairTimeoutMs) { onPairTimeout(address) }
    }

    // Bond the chosen device. Already bonded: nothing to do but remember it. Ignored while another attempt runs, after the
    // dialog is done, and for a listed row that is not selectable
    fun pair(device: ScannedDevice) = pairInternal(device.address, confirmed = false)

    // The user agreed that the adapter leaves the device it is paired with now
    fun confirmReplace() {
        scheduler.post {
            val address = _state.value.confirmReplace ?: return@post
            pairNow(address, confirmed = true)
        }
    }

    fun cancelReplace() {
        scheduler.post { _state.update { it.copy(confirmReplace = null) } }
    }

    private fun pairInternal(address: String, confirmed: Boolean) {
        scheduler.post { pairNow(address, confirmed) }
    }

    private fun pairNow(address: String, confirmed: Boolean) {
            val ui = _state.value
            if (ui.busy || ui.done) return
            val row = ui.rowState(address)
            if (row == RowState.OLD_BOND) return removeOldBondNow(address)
            if (row != RowState.SELECTABLE && row != RowState.STALE) return
            if (row == RowState.SELECTABLE && !confirmed && ui.replacesOtherDevice(address)) {
                // Asked first: the other device loses the adapter
                _state.update { it.copy(confirmReplace = address, problem = null) }
                return
            }
            val device = ui.devices.firstOrNull { it.address == address } ?: ScannedDevice(address, null, 0)
            _state.update { it.copy(confirmReplace = null) }
            stopScanInternal()
            sawBonding = false
            bondStartedAt = null
            startListening()
            // The OS state is read again right before createBond: the list may be old
            when (bonds.bondState(device.address)) {
                BondState.BONDED -> {
                    if (device.address == staleBondAddress()) {
                        // Storing the address again would fail the same way: the old bond must go first
                        stopListening()
                        _state.update { it.copy(pairingAddress = null, problem = PairingProblem.STALE_BOND) }
                    } else {
                        // Bonded before: the adapter's generation did not move because of this tap
                        finishPairing(device.address, stepped = false)
                    }
                }
                BondState.BONDING -> {
                    // Started elsewhere (Android settings): follow it, no second createBond
                    sawBonding = true
                    bondStartedAt = nowMs()
                    diag("bonding of ${device.address} followed (started elsewhere)")
                    _state.update { it.copy(pairingAddress = device.address, problem = null, pairingStartedAtMs = bondStartedAt) }
                    armPairTimer(device.address)
                }
                BondState.NONE -> {
                    bondStartedAt = nowMs()
                    diag("bonding of ${device.address} requested")
                    _state.update { it.copy(pairingAddress = device.address, problem = null, pairingStartedAtMs = bondStartedAt) }
                    if (!bonds.createBond(device.address)) {
                        failPairing(PairingProblem.BOND_FAILED)
                    } else {
                        armPairTimer(device.address)
                    }
                }
            }
    }

    /** Removes an Android bond the app has no adapter for any more (it was forgotten); the next tap pairs from clean. */
    fun removeOldBond(address: String) {
        scheduler.post { removeOldBondNow(address) }
    }

    private fun removeOldBondNow(address: String) {
        val ok = try { bonds.removeBond(address) } catch (_: Exception) { false }
        diag("old bond $address removed=$ok")
        _state.update {
            if (ok) it.copy(bonded = it.bonded - address, oldBonds = it.oldBonds.filter { d -> d.address != address }, removeFailed = false)
            else it.copy(removeFailed = true)
        }
    }

    private fun failPairing(problem: PairingProblem) {
        _state.value.pairingAddress?.let { a ->
            val n = (failCounts[a] ?: 0) + 1
            failCounts[a] = n
            diag("pairing of $a failed ($problem), try $n, ${sinceBondStart()}")
            if (n >= 2) _state.update { it.copy(exhausted = it.exhausted + a) }
        }
        pairTimer?.cancel()
        pairTimer = null
        stopListening()
        _state.update { it.copy(pairingAddress = null, problem = problem, pairingStartedAtMs = null) }
    }

    private fun sinceBondStart(): String = bondStartedAt?.let { "${nowMs() - it} ms after the bonding request" } ?: "no bonding request time"

    // The bonding is over without a result: no activity = the adapter never answered; in the system dialog = the user or the
    // adapter did not finish it
    private fun onPairTimeout(address: String) {
        pairTimer = null
        if (_state.value.pairingAddress != address) return
        if (!sawBonding) return failPairing(PairingProblem.ADAPTER_NO_ANSWER)
        if (dialogTimeoutMs <= 0) return failPairing(PairingProblem.BOND_FAILED)
        pairTimer = scheduler.postDelayed(dialogTimeoutMs) {
            pairTimer = null
            if (_state.value.pairingAddress == address) failPairing(PairingProblem.BOND_FAILED)
        }
    }

    private fun onBondChange(address: String, bond: BondState) {
        val ui = _state.value
        diag("bond state of $address: $bond" + if (address == ui.pairingAddress) ", ${sinceBondStart()}" else "")
        if (address != ui.pairingAddress) {
            if (ui.busy || ui.done) return
            if (ui.devices.any { it.address == address }) {
                when (bond) {
                    // Bonded elsewhere while the dialog is open: it is paired, the scan stops
                    BondState.BONDED -> if (ui.scanning) finishPairing(address) else _state.update { it.copy(bonded = it.bonded + address) }
                    BondState.NONE -> _state.update { it.copy(bonded = it.bonded - address) }
                    BondState.BONDING -> Unit
                }
            }
            return
        }
        when (bond) {
            BondState.BONDING -> sawBonding = true
            BondState.BONDED -> finishPairing(address)
            BondState.NONE -> {
                val link = bonds.lastLinkFailure(address)
                if (sawBonding || link != null) {
                    // The link dropped (the adapter did not answer) vs the bonding itself failed (refused, denied, keys)
                    val quick = bondStartedAt?.let { nowMs() - it <= REFUSED_WITHIN_MS } == true
                    failPairing(
                        when {
                            link != null && link != -1 -> PairingProblem.ADAPTER_NO_ANSWER
                            sawBonding && quick -> PairingProblem.REFUSED
                            else -> PairingProblem.BOND_FAILED
                        },
                    )
                }
            }
        }
    }

    private fun finishPairing(address: String, stepped: Boolean = true) {
        pairTimer?.cancel()
        pairTimer = null
        stopScanInternal()
        stopListening()
        val shown = _state.value.devices.firstOrNull { it.address == address }
        val name = shown?.name
        // What the adapter advertised before the pairing, plus the step the pairing itself makes (a new bond, or a replacement)
        val gen = shown?.adv?.takeIf { it.compat == AdvCompat.OK }?.let {
            (it.gen + if (stepped) AdapterWire.GEN_STEP_ON_BOND else 0) and AdapterWire.GEN_MASK
        }
        if (_state.value.pairingAddress == address) diag("pairing of $address succeeded, ${sinceBondStart()}")
        _state.update { it.copy(pairingAddress = null, pairedAddress = address, problem = null, pairingStartedAtMs = null) }
        onGenKnown(address, gen)
        onPaired(address, name)
    }

    // Screen left: stop scanning and listening
    fun close() {
        scheduler.post {
            stopScanInternal()
            pairTimer?.cancel()
            pairTimer = null
            stopListening()
            restarted = false
            failCounts.clear()
            // The next dialog session starts clean (a finished or failed one must not show its old result)
            _state.value = PairingUi()
        }
    }

    companion object {
        private const val REFUSED_WITHIN_MS = 2_000L

        /** Android abandons a pairing nobody confirmed after 30 s (BluetoothBondStateMachine status 9); the confirm screen counts the same time. */
        const val BOND_WINDOW_MS = 30_000L
    }
}
