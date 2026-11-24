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

class AndroidBleEnvironment(private val context: Context) : BleEnvironment {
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
class AndroidScanTransport(private val context: Context, private val scheduler: Scheduler) : ScanTransport {
    private var callback: ScanCallback? = null

    override fun start(serviceUuid: UUID, listener: ScanListener): Boolean {
        val scanner = context.bluetoothAdapter()?.bluetoothLeScanner ?: return false
        val filter = ScanFilter.Builder().setServiceUuid(ParcelUuid(serviceUuid)).build()
        val settings = ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build()
        val cb = object : ScanCallback() {
            override fun onScanResult(callbackType: Int, result: ScanResult) {
                val name = result.scanRecord?.deviceName ?: try {
                    result.device.name
                } catch (_: SecurityException) {
                    null
                }
                listener.onResult(ScannedDevice(result.device.address, name, result.rssi))
            }

            override fun onScanFailed(errorCode: Int) {
                listener.onFailed(errorCode)
            }
        }
        return try {
            scanner.startScan(listOf(filter), settings, cb)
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
}

@SuppressLint("MissingPermission")
class AndroidBondTransport(private val context: Context) : BondTransport {
    private var receiver: BroadcastReceiver? = null

    override fun start(listener: (address: String, state: BondState) -> Unit) {
        stop()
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
                listener(device.address, state)
            }
        }
        ContextCompat.registerReceiver(
            context, r, IntentFilter(BluetoothDevice.ACTION_BOND_STATE_CHANGED), ContextCompat.RECEIVER_EXPORTED, // the Bluetooth stack (another uid) sends this protected system broadcast
        )
        receiver = r
    }

    override fun stop() {
        val r = receiver ?: return
        receiver = null
        try {
            context.unregisterReceiver(r)
        } catch (_: IllegalArgumentException) {
        }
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

    override fun createBond(address: String): Boolean = try {
        context.bluetoothAdapter()?.getRemoteDevice(address)?.createBond() == true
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
