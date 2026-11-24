package com.smsoft.carnavigationhelper.vehicle.ota

import kotlinx.coroutines.channels.ReceiveChannel

// The seam between the OTA logic (OtaClient: unit-tested against a fake adapter) and Android's Bluetooth classes
// (AndroidOtaTransport). Everything here is plain Kotlin.

// What arrives from the adapter, in order: Control notifications and the end of the link
sealed interface OtaIncoming {
    class Notification(val data: ByteArray) : OtaIncoming
    class Disconnected(val status: Int) : OtaIncoming
}

sealed interface OtaConnect {
    // The link is up on the secure bonded connection, the OTA service is found and Control notifications are on
    data class Ready(val mtu: Int) : OtaConnect
    data class Failed(val problem: OtaProblem, val code: Int = 0) : OtaConnect
}

// Result of a Control write. 0 and the positive values are what the adapter answered (ATT status, section 3.1); the
// negative values are local results of the phone's own stack. They are kept apart on purpose: Android reports some of
// its own failures with GATT codes in the same range as the adapter's application errors (0x80 GATT_NO_RESOURCES,
// 0x81 GATT_INTERNAL_ERROR, 0x82 GATT_WRONG_STATE, 0x85 GATT_ERROR), so the transport passes on only the codes the
// contract defines and turns every other status into LOCAL_ERROR
object OtaWrite {
    const val OK = 0
    const val NOT_SECURE = 0x05
    const val MALFORMED = 0x80
    const val NOT_SUBSCRIBED = 0x81
    const val BUSY = 0x82
    const val LINK_LOST = -1 // the write did not happen: the link is gone
    const val LOCAL_BUSY = -2 // the phone's stack could not start the write now (another operation in flight): retry
    const val LOCAL_ERROR = -3 // the phone's stack failed the write (no answer of the adapter): reconnect

    // The adapter's answers of section 3.1; anything else the stack reports is local
    fun fromAttStatus(status: Int, authFailure: Boolean): Int = when {
        status == OK || status == NOT_SECURE || status == MALFORMED || status == NOT_SUBSCRIBED || status == BUSY -> status
        authFailure -> NOT_SECURE
        else -> LOCAL_ERROR
    }
}

interface OtaTransport {
    // Notifications and disconnects of the current connection. connect() drops what is left of an earlier connection
    val incoming: ReceiveChannel<OtaIncoming>

    // Opens (or reopens, after closing a previous one) the link to the bonded adapter: bond and permission checks,
    // connect, MTU 247, discover, subscribe to OTA Control. Never throws
    suspend fun connect(): OtaConnect

    // Reads OTA Info (28 bytes). null = the read failed
    suspend fun readInfo(): ByteArray?

    // Write with response to OTA Control: the ATT status (OtaWrite)
    suspend fun writeControl(data: ByteArray): Int

    // Write without response to OTA Data. Returns when the stack has taken the packet (the pacing of the transfer);
    // false = the link is gone
    suspend fun writeData(data: ByteArray): Boolean

    // Closes the link. Safe when nothing is open. No event follows
    fun disconnect()
}
