package com.smsoft.carnavigationhelper.vehicle.ble

import com.smsoft.carnavigationhelper.vehicle.AdapterStatus

/** An ATT 0x84 on a poll / cell / DTC request while the Status says LOCK_GATE is the adapter's lock gate, not "busy": no retry, no busy text. */
object LockGateRefusal {
    fun isGate(attStatus: Int, status: AdapterStatus?): Boolean = attStatus == AdapterWire.ERR_NOT_ALLOWED_NOW && status?.lockGate == true
}
