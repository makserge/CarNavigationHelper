package com.smsoft.carnavigationhelper.vehicle

import java.io.ByteArrayOutputStream

// Constants and byte helpers of the CarNav adapter protocol (design document 2026-11-12-carnav-ble-protocol.md).
// Pure Kotlin, no Android types, so everything in this package that parses or builds bytes is unit-tested on the JVM.
object VehicleProtocol {
    const val MAJOR = 1

    // Highest minor this app understands. Device Info min_app_proto_minor above it means "update the app" (section 6)
    const val APP_MINOR = com.smsoft.carnavigationhelper.vehicle.ble.AdapterWire.APP_PROTO_MINOR

    const val SERVICE_UUID = "7d3a0001-5c2e-4b91-a6f4-2e8d19c0b7e3"
    const val DEVICE_INFO_UUID = "7d3a0002-5c2e-4b91-a6f4-2e8d19c0b7e3"
    const val STATUS_UUID = "7d3a0003-5c2e-4b91-a6f4-2e8d19c0b7e3"
    const val VEHICLE_DATA_UUID = "7d3a0004-5c2e-4b91-a6f4-2e8d19c0b7e3"
    const val CONTROL_UUID = "7d3a0005-5c2e-4b91-a6f4-2e8d19c0b7e3"
    const val CELL_BLOCK_UUID = "7d3a0006-5c2e-4b91-a6f4-2e8d19c0b7e3"

    const val REQUESTED_MTU = 247

    // The adapter supports any MTU from this value on (a cell block page is 40 bytes + 2 bytes progress trailer + 3 bytes ATT header)
    const val MIN_MTU = 45

    const val DEVICE_INFO_SIZE = 20
    const val STATUS_SIZE = 16
    const val FRAME_HEADER_SIZE = 8
    const val RECORD_HEADER_SIZE = 5
    const val CELL_PAGE_HEADER_SIZE = 8
    const val CELLS_PER_PAGE = 16
    const val CELL_PAGE_SIZE = CELL_PAGE_HEADER_SIZE + 2 * CELLS_PER_PAGE

    // Firmware 2026-12-08 with CAP_CELL_CHUNKS adds [cells attempted in this pass, bit 0 = pass complete] to every page (42 bytes)
    const val CELL_PAGE_TRAILER_SIZE = 2

    // The cells of the car's battery (BMS DIDs 1E40..1EAB)
    const val CELL_TOTAL = 108

    // Record age 0xFFFF: older than 109 min, or never received
    const val AGE_UNKNOWN = 0xFFFF
    const val AGE_UNIT_MS = 100L

    const val CAP_CELL_BLOCK = 1L shl 0
    const val CAP_PASSIVE_DECODE = 1L shl 1
    const val CAP_UDS_POLLING = 1L shl 2
    const val CAP_V12_MEASUREMENT = 1L shl 3

    // On-demand DTC read (Control opcode 0x04, result on the DTC characteristic). This bit was the TEMPORARY dev-insecure
    // flag of the old bench firmware; the secure firmware (2026-12-02) reuses it
    const val CAP_DTC_READ = 1L shl 4

    // The bonded device can release the adapter's bond (Control opcode 0x23, [0x23, 0xA5]): the adapter forgets it and accepts a new pairing
    const val CAP_BOND_RELEASE = 1L shl 5

    // One REQUEST_CELL_BLOCK is one chunk of a check (all cells of the pass so far + the 2-byte trailer): the app asks again until the pass is complete
    const val CAP_CELL_CHUNKS = 1L shl 6
    const val DTC_UUID = "7d3a0007-5c2e-4b91-a6f4-2e8d19c0b7e3"

    // ECUs the DTC read knows: 0 = BMS, 1 = instrument cluster, 2 = the "710" module
    const val DTC_ECU_COUNT = 3
}

// Little-endian readers. Callers check the length first
internal fun ByteArray.u8(offset: Int): Int = this[offset].toInt() and 0xFF
internal fun ByteArray.u16(offset: Int): Int = u8(offset) or (u8(offset + 1) shl 8)
internal fun ByteArray.s16(offset: Int): Int = u16(offset).toShort().toInt()
internal fun ByteArray.u32(offset: Int): Long =
    u16(offset).toLong() or (u16(offset + 2).toLong() shl 16)

// Little-endian writer for the builders
class ByteWriter {
    private val out = ByteArrayOutputStream()
    fun u8(v: Int) = apply { out.write(v and 0xFF) }
    fun u16(v: Int) = apply { u8(v); u8(v shr 8) }
    fun u32(v: Long) = apply { u16((v and 0xFFFF).toInt()); u16(((v shr 16) and 0xFFFF).toInt()) }
    fun bytes(b: ByteArray) = apply { out.write(b) }
    fun toByteArray(): ByteArray = out.toByteArray()
}

fun ByteArray.toHex(): String = joinToString(" ") { "%02X".format(it.toInt() and 0xFF) }

fun hexToBytes(hex: String): ByteArray {
    val clean = hex.filter { !it.isWhitespace() }
    require(clean.length % 2 == 0) { "odd hex length" }
    return ByteArray(clean.length / 2) { clean.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
}
