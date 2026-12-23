package com.smsoft.carnavigationhelper.vehicle.ota

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.BluetoothStatusCodes
import android.content.Context
import android.os.Build
import com.smsoft.carnavigationhelper.vehicle.ble.BleEnvironment
import com.smsoft.carnavigationhelper.vehicle.ble.GattStatus
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull
import java.util.UUID

// The Android side of the OTA client: one GATT connection to the bonded adapter for the OTA service (OTA_PROTOCOL.md
// section 3). The adapter has one secure bonded link, so the vehicle data link of the app (BleVehicleLink) is paused
// while this one is open (SwitchingVehicleLink.setPaused); the bond itself is the same, made by the pairing flow.
// No decisions here: MTU 247, discovery, subscription, and the single operations of the OtaTransport interface.
// NOT verified on hardware: this class has only been compiled, never run against an adapter.
@SuppressLint("MissingPermission")
class AndroidOtaTransport(
    private val context: Context,
    private val env: BleEnvironment,
    private val address: () -> String?,
    private val connectTimeoutMs: Long = 20_000,
    private val opTimeoutMs: Long = 10_000,
) : OtaTransport {
    override val incoming = Channel<OtaIncoming>(Channel.UNLIMITED)

    @Volatile
    private var conn: Conn? = null

    override suspend fun connect(): OtaConnect {
        disconnect()
        while (incoming.tryReceive().isSuccess) Unit
        val addr = address()
        when {
            !env.hasPermissions() -> return OtaConnect.Failed(OtaProblem.PERMISSION_MISSING)
            addr == null -> return OtaConnect.Failed(OtaProblem.NOT_PAIRED)
            !env.bluetoothEnabled() -> return OtaConnect.Failed(OtaProblem.BLUETOOTH_OFF)
            !env.isBonded(addr) -> return OtaConnect.Failed(OtaProblem.NOT_PAIRED)
        }
        val adapter = (context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager)?.adapter
            ?: return OtaConnect.Failed(OtaProblem.BLUETOOTH_OFF)
        val c = Conn()
        conn = c
        val gatt = try {
            adapter.getRemoteDevice(addr).connectGatt(context, false, c, BluetoothDevice.TRANSPORT_LE)
        } catch (_: SecurityException) {
            null
        } catch (_: IllegalArgumentException) {
            null
        } ?: return giveUp(c, OtaProblem.CONNECT_FAILED)
        c.gatt = gatt

        val connected = withTimeoutOrNull(connectTimeoutMs) { c.connected.await() } ?: return giveUp(c, OtaProblem.CONNECT_FAILED)
        if (connected != GattStatus.SUCCESS) return giveUp(c, problemOf(connected), connected)

        if (!guard { gatt.requestMtu(OtaLimits.REQUESTED_MTU) }) return giveUp(c, OtaProblem.CONNECT_FAILED)
        val mtuStatus = withTimeoutOrNull(opTimeoutMs) { c.mtuDone.await() } ?: return giveUp(c, OtaProblem.CONNECT_FAILED)
        // A second exchange on a link whose MTU is already negotiated (the adapter allows one exchange per connection;
        // the physical link may still be the one of the vehicle link) can fail while onMtuChanged still reports the
        // MTU in force: a good one is used, the OTA client checks the size it needs
        if (mtuStatus != GattStatus.SUCCESS && !OtaLimits.mtuUsableAfterFailedExchange(c.mtu, GattStatus.isAuthFailure(mtuStatus))) {
            return giveUp(c, problemOf(mtuStatus), mtuStatus)
        }

        // The phone caches the GATT table per bond: after a reflash that added a characteristic the OTA handles moved and the
        // cached ones would hit the wrong attributes. An update is rare, so the cache is always dropped first (hidden API,
        // ignored where it is unavailable)
        try {
            gatt.javaClass.getMethod("refresh").invoke(gatt)
        } catch (_: Exception) {
        }
        if (!guard { gatt.discoverServices() }) return giveUp(c, OtaProblem.CONNECT_FAILED)
        val discovered = withTimeoutOrNull(opTimeoutMs) { c.servicesDone.await() } ?: return giveUp(c, OtaProblem.CONNECT_FAILED)
        if (discovered != GattStatus.SUCCESS) return giveUp(c, problemOf(discovered), discovered)
        val service = gatt.getService(UUID_SERVICE) ?: return giveUp(c, OtaProblem.SERVICE_MISSING)
        c.control = service.getCharacteristic(UUID_CONTROL) ?: return giveUp(c, OtaProblem.SERVICE_MISSING)
        c.data = service.getCharacteristic(UUID_DATA) ?: return giveUp(c, OtaProblem.SERVICE_MISSING)
        c.info = service.getCharacteristic(UUID_INFO) ?: return giveUp(c, OtaProblem.SERVICE_MISSING)

        if (!enableControlNotifications(c, gatt)) return giveUp(c, OtaProblem.CONNECT_FAILED)
        val subscribed = withTimeoutOrNull(opTimeoutMs) { c.descriptorDone.await() } ?: return giveUp(c, OtaProblem.CONNECT_FAILED)
        if (subscribed != GattStatus.SUCCESS) return giveUp(c, problemOf(subscribed), subscribed)
        c.up = true
        return OtaConnect.Ready(c.mtu)
    }

    private fun problemOf(status: Int): OtaProblem =
        if (GattStatus.isAuthFailure(status)) OtaProblem.LINK_NOT_SECURE else OtaProblem.CONNECT_FAILED

    private fun giveUp(c: Conn, problem: OtaProblem, code: Int = 0): OtaConnect {
        if (conn === c) disconnect()
        return OtaConnect.Failed(problem, code)
    }

    @Suppress("DEPRECATION")
    private fun enableControlNotifications(c: Conn, gatt: BluetoothGatt): Boolean = guard {
        val ch = c.control ?: return@guard false
        if (!gatt.setCharacteristicNotification(ch, true)) return@guard false
        val cccd = ch.getDescriptor(CCCD_UUID) ?: return@guard false
        if (Build.VERSION.SDK_INT >= 33) {
            gatt.writeDescriptor(cccd, BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE) == BluetoothStatusCodes.SUCCESS
        } else {
            cccd.value = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
            gatt.writeDescriptor(cccd)
        }
    }

    override suspend fun readInfo(): ByteArray? {
        val c = conn?.takeIf { it.up } ?: return null
        val g = c.gatt ?: return null
        val ch = c.info ?: return null
        val done = CompletableDeferred<ByteArray?>()
        c.readDone = done
        if (!guard { g.readCharacteristic(ch) }) return null
        return withTimeoutOrNull(opTimeoutMs) { done.await() }
    }

    @Suppress("DEPRECATION")
    override suspend fun writeControl(data: ByteArray): Int {
        val c = conn?.takeIf { it.up } ?: return OtaWrite.LINK_LOST
        val g = c.gatt ?: return OtaWrite.LINK_LOST
        val ch = c.control ?: return OtaWrite.LINK_LOST
        val done = CompletableDeferred<Int>()
        c.controlDone = done
        var busy = false
        val started = guard {
            if (Build.VERSION.SDK_INT >= 33) {
                val r = g.writeCharacteristic(ch, data, BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT)
                busy = r == BluetoothStatusCodes.ERROR_GATT_WRITE_REQUEST_BUSY
                r == BluetoothStatusCodes.SUCCESS
            } else {
                ch.writeType = BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
                ch.value = data
                g.writeCharacteristic(ch).also { busy = !it }
            }
        }
        if (!started) return if (c.up && busy) OtaWrite.LOCAL_BUSY else OtaWrite.LINK_LOST
        // What came back: the adapter's answer of section 3.1 (0, 0x05, 0x80..0x82), any other status is the stack's own
        val status = withTimeoutOrNull(opTimeoutMs) { done.await() } ?: return OtaWrite.LINK_LOST
        if (status == OtaWrite.LINK_LOST) return status
        return OtaWrite.fromAttStatus(status, GattStatus.isAuthFailure(status))
    }

    // Write without response. The stack takes one packet at a time (a second write while one is queued is refused as
    // busy): wait for the stack's callback, which also paces the transfer
    @Suppress("DEPRECATION")
    override suspend fun writeData(data: ByteArray): Boolean {
        val c = conn?.takeIf { it.up } ?: return false
        val g = c.gatt ?: return false
        val ch = c.data ?: return false
        var tries = 0
        while (true) {
            val done = CompletableDeferred<Int>()
            c.dataDone = done
            val started = guard {
                if (Build.VERSION.SDK_INT >= 33) {
                    g.writeCharacteristic(ch, data, BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE) == BluetoothStatusCodes.SUCCESS
                } else {
                    ch.writeType = BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE
                    ch.value = data
                    g.writeCharacteristic(ch)
                }
            }
            if (started) {
                val status = withTimeoutOrNull(DATA_WRITE_TIMEOUT_MS) { done.await() } ?: return false
                return status == GattStatus.SUCCESS
            }
            if (!c.up || ++tries > 500) return false
            delay(2)
        }
    }

    override fun disconnect() {
        val c = conn ?: return
        conn = null
        c.close()
    }

    private inline fun guard(block: () -> Boolean): Boolean = try {
        block()
    } catch (_: SecurityException) {
        false
    } catch (_: IllegalStateException) {
        false
    }

    private inner class Conn : BluetoothGattCallback() {
        @Volatile
        var gatt: BluetoothGatt? = null
        @Volatile
        var up = false
        @Volatile
        private var closed = false
        @Volatile
        var mtu = 23
        var control: BluetoothGattCharacteristic? = null
        var data: BluetoothGattCharacteristic? = null
        var info: BluetoothGattCharacteristic? = null

        val connected = CompletableDeferred<Int>()
        val mtuDone = CompletableDeferred<Int>()
        val servicesDone = CompletableDeferred<Int>()
        val descriptorDone = CompletableDeferred<Int>()

        @Volatile
        var readDone: CompletableDeferred<ByteArray?>? = null

        @Volatile
        var controlDone: CompletableDeferred<Int>? = null

        @Volatile
        var dataDone: CompletableDeferred<Int>? = null

        fun close() {
            if (closed) return
            closed = true
            up = false
            guard { gatt?.disconnect(); true }
            guard { gatt?.close(); true }
            gatt = null
            // Whatever waits is released: nothing more will come
            connected.complete(-1)
            mtuDone.complete(-1)
            servicesDone.complete(-1)
            descriptorDone.complete(-1)
            readDone?.complete(null)
            controlDone?.complete(OtaWrite.LINK_LOST)
            dataDone?.complete(-1)
        }

        override fun onConnectionStateChange(g: BluetoothGatt, status: Int, newState: Int) {
            if (closed) return
            if (newState == BluetoothProfile.STATE_CONNECTED) {
                connected.complete(status)
                return
            }
            val wasUp = up
            up = false
            connected.complete(if (status == GattStatus.SUCCESS) -1 else status)
            mtuDone.complete(-1)
            servicesDone.complete(-1)
            descriptorDone.complete(-1)
            readDone?.complete(null)
            controlDone?.complete(OtaWrite.LINK_LOST)
            dataDone?.complete(-1)
            if (wasUp) incoming.trySend(OtaIncoming.Disconnected(status))
        }

        override fun onMtuChanged(g: BluetoothGatt, mtu: Int, status: Int) {
            if (closed) return
            this.mtu = mtu
            mtuDone.complete(status)
        }

        override fun onServicesDiscovered(g: BluetoothGatt, status: Int) {
            if (closed) return
            servicesDone.complete(status)
        }

        override fun onDescriptorWrite(g: BluetoothGatt, d: BluetoothGattDescriptor, status: Int) {
            if (closed) return
            descriptorDone.complete(status)
        }

        override fun onCharacteristicRead(g: BluetoothGatt, ch: BluetoothGattCharacteristic, value: ByteArray, status: Int) {
            if (closed) return
            readDone?.complete(if (status == GattStatus.SUCCESS) value else null)
        }

        @Deprecated("Deprecated in Java")
        override fun onCharacteristicRead(g: BluetoothGatt, ch: BluetoothGattCharacteristic, status: Int) {
            if (closed) return
            @Suppress("DEPRECATION")
            val value = ch.value ?: ByteArray(0)
            readDone?.complete(if (status == GattStatus.SUCCESS) value else null)
        }

        override fun onCharacteristicWrite(g: BluetoothGatt, ch: BluetoothGattCharacteristic, status: Int) {
            if (closed) return
            when (ch.uuid) {
                UUID_CONTROL -> controlDone?.complete(status)
                UUID_DATA -> dataDone?.complete(status)
            }
        }

        override fun onCharacteristicChanged(g: BluetoothGatt, ch: BluetoothGattCharacteristic, value: ByteArray) {
            if (closed || ch.uuid != UUID_CONTROL) return
            incoming.trySend(OtaIncoming.Notification(value))
        }

        @Deprecated("Deprecated in Java")
        override fun onCharacteristicChanged(g: BluetoothGatt, ch: BluetoothGattCharacteristic) {
            if (closed || ch.uuid != UUID_CONTROL) return
            @Suppress("DEPRECATION")
            incoming.trySend(OtaIncoming.Notification(ch.value ?: ByteArray(0)))
        }
    }

    companion object {
        val UUID_SERVICE: UUID = UUID.fromString(OtaUuids.SERVICE)
        val UUID_CONTROL: UUID = UUID.fromString(OtaUuids.CONTROL)
        val UUID_DATA: UUID = UUID.fromString(OtaUuids.DATA)
        val UUID_INFO: UUID = UUID.fromString(OtaUuids.INFO)
        val CCCD_UUID: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")
        private const val DATA_WRITE_TIMEOUT_MS = 2_000L
    }
}
