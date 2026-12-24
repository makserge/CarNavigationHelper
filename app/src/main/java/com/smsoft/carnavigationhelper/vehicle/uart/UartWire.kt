package com.smsoft.carnavigationhelper.vehicle.uart

import com.smsoft.carnavigationhelper.vehicle.ble.BleVehicleLink
import java.util.UUID

// Car data lines of the wired link between the CM4 and the ESP32-C3: "@<c>,<op>,<hex>*<crc8>", without the newline.
// c = last digit of the GATT characteristic (0002..0007), hex = exactly the GATT payload, crc8 = CRC-8 (poly 0x07,
// init 0x00) over the text between '@' and '*'. The power lines (HB, AA, SYNC, DONE) share the wire but belong to the
// root bridge, not to the app. Full description: PROTOCOL.md of the CM4 box project.
object UartWire {
    const val OP_WRITE = 'W' // app -> C3, a GATT write
    const val OP_READ = 'R' // app -> C3, a read request (no payload)
    const val OP_VALUE = 'V' // C3 -> app, the read reply; for Control the result of a write: opcode, ATT code
    const val OP_NOTIFY = 'N' // C3 -> app, a notification

    const val SYNC_ON = "SYNC:1"
    const val SYNC_OFF = "SYNC:0"
    const val SYNC_ABORT = "SYNC_ABORT"

    // The longest line the C3 takes (it sends shorter ones)
    const val MAX_LINE = 511

    // Fault codes: read by the adapter for a scan the app does not offer, valid on the wire and ignored by the link
    val UUID_DTC: UUID = UUID.fromString("7d3a0007-5c2e-4b91-a6f4-2e8d19c0b7e3")

    class Frame(val uuid: UUID, val op: Char, val payload: ByteArray)

    private val uuids: Map<Char, UUID> = listOf(
        BleVehicleLink.UUID_DEVICE_INFO, BleVehicleLink.UUID_STATUS, BleVehicleLink.UUID_VEHICLE_DATA,
        BleVehicleLink.UUID_CONTROL, BleVehicleLink.UUID_CELL_BLOCK, UUID_DTC,
    ).associateBy { digit(it) }

    private fun digit(uuid: UUID): Char = uuid.toString()[7]

    fun crc8(text: String): Int {
        var crc = 0
        for (ch in text) {
            crc = crc xor (ch.code and 0xFF)
            repeat(8) { crc = if (crc and 0x80 != 0) ((crc shl 1) xor 0x07) and 0xFF else crc shl 1 }
        }
        return crc
    }

    fun encode(uuid: UUID, op: Char, payload: ByteArray = ByteArray(0)): String {
        val body = buildString {
            append(digit(uuid)).append(',').append(op).append(',')
            payload.forEach { append(hex2(it.toInt() and 0xFF)) }
        }
        return "@$body*${hex2(crc8(body))}"
    }

    // null for anything that is not a well-formed line with the right CRC
    fun decode(line: String): Frame? {
        if (line.length !in 8..MAX_LINE || line[0] != '@') return null
        val star = line.length - 3
        if (line[star] != '*') return null
        val body = line.substring(1, star)
        if (body.any { it.code !in 0x20..0x7E } || line.substring(star + 1) != hex2(crc8(body))) return null
        if (body[1] != ',' || body[3] != ',') return null
        val uuid = uuids[body[0]] ?: return null
        val op = body[2]
        if (op != OP_WRITE && op != OP_READ && op != OP_VALUE && op != OP_NOTIFY) return null
        val digits = body.length - 4
        if (digits % 2 != 0) return null
        val payload = ByteArray(digits / 2)
        for (i in payload.indices) {
            val hi = nibble(body[4 + 2 * i])
            val lo = nibble(body[5 + 2 * i])
            if (hi < 0 || lo < 0) return null
            payload[i] = ((hi shl 4) or lo).toByte()
        }
        return Frame(uuid, op, payload)
    }

    private const val HEX = "0123456789ABCDEF"

    private fun hex2(v: Int): String = "${HEX[v shr 4 and 0xF]}${HEX[v and 0xF]}"

    private fun nibble(c: Char): Int = when (c) {
        in '0'..'9' -> c - '0'
        in 'A'..'F' -> c - 'A' + 10
        in 'a'..'f' -> c - 'a' + 10
        else -> -1
    }
}
