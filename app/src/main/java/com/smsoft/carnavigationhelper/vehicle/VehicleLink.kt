package com.smsoft.carnavigationhelper.vehicle

import kotlinx.coroutines.flow.StateFlow

// Which source feeds the vehicle data. Mock is the default (the real adapter does not exist in the car yet)
enum class AdapterChoice(val stored: String) {
    MOCK("mock"), REAL("real");

    companion object {
        fun fromStored(s: String?): AdapterChoice = if (s == REAL.stored) REAL else MOCK
    }
}

enum class LinkState {
    DISCONNECTED,
    CONNECTING,
    CONNECTED,

    // Link lost or attempt failed, the next attempt is scheduled (backoff)
    WAITING_RETRY,

    // Needs the user (pairing, permission, Bluetooth, app update): no automatic retry
    FAILED,
}

// Why the link is not up, or what the adapter refused. The UI maps these to text (strings_vehicle.xml)
enum class LinkProblem {
    NOT_PAIRED,
    BLUETOOTH_OFF,
    PERMISSION_MISSING,
    AUTH_FAILED, // "Adapter was reset: remove it in Android Bluetooth settings and pair again"
    PROTOCOL_MISMATCH, // different proto_major
    APP_UPDATE_REQUIRED, // min_app_proto_minor above the app's
    CONNECT_TIMEOUT, // not found; the adapter also sleeps when the car sleeps
    GATT_ERROR,
    SERVICE_MISSING,
    MTU_TOO_SMALL,
    ADAPTER_ASLEEP,
    CELL_BLOCK_UNSUPPORTED,
    CELL_BLOCK_TIMEOUT,
    CONTROL_REJECTED, // code = ATT error 0x80..0x84
    BAD_FRAMES,
}

data class LinkIssue(val problem: LinkProblem, val code: Int = 0)

data class ScenarioInfo(val id: Int, val name: String)

data class MockSelection(val scenarioId: Int, val speed: Int)

// Only the mock source has this: scenario picker (the app side of Control SET_MOCK_SCENARIO)
interface MockControl {
    val scenarios: List<ScenarioInfo>
    val selection: StateFlow<MockSelection>
    fun select(scenarioId: Int, speed: Int = 1)
}

// What every vehicle screen uses. The real BLE client and the mock adapter both implement it; the screens do not know
// which one runs, except through source / dataIsMock (the MOCK banner)
interface VehicleLink {
    // The source in use right now
    val source: StateFlow<AdapterChoice>

    // True when the data is mock: the source is the mock adapter, or a real adapter reports mock CAN (Status b4,
    // frame flag b2, record source 3). Drives the banner and the exclusion of mock data from other pipelines (INV-17)
    val dataIsMock: StateFlow<Boolean>
    val connectionState: StateFlow<LinkState>
    val issue: StateFlow<LinkIssue?>
    val status: StateFlow<AdapterStatus?>
    val deviceInfo: StateFlow<DeviceInfo?>

    // Latest record of every signal, with quality and age. Use SignalState.freshness(now) to show them
    val signals: StateFlow<Map<Int, SignalState>>
    val cellBlock: StateFlow<CellBlockState>

    // Non-null only while the source is the mock adapter
    val mock: MockControl?

    fun connect()
    fun disconnect()
    fun requestCellBlock()
    fun send(command: ControlCommand)
}
