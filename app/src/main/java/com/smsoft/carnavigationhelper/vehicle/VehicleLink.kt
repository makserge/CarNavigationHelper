package com.smsoft.carnavigationhelper.vehicle

import kotlinx.coroutines.flow.StateFlow

// Which source feeds the vehicle data. Mock is the default (the real adapter does not exist in the car yet)
enum class AdapterChoice(val stored: String) {
    // REAL = the adapter over Bluetooth, UART = the same adapter firmware wired to the CM4 box
    MOCK("mock"), REAL("real"), UART("uart");

    companion object {
        // The simulated adapter is gone: every stored value but "uart" (also an old "mock") is the Bluetooth adapter
        fun fromStored(s: String?): AdapterChoice = if (s == UART.stored) UART else REAL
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
    ADAPTER_UPDATE_REQUIRED, // the adapter's protocol minor is below what the app needs
    CONNECT_TIMEOUT, // not found; the adapter also sleeps when the car sleeps
    ADAPTER_NO_ANSWER, // the link keeps coming up and the adapter never answers (0x3E): probably paired with another device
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

// The adapter's answer to one Control write: [status] 0 = accepted, else the ATT error (0x80..0x84). Unlike the issue
// (a StateFlow that drops an equal repeat) every answer is delivered
data class ControlResult(val opcode: Int, val status: Int) {
    val ok: Boolean get() = status == 0
}

// Why a cell check ended without the full set (the UI maps these to "Check failed" / "Check stopped" / "Car not ready")
enum class CheckProblem { NOT_READY, FAILED, STOPPED, BUSY }

sealed interface CellCheckState {
    data object Idle : CellCheckState

    // [attempted] cells of [total] tried so far (from the trailer of the last chunk)
    data class Running(val attempted: Int, val total: Int) : CellCheckState

    // [atWallMs] = wall clock time of the end, for "Checked 12:40"
    data class Done(val atWallMs: Long) : CellCheckState
    data class Failed(val problem: CheckProblem) : CellCheckState
}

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

    // The one-tap cell check (several REQUEST_CELL_BLOCK chunks under the adapter's 15 s batch cap). Only the real link and the
    // switching link do it; nothing starts by itself and nothing repeats
    val cellCheck: StateFlow<CellCheckState> get() = NO_CHECK
    fun checkCells() {}

    // Stops a running check and sends OFF once
    fun cancelCheck() {}

    // The user stopped a check: a cell request still on its way is given up quietly (no timeout issue, the cells read stay)
    fun abortCellRequest() {}

    // Tells the adapter to stop its running cell check / fault code job (once, never retried); the app side is cancelled separately
    fun stopAdapterJob() {}

    // A fault code request the adapter refused as busy (ATT 0x84) even after the link's retries: the ECU that was asked
    val dtcBusy: kotlinx.coroutines.flow.SharedFlow<Int> get() = NO_DTC_BUSY

    // Latest answer of an on-demand DTC read (null before the first). Only the real adapter with CAP_DTC_READ has one
    val dtc: StateFlow<DtcResult?> get() = NO_DTC
    fun requestDtc(ecu: Int) {}

    // The answer to every Control write the real link made (none for the others)
    val controlResults: kotlinx.coroutines.flow.SharedFlow<ControlResult> get() = NO_RESULTS

    // Asks the adapter to forget this device's bond and open its pairing window (needs the capability and a live link)
    fun releaseBond() {}

    // The adapter polls the car ONLY on request. A screen or a trip names what it wants ([owner] -> profile, null = nothing);
    // the strongest wish counts, and with no wish the adapter is told OFF. Nothing starts polling by itself
    fun wantPolling(owner: String, profile: PollProfile?) {}

    // The car is closed (Android Auto / power / USB events): every wish is dropped and OFF is sent at once
    fun carClosed() {}

    // Nobody needs the data for now (no touch for minutes, screen off, app not in front): the screen's wish is parked, the rest
    // dropped, OFF is sent. [resumePolling] (a touch of the user) gives the parked screen wish back. A wish made
    // meanwhile (a screen entered again) stands as usual
    fun suspendPolling() {}

    // False while the app is not in front and no trip is navigating: nothing may poll (a change to false suspends, to true lets wishes ask again)
    fun setPollingAllowed(allowed: Boolean) {}
    fun resumePolling() {}

    // 10w: true while a user-started read (cell check, fault codes) is outstanding: the parked rule counts it as presence (see VehiclePollingGuard)
    val readActive: Boolean get() = cellCheck.value is CellCheckState.Running

    // 10w: how often a cell request start was refused as busy (0x83 / 0x84) and given up after its retries: the check says "adapter busy" instead of "Check failed"
    val cellBusyCount: Int get() = 0

    // 10v: connects at once when the link waits for its retry backoff (the Resume button); hard failures (no bond, no permission) stay as they are
    fun reconnectNow() {}

    // Immediate silence on the car bus: every queued / retried request is dropped, then OFF (and STOP_JOB) go out first, without spacing.
    // The default (mock, fakes) is the one OFF
    fun silence() { send(ControlCommand.SetPollProfile(PollProfile.OFF)) }

    // The hard gate of the real link: while false no CAN-causing write ([ControlCommand.causesCan]) is written (OFF and STOP_JOB always are)
    fun setCanAllowed(allowed: Boolean) {}

    // True while the screen's wish is parked (dead-man, screen off): the values go stale and the Charge tab offers "Resume"
    val pollingParked: StateFlow<Boolean> get() = NO_PARK

    // 2026-12-14 parked dead-man: standing still for a minute without a touch silences exactly like a focus loss (hard gate closed, OFF + STOP_JOB, purge),
    // whatever Android lifecycle events did or did not arrive. Only [resumePolling] (touch / Resume button / moving), or a focus gain, lifts it
    fun parkSilence() {}

    // The gate the polling guard sets: while a parked / 12 V silence is latched, [resumePolling] and a focus gain lift it only when the gate says true
    // (a true answer means the latch IS lifted now). Default: nothing blocks
    fun setResumeGate(gate: () -> Boolean) {}

    // True while the polling is silenced by [parkSilence]: the dashboard shows "paused (parked)" with a Resume button
    val standstillParked: StateFlow<Boolean> get() = NO_PARK
}

private val NO_DTC_BUSY: kotlinx.coroutines.flow.SharedFlow<Int> = kotlinx.coroutines.flow.MutableSharedFlow()
private val NO_RESULTS:kotlinx.coroutines.flow.SharedFlow<ControlResult> = kotlinx.coroutines.flow.MutableSharedFlow()
private val NO_DTC: StateFlow<DtcResult?> = kotlinx.coroutines.flow.MutableStateFlow(null)
private val NO_CHECK: StateFlow<CellCheckState> = kotlinx.coroutines.flow.MutableStateFlow(CellCheckState.Idle)
private val NO_PARK: StateFlow<Boolean> = kotlinx.coroutines.flow.MutableStateFlow(false)
