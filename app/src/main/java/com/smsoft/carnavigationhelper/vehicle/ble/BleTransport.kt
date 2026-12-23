package com.smsoft.carnavigationhelper.vehicle.ble

import java.util.UUID

// The thin seam between the BLE logic (BleVehicleLink, PairingController: unit-tested with fakes) and Android's
// Bluetooth classes (AndroidBle.kt). Everything here is plain Kotlin.

fun interface Cancelable {
    fun cancel()
}

// All logic runs on one thread. The Android implementation is the main looper; the test fake runs tasks by hand
interface Scheduler {
    fun post(task: () -> Unit)
    fun postDelayed(delayMs: Long, task: () -> Unit): Cancelable
}

// Callbacks of one GATT connection, already moved onto the logic thread by the transport
interface GattEvents {
    fun onConnectionChange(connected: Boolean, status: Int)
    fun onMtu(mtu: Int, status: Int)

    // ok = discovery worked; complete = the CarNav service and all five characteristics are there
    fun onServicesDiscovered(ok: Boolean, complete: Boolean)
    fun onRead(uuid: UUID, data: ByteArray, status: Int)
    fun onWrite(uuid: UUID, status: Int)
    fun onNotifyEnabled(uuid: UUID, status: Int)
    fun onNotification(uuid: UUID, data: ByteArray)
}

// One open GATT connection. Each start* returns false when the stack refused to start the operation
interface GattConnection {
    fun requestMtu(mtu: Int): Boolean
    fun discoverServices(): Boolean

    // Drops the cached GATT table of the phone and discovers again (after the adapter's layout changed). false: not possible
    fun refreshAndDiscover(): Boolean = false

    // Whether the discovered table has this characteristic (an adapter reflashed with a new one, the phone's cache is stale)
    fun hasCharacteristic(uuid: UUID): Boolean = true
    fun read(uuid: UUID): Boolean
    fun write(uuid: UUID, data: ByteArray): Boolean
    fun enableNotifications(uuid: UUID): Boolean
    fun disconnect()

    // Releases the Bluetooth resources. Safe to call twice. No event comes after it
    fun close()
}

interface GattTransport {
    // Starts connecting to the bonded device. null when it cannot even be started (permission, bad address)
    fun open(address: String, events: GattEvents): GattConnection?
}

// What the logic needs to know about the phone before it connects
interface BleEnvironment {
    fun bluetoothEnabled(): Boolean
    fun hasPermissions(): Boolean
    fun isBonded(address: String): Boolean
}

// GATT status values the logic reacts to (android.bluetooth.BluetoothGatt constants, repeated here so the logic stays
// free of Android types)
object GattStatus {
    const val SUCCESS = 0
    const val INSUFFICIENT_AUTHENTICATION = 5
    const val INSUFFICIENT_ENCRYPTION = 15
    const val AUTH_FAIL = 137 // 0x89
    const val PIN_OR_KEY_MISSING = 6 // HCI "PIN or key missing" (remote lost the bond)
    const val CONN_TERMINATED_MIC_FAILURE = 61 // 0x3D: encryption MIC failed, typical for a remote that lost its key

    // HCI disconnect reasons of the link (the status of onConnectionStateChange)
    const val HCI_AUTH_FAILURE = 5 // also what the adapter's 1 s encryption guard sends: see BleVehicleLink.onConnectionChange
    const val LINK_NO_ANSWER = 62 // 0x3E: the link came up and the adapter never answered (typical: it ignores a central that is not its bond)

    // The adapter lost the bond (its re-pair gesture) or the phone lost the keys: the link fails with one of these
    fun isLinkKeyLoss(status: Int): Boolean =
        status == PIN_OR_KEY_MISSING || status == CONN_TERMINATED_MIC_FAILURE || status == INSUFFICIENT_ENCRYPTION || status == AUTH_FAIL

    // ATT error codes of a read / write / notification setup (status 5 is also an HCI reason: see the two constants above)
    fun isAuthFailure(status: Int): Boolean =
        status == INSUFFICIENT_AUTHENTICATION || status == INSUFFICIENT_ENCRYPTION ||
            status == AUTH_FAIL || status == PIN_OR_KEY_MISSING || status == CONN_TERMINATED_MIC_FAILURE
}

// Backoff between connection attempts: base x 2^n up to max. The count starts again from the beginning only after a
// link that held for stableMs (a link that connects and falls over at once keeps backing off)
class ReconnectPolicy(
    private val baseMs: Long = 1_000,
    private val maxMs: Long = 60_000,
    private val stableMs: Long = 30_000,
) {
    private var attempt = 0

    // Delay before the next attempt, after a link or an attempt that lasted connectedForMs in the connected state
    fun nextDelayMs(connectedForMs: Long = 0): Long {
        if (connectedForMs >= stableMs) attempt = 0
        val shift = minOf(attempt, 20)
        attempt++
        return minOf(maxMs, baseMs shl shift)
    }

    fun reset() {
        attempt = 0
    }
}
