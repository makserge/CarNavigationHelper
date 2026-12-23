package com.smsoft.carnavigationhelper.vehicle.ble

// What the adapter says about itself in its advertisement before any pairing (step A1 of the pairing spec)
enum class AdvCompat {
    OK,

    // A format number other than the one of this app (the old 5-byte layout, a newer one, or a payload of the wrong size):
    // the app or the adapter has to be updated, pairing is not offered
    UNKNOWN_VERSION,
}

data class Advertisement(
    val flags: Int,
    val gen: Int,
    val compat: AdvCompat = AdvCompat.OK,
) {
    val bonded: Boolean get() = flags and AdapterWire.ADV_F_BONDED != 0
    val windowOpen: Boolean get() = flags and AdapterWire.ADV_F_WINDOW != 0
    val blocked: Boolean get() = flags and AdapterWire.ADV_F_BLOCKED != 0

    // Bonded, and a new device may pair now: pairing replaces the old device
    val replaceOpen: Boolean get() = flags and AdapterWire.ADV_F_REPLACE != 0
    val format: Int get() = (flags and AdapterWire.ADV_FORMAT_MASK) shr AdapterWire.ADV_FORMAT_SHIFT
}

object AdvertisementParser {
    // The manufacturer data payload (the bytes after the company id). null = nothing usable (empty)
    fun parsePayload(payload: ByteArray?): Advertisement? {
        if (payload == null || payload.isEmpty()) return null
        // Not exactly [flags, gen]: the old layouts (1 or 3 bytes, state byte first) end here
        if (payload.size != AdapterWire.ADV_PAYLOAD_SIZE) {
            return Advertisement(0, 0, AdvCompat.UNKNOWN_VERSION)
        }
        val flags = payload[AdapterWire.ADV_OFF_FLAGS].toInt() and 0xFF
        val format = (flags and AdapterWire.ADV_FORMAT_MASK) shr AdapterWire.ADV_FORMAT_SHIFT
        return Advertisement(
            flags = flags,
            gen = payload[AdapterWire.ADV_OFF_GEN].toInt() and 0xFF,
            compat = if (format == AdapterWire.ADV_FORMAT) AdvCompat.OK else AdvCompat.UNKNOWN_VERSION,
        )
    }

    // A raw scan record (advertising data followed by the scan response): AD structures [len, type, data...]. The first
    // manufacturer record (type 0xFF) with the adapter's company id wins. Garbage and truncated records give null
    fun parseScanRecord(raw: ByteArray?): Advertisement? {
        if (raw == null) return null
        var i = 0
        while (i < raw.size) {
            val len = raw[i].toInt() and 0xFF
            if (len == 0) {
                // Padding. Android hands over the advertising data padded to its 31 bytes, followed by the scan response (where the
                // adapter's manufacturer data is): the scan response starts at byte 31, not right after the first padding byte
                if (i < LEGACY_ADV_SIZE) {
                    i = LEGACY_ADV_SIZE
                    continue
                }
                break
            }
            if (i + 1 + len > raw.size) {
                if (i < LEGACY_ADV_SIZE) {
                    i = LEGACY_ADV_SIZE
                    continue
                }
                break // truncated
            }
            val type = raw[i + 1].toInt() and 0xFF
            if (type == AD_MANUFACTURER && len >= 3) {
                val company = (raw[i + 2].toInt() and 0xFF) or ((raw[i + 3].toInt() and 0xFF) shl 8)
                if (company == AdapterWire.ADV_COMPANY_ID) {
                    val payload = raw.copyOfRange(i + 4, i + 1 + len)
                    parsePayload(payload)?.let { return it }
                }
            }
            i += 1 + len
        }
        return null
    }

    private const val AD_MANUFACTURER = 0xFF
    private const val LEGACY_ADV_SIZE = 31
}

// Which scan results belong to a CarNav adapter. The scan runs without a ScanFilter (the controller of the car box drops
// filtered results), so every result of every device nearby is judged here. Any one sign is enough: the advertising packet
// carries the service UUID, the scan response the name and the manufacturer data, and a result may hold only one of them
object ScanMatcher {
    const val NAME_PREFIX = "CarNav-"

    fun accept(hasService: Boolean, name: String?, adv: Advertisement?): Boolean =
        hasService || name?.startsWith(NAME_PREFIX, ignoreCase = true) == true || adv != null
}
