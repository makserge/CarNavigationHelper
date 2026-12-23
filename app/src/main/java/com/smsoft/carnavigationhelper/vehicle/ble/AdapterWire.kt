package com.smsoft.carnavigationhelper.vehicle.ble

// ALL wire constants of the 2026-12-09 adapter change (web UI switch R1, bond replacement R2) in one place.
// Checked against firmware-car-2026-12-09d/WIRE.md (protocol 1.1, advertisement format 2).
object AdapterWire {
    // ---- protocol version ----
    // The app and the adapter are always updated together: the minor was raised so that a mismatched pair refuses cleanly.
    // The adapter reports PROTO_MINOR in Device Info; it must be at least MIN_ADAPTER_PROTO_MINOR (else "update the adapter").
    // The adapter's min_app_proto_minor must not exceed APP_PROTO_MINOR (else "update the app")
    const val APP_PROTO_MINOR = 1
    const val MIN_ADAPTER_PROTO_MINOR = 1

    // ---- Control: web UI / Wi-Fi switch ----
    const val CAP_WEB_SWITCH = 1L shl 7
    const val OP_SET_WEB = 0x24

    /** Stops a running cell check and / or fault code job on the adapter (no CAN frame, idempotent, always accepted). Final value: see WIRE.md of the adapter. */
    const val OP_STOP_JOB = 0x05
    const val SET_WEB_LENGTH = 2
    const val WEB_MODE_OFF = 0 // stored
    const val WEB_MODE_ON = 1 // stored, the normal permanent rules
    const val WEB_MODE_ON_ONCE = 2 // not stored: until the network closes by its own rules or the adapter restarts
    const val WEB_MODE_MAX = 2

    // ---- Status flags, byte 3 ----
    const val STATUS_FLAG_WEB_OFF = 0x40 // the stored setting is off
    const val STATUS_FLAG_WEB_AP_UP = 0x80 // the network is up now

    // ---- Control errors (ATT application errors) ----
    const val ERR_UNKNOWN_OPCODE_OR_LENGTH = 0x80
    const val ERR_BAD_ARGUMENT = 0x81
    const val ERR_NOT_MOCK = 0x82
    const val ERR_RATE_LIMITED = 0x83
    const val ERR_NOT_ALLOWED_NOW = 0x84 // for 0x24 mode 0: an upload or an update session runs

    // The adapter accepts at most one 0x24 per 2 s; the app keeps a little more distance
    const val SET_WEB_MIN_INTERVAL_MS = 2_000L
    const val SET_WEB_APP_SPACING_MS = 2_100L

    // ---- Advertisement (WIRE.md section 4): manufacturer data, company id 0xFFFF, payload [flags, gen] (exactly 2 bytes), format 2 ----
    const val ADV_COMPANY_ID = 0xFFFF
    const val ADV_PAYLOAD_SIZE = 2
    const val ADV_OFF_FLAGS = 0
    const val ADV_OFF_GEN = 1
    const val ADV_F_BONDED = 0x01
    const val ADV_F_WINDOW = 0x02 // pairing window open (no bond)
    const val ADV_F_BLOCKED = 0x04 // 3 failed pairings: until the adapter is replugged
    const val ADV_F_REPLACE = 0x08 // bonded, and a new device may pair now (replaces the old one)
    const val ADV_FORMAT_MASK = 0xF0
    const val ADV_FORMAT_SHIFT = 4
    const val ADV_FORMAT = 2

    // The bond generation grows by this much when a pairing completes (new bond, or a replacement)
    const val GEN_STEP_ON_BOND = 1
    const val GEN_MASK = 0xFF
}
