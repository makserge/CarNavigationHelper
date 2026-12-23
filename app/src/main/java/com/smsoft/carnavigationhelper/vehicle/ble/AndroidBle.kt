package com.smsoft.carnavigationhelper.vehicle.ble

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.BluetoothStatusCodes
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.ParcelUuid
import androidx.core.content.ContextCompat
import java.util.UUID

// The Android side of the BLE client. Kept thin on purpose: no decisions here, only translation between Android's
// Bluetooth classes and the small interfaces of BleTransport.kt / PairingController.kt. Not unit-testable on the JVM,
// so it is the part that needs a phone with an adapter (or a BLE peripheral simulator) to verify.
// Permission checks are done by the callers (BleEnvironment / PairingController); a SecurityException from a revoked
// permission is caught here and reported as a failed operation.

class MainScheduler : Scheduler {
    private val handler = Handler(Looper.getMainLooper())

    override fun post(task: () -> Unit) {
        handler.post(task)
    }

    override fun postDelayed(delayMs: Long, task: () -> Unit): Cancelable {
        val r = Runnable(task)
        handler.postDelayed(r, delayMs)
        return Cancelable { handler.removeCallbacks(r) }
    }
}

private fun Context.bluetoothAdapter(): BluetoothAdapter? =
    (getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager)?.adapter

class AndroidBleEnvironment(
    private val context: Context,
) : BleEnvironment {
    override fun bluetoothEnabled(): Boolean = context.bluetoothAdapter()?.isEnabled == true

    override fun hasPermissions(): Boolean = BlePermissions.forConnect(Build.VERSION.SDK_INT).all {
        ContextCompat.checkSelfPermission(context, it) == PackageManager.PERMISSION_GRANTED
    }

    @SuppressLint("MissingPermission")
    override fun isBonded(address: String): Boolean = try {
        context.bluetoothAdapter()?.getRemoteDevice(address)?.bondState == BluetoothDevice.BOND_BONDED
    } catch (_: SecurityException) {
        false
    } catch (_: IllegalArgumentException) {
        false
    }
}

@SuppressLint("MissingPermission")
class AndroidScanTransport(
    private val context: Context,
    private val scheduler: Scheduler,
    /** Diagnostics: the first results of every scan run, accepted or not (why a device did not show up). */
    private val diag: (String) -> Unit = {},
) : ScanTransport {
    private var callback: ScanCallback? = null

    override fun start(serviceUuid: UUID, listener: ScanListener): Boolean {
        val scanner = context.bluetoothAdapter()?.bluetoothLeScanner ?: return false
        // No ScanFilter: a 128-bit UUID filter is offloaded to the controller, and on the car box's controller that dropped
        // the scan response, so the first result came without the name (or the adapter was not reported at all). The
        // matching is done here instead, on every result: the service UUID or the adapter's name prefix
        val wanted = ParcelUuid(serviceUuid)
        val settings = ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build()
        var seen = 0
        val cb = object : ScanCallback() {
            override fun onScanResult(callbackType: Int, result: ScanResult) {
                val record = result.scanRecord
                val name = record?.deviceName ?: try {
                    result.device.name
                } catch (_: SecurityException) {
                    null
                }
                val hasService = record?.serviceUuids?.contains(wanted) == true
                // The manufacturer data as Android parsed it first, then the raw record (padded layouts)
                val adv = record?.getManufacturerSpecificData(AdapterWire.ADV_COMPANY_ID)?.let { AdvertisementParser.parsePayload(it) }
                    ?: AdvertisementParser.parseScanRecord(record?.bytes)
                val ok = ScanMatcher.accept(hasService, name, adv)
                if (seen++ < DIAG_RESULTS) {
                    diag("scan result ${result.device.address} name=$name uuid=$hasService adv=${adv?.let { "0x%02X gen %d".format(it.flags, it.gen) }} rssi=${result.rssi} ${if (ok) "accepted" else "ignored"}")
                }
                if (!ok) return // someone else's device
                listener.onResult(ScannedDevice(result.device.address, name, result.rssi, adv))
            }

            override fun onScanFailed(errorCode: Int) {
                listener.onFailed(errorCode)
            }
        }
        return try {
            diag("scan start (no filter)")
            scanner.startScan(emptyList<ScanFilter>(), settings, cb)
            callback = cb
            true
        } catch (_: SecurityException) {
            false
        } catch (_: IllegalStateException) {
            false
        }
    }

    override fun stop() {
        val cb = callback ?: return
        callback = null
        try {
            context.bluetoothAdapter()?.bluetoothLeScanner?.stopScan(cb)
        } catch (_: SecurityException) {
        } catch (_: IllegalStateException) {
        }
    }

    companion object {
        // The adapter advertises its name with this prefix (e.g. CarNav-0001), also when its UUID was not seen
        const val ADAPTER_NAME_PREFIX = ScanMatcher.NAME_PREFIX
        private const val DIAG_RESULTS = 12
    }
}

@SuppressLint("MissingPermission")
class AndroidBondTransport(private val context: Context) : BondTransport {
    private var receiver: BroadcastReceiver? = null
    private var stateListener: ((address: String, state: BondState) -> Unit)? = null
    private var failure: Pair<String, Int>? = null

    override fun lastLinkFailure(address: String): Int? = failure?.takeIf { it.first == address }?.second

    override fun start(listener: (address: String, state: BondState) -> Unit) {
        stop()
        stateListener = listener
        failure = null
        val r = object : BroadcastReceiver() {
            override fun onReceive(c: Context, intent: Intent) {
                val device: BluetoothDevice? = if (Build.VERSION.SDK_INT >= 33) {
                    intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE, BluetoothDevice::class.java)
                } else {
                    @Suppress("DEPRECATION")
                    intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE)
                }
                if (device == null) return
                val state = when (intent.getIntExtra(BluetoothDevice.EXTRA_BOND_STATE, BluetoothDevice.ERROR)) {
                    BluetoothDevice.BOND_BONDED -> BondState.BONDED
                    BluetoothDevice.BOND_BONDING -> BondState.BONDING
                    else -> BondState.NONE
                }
                // The helper connection of createBond is not needed once the bonding is over (either way)
                if (state != BondState.BONDING) closeBondGatt()
                listener(device.address, state)
            }
        }
        ContextCompat.registerReceiver(
            context, r, IntentFilter(BluetoothDevice.ACTION_BOND_STATE_CHANGED), ContextCompat.RECEIVER_EXPORTED, // the Bluetooth stack (another uid) sends this protected system broadcast
        )
        receiver = r
    }

    override fun stop() {
        closeBondGatt()
        stateListener = null
        val r = receiver ?: return
        receiver = null
        try {
            context.unregisterReceiver(r)
        } catch (_: IllegalArgumentException) {
        }
    }

    // BluetoothDevice.removeBond() is hidden API: by reflection, false when it is not there or refuses
    override fun removeBond(address: String): Boolean = try {
        val d = context.bluetoothAdapter()?.getRemoteDevice(address)
        when {
            d == null -> false
            d.bondState == BluetoothDevice.BOND_NONE -> true
            else -> (d.javaClass.getMethod("removeBond").invoke(d) as? Boolean) == true
        }
    } catch (_: Exception) {
        false
    }

    override fun bondedAdapters(): List<ScannedDevice> = try {
        context.bluetoothAdapter()?.bondedDevices.orEmpty()
            .filter { it.name?.startsWith("CarNav") == true }
            .map { ScannedDevice(it.address, it.name, 0) }
    } catch (_: Exception) {
        emptyList()
    }

    override fun bondState(address: String): BondState = try {
        when (context.bluetoothAdapter()?.getRemoteDevice(address)?.bondState) {
            BluetoothDevice.BOND_BONDED -> BondState.BONDED
            BluetoothDevice.BOND_BONDING -> BondState.BONDING
            else -> BondState.NONE
        }
    } catch (_: SecurityException) {
        BondState.NONE
    } catch (_: IllegalArgumentException) {
        BondState.NONE
    }

    // A bare createBond() makes Android open its own background connection (slow, default parameters); on the Qualcomm
    // car box that link dropped 0.25 s after it came up (HCI 0x3E) while a phone's BLE app connected fine. So connect
    // directly first (as a GATT client does), then bond over the live link. Falls back to a plain createBond when the
    // direct connection does not come up
    private var bondGatt: BluetoothGatt? = null
    private val bondHandler = Handler(Looper.getMainLooper())

    private var bondTimeout: Runnable? = null

    private fun closeBondGatt() {
        bondTimeout?.let { bondHandler.removeCallbacks(it) }
        bondTimeout = null
        val g = bondGatt ?: return
        bondGatt = null
        try {
            g.close()
        } catch (_: SecurityException) {
        }
    }

    override fun createBond(address: String): Boolean = try {
        val device = context.bluetoothAdapter()?.getRemoteDevice(address)
        if (device == null) {
            false
        } else if (device.bondState != BluetoothDevice.BOND_NONE) {
            // Already bonded, or a bonding is running: a second createBond would break it (and the helper link of the first)
            false
        } else {
            closeBondGatt()
            failure = null
            var bondStarted = false
            fun bondNow() {
                if (bondStarted) return
                bondStarted = true
                bondTimeout?.let { bondHandler.removeCallbacks(it) }
                bondTimeout = null
                val started = try {
                    device.createBond()
                } catch (_: SecurityException) {
                    false
                }
                if (!started) {
                    // Android refused to start bonding: the pairing logic hears it as a failed bond of this device
                    failure = address to -1
                    bondHandler.post { stateListener?.invoke(address, BondState.NONE) }
                }
            }
            val callback = object : BluetoothGattCallback() {
                override fun onConnectionStateChange(g: BluetoothGatt, status: Int, newState: Int) {
                    bondHandler.post {
                        // 62 (0x3E) = the link came up and the adapter never answered, 8 = it vanished: kept for the diagnosis
                        if (status != BluetoothGatt.GATT_SUCCESS && failure?.second != -1) failure = address to status
                        if (newState == BluetoothProfile.STATE_CONNECTED) bondNow()
                        else if (!bondStarted) bondNow() // the direct connection failed: let the stack try itself
                    }
                }
            }
            bondGatt = device.connectGatt(context, false, callback, BluetoothDevice.TRANSPORT_LE)
            if (bondGatt == null) bondNow()
            // No callback at all within 12 s: bond anyway (cancelled as soon as the bonding starts or the helper is closed)
            val timeout = Runnable { bondNow() }
            bondTimeout = timeout
            bondHandler.postDelayed(timeout, 12_000)
            true
        }
    } catch (_: SecurityException) {
        false
    } catch (_: IllegalArgumentException) {
        false
    }
}

class AndroidGattTransport(private val context: Context, private val scheduler: Scheduler) : GattTransport {
    @SuppressLint("MissingPermission")
    override fun open(address: String, events: GattEvents): GattConnection? {
        val adapter = context.bluetoothAdapter() ?: return null
        return try {
            val device = adapter.getRemoteDevice(address)
            val connection = AndroidGattConnection(scheduler, events)
            connection.gatt = device.connectGatt(context, false, connection, BluetoothDevice.TRANSPORT_LE) ?: return null
            connection
        } catch (_: SecurityException) {
            null
        } catch (_: IllegalArgumentException) {
            null
        }
    }
}

// One BluetoothGatt. Callbacks arrive on binder threads and are moved to the logic thread; after close() nothing is
// delivered any more (the logic relies on that)
@SuppressLint("MissingPermission")
private class AndroidGattConnection(
    private val scheduler: Scheduler,
    private val events: GattEvents,
) : BluetoothGattCallback(), GattConnection {
    @Volatile
    private var closed = false
    var gatt: BluetoothGatt? = null

    private fun deliver(task: () -> Unit) {
        if (closed) return
        scheduler.post { if (!closed) task() }
    }

    private fun characteristic(uuid: UUID): BluetoothGattCharacteristic? =
        gatt?.getService(BleVehicleLink.UUID_SERVICE)?.getCharacteristic(uuid)

    // ---- GattConnection ----

    override fun requestMtu(mtu: Int): Boolean = guard { gatt?.requestMtu(mtu) == true }

    override fun discoverServices(): Boolean = guard { gatt?.discoverServices() == true }

    // The phone caches the GATT table per bond; after an adapter reflash that added a characteristic the cache is stale.
    // BluetoothGatt.refresh() (hidden API) drops it so discovery asks the adapter again; ignored where it is unavailable.
    // Only used when the table turns out to be incomplete: a refresh costs the full discovery on every connection
    override fun refreshAndDiscover(): Boolean = guard {
        try {
            gatt?.let { it.javaClass.getMethod("refresh").invoke(it) }
        } catch (_: Exception) {
        }
        gatt?.discoverServices() == true
    }

    override fun hasCharacteristic(uuid: UUID): Boolean = characteristic(uuid) != null

    override fun read(uuid: UUID): Boolean = guard {
        val ch = characteristic(uuid) ?: return@guard false
        gatt?.readCharacteristic(ch) == true
    }

    @Suppress("DEPRECATION")
    override fun write(uuid: UUID, data: ByteArray): Boolean = guard {
        val ch = characteristic(uuid) ?: return@guard false
        val g = gatt ?: return@guard false
        if (Build.VERSION.SDK_INT >= 33) {
            g.writeCharacteristic(ch, data, BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT) == BluetoothStatusCodes.SUCCESS
        } else {
            ch.writeType = BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
            ch.value = data
            g.writeCharacteristic(ch)
        }
    }

    @Suppress("DEPRECATION")
    override fun enableNotifications(uuid: UUID): Boolean = guard {
        val ch = characteristic(uuid) ?: return@guard false
        val g = gatt ?: return@guard false
        if (!g.setCharacteristicNotification(ch, true)) return@guard false
        val cccd = ch.getDescriptor(CCCD_UUID) ?: return@guard false
        if (Build.VERSION.SDK_INT >= 33) {
            g.writeDescriptor(cccd, BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE) == BluetoothStatusCodes.SUCCESS
        } else {
            cccd.value = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
            g.writeDescriptor(cccd)
        }
    }

    override fun disconnect() {
        guard { gatt?.disconnect(); true }
    }

    override fun close() {
        if (closed) return
        closed = true
        guard { gatt?.close(); true }
        gatt = null
    }

    private inline fun guard(block: () -> Boolean): Boolean = try {
        block()
    } catch (_: SecurityException) {
        false
    } catch (_: IllegalStateException) {
        false
    }

    // ---- BluetoothGattCallback ----

    override fun onConnectionStateChange(g: BluetoothGatt, status: Int, newState: Int) {
        deliver { events.onConnectionChange(newState == BluetoothProfile.STATE_CONNECTED, status) }
    }

    override fun onMtuChanged(g: BluetoothGatt, mtu: Int, status: Int) {
        deliver { events.onMtu(mtu, status) }
    }

    override fun onServicesDiscovered(g: BluetoothGatt, status: Int) {
        val service = g.getService(BleVehicleLink.UUID_SERVICE)
        val complete = service != null && REQUIRED_CHARACTERISTICS.all { service.getCharacteristic(it) != null }
        deliver { events.onServicesDiscovered(status == BluetoothGatt.GATT_SUCCESS, complete) }
    }

    override fun onCharacteristicRead(g: BluetoothGatt, ch: BluetoothGattCharacteristic, value: ByteArray, status: Int) {
        deliver { events.onRead(ch.uuid, value, status) }
    }

    @Deprecated("Deprecated in Java")
    override fun onCharacteristicRead(g: BluetoothGatt, ch: BluetoothGattCharacteristic, status: Int) {
        @Suppress("DEPRECATION")
        val value = ch.value ?: ByteArray(0)
        deliver { events.onRead(ch.uuid, value, status) }
    }

    override fun onCharacteristicChanged(g: BluetoothGatt, ch: BluetoothGattCharacteristic, value: ByteArray) {
        deliver { events.onNotification(ch.uuid, value) }
    }

    @Deprecated("Deprecated in Java")
    override fun onCharacteristicChanged(g: BluetoothGatt, ch: BluetoothGattCharacteristic) {
        @Suppress("DEPRECATION")
        val value = ch.value ?: ByteArray(0)
        deliver { events.onNotification(ch.uuid, value) }
    }

    override fun onCharacteristicWrite(g: BluetoothGatt, ch: BluetoothGattCharacteristic, status: Int) {
        deliver { events.onWrite(ch.uuid, status) }
    }

    override fun onDescriptorWrite(g: BluetoothGatt, d: BluetoothGattDescriptor, status: Int) {
        val uuid = d.characteristic.uuid
        deliver { events.onNotifyEnabled(uuid, status) }
    }

    companion object {
        val CCCD_UUID: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")
        val REQUIRED_CHARACTERISTICS = listOf(
            BleVehicleLink.UUID_DEVICE_INFO,
            BleVehicleLink.UUID_STATUS,
            BleVehicleLink.UUID_VEHICLE_DATA,
            BleVehicleLink.UUID_CONTROL,
            BleVehicleLink.UUID_CELL_BLOCK,
        )
    }
}
