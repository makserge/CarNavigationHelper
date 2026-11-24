package com.smsoft.carnavigationhelper.vehicle.ble

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import java.util.UUID

data class ScannedDevice(val address: String, val name: String?, val rssi: Int) {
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

    // Starts bonding: the system shows its passkey dialog (LE Secure Connections, passkey entry, design section 3)
    fun createBond(address: String): Boolean
}

enum class PairingProblem {
    PERMISSION_MISSING, BLUETOOTH_OFF, SCAN_FAILED, BOND_FAILED,

    // The phone still holds a bond the adapter has forgotten (adapter reset): only "Forget device" in the Android
    // Bluetooth settings helps (there is no public API to remove a bond)
    STALE_BOND,
}

data class PairingUi(
    val scanning: Boolean = false,
    val devices: List<ScannedDevice> = emptyList(),
    val pairingAddress: String? = null,
    val problem: PairingProblem? = null,
    val pairedAddress: String? = null,
)

// The pairing button of the settings: scan by service UUID, list the devices by name, bond the chosen one. The bond
// itself (passkey typed in the system dialog) is done by Android; when it reports BONDED the address is handed to
// onPaired, which stores it. Logic only: scanning and bonding are behind ScanTransport / BondTransport (fakes in tests).
class PairingController(
    private val scan: ScanTransport,
    private val bonds: BondTransport,
    private val env: BleEnvironment,
    private val scanPermissionGranted: () -> Boolean,
    private val scheduler: Scheduler,
    private val onPaired: (address: String, name: String?) -> Unit,
    private val scanTimeoutMs: Long = 30_000,
    /** The address whose link failed with AUTH_FAILED (the adapter lost its bond), or null. */
    private val staleBondAddress: () -> String? = { null },
) {
    private val _state = MutableStateFlow(PairingUi())
    val state: StateFlow<PairingUi> = _state.asStateFlow()
    private var scanTimer: Cancelable? = null
    private var sawBonding = false

    private val scanListener = object : ScanListener {
        override fun onResult(device: ScannedDevice) {
            scheduler.post {
                _state.update { s ->
                    val others = s.devices.filter { it.address != device.address }
                    // A later result may lack the name (scan response not seen): keep the name already known
                    val known = s.devices.firstOrNull { it.address == device.address }?.name
                    val merged = device.copy(name = device.name ?: known)
                    s.copy(devices = (others + merged).sortedWith(compareBy({ it.label.lowercase() }, { -it.rssi })))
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
                !scanPermissionGranted() -> _state.update { it.copy(problem = PairingProblem.PERMISSION_MISSING) }
                !env.bluetoothEnabled() -> _state.update { it.copy(problem = PairingProblem.BLUETOOTH_OFF) }
                else -> {
                    stopScanInternal()
                    _state.update { it.copy(scanning = true, devices = emptyList(), problem = null, pairedAddress = null) }
                    if (!scan.start(BleVehicleLink.UUID_SERVICE, scanListener)) {
                        _state.update { it.copy(scanning = false, problem = PairingProblem.SCAN_FAILED) }
                    } else {
                        scanTimer = scheduler.postDelayed(scanTimeoutMs) { stopScanInternal() }
                    }
                }
            }
        }
    }

    fun stopScan() {
        scheduler.post { stopScanInternal() }
    }

    private fun stopScanInternal() {
        scanTimer?.cancel()
        scanTimer = null
        scan.stop()
        _state.update { it.copy(scanning = false) }
    }

    // Bond the chosen device. Already bonded: nothing to do but remember it
    fun pair(device: ScannedDevice) {
        scheduler.post {
            stopScanInternal()
            sawBonding = false
            bonds.start { address, bond -> scheduler.post { onBondChange(address, bond) } }
            if (bonds.bondState(device.address) == BondState.BONDED) {
                if (device.address == staleBondAddress()) {
                    // Storing the address again would fail the same way: the old bond must go first
                    bonds.stop()
                    _state.update { it.copy(pairingAddress = null, problem = PairingProblem.STALE_BOND) }
                    return@post
                }
                finishPairing(device.address)
                return@post
            }
            _state.update { it.copy(pairingAddress = device.address, problem = null) }
            if (!bonds.createBond(device.address)) {
                bonds.stop()
                _state.update { it.copy(pairingAddress = null, problem = PairingProblem.BOND_FAILED) }
            }
        }
    }

    private fun onBondChange(address: String, bond: BondState) {
        if (address != _state.value.pairingAddress) return
        when (bond) {
            BondState.BONDING -> sawBonding = true
            BondState.BONDED -> finishPairing(address)
            BondState.NONE -> if (sawBonding) {
                bonds.stop()
                _state.update { it.copy(pairingAddress = null, problem = PairingProblem.BOND_FAILED) }
            }
        }
    }

    private fun finishPairing(address: String) {
        bonds.stop()
        val name = _state.value.devices.firstOrNull { it.address == address }?.name
        _state.update { it.copy(pairingAddress = null, pairedAddress = address, problem = null) }
        onPaired(address, name)
    }

    // Screen left: stop scanning and listening
    fun close() {
        scheduler.post {
            stopScanInternal()
            bonds.stop()
        }
    }
}
