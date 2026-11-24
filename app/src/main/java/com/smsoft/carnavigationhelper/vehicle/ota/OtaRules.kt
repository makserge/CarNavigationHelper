package com.smsoft.carnavigationhelper.vehicle.ota

import com.smsoft.carnavigationhelper.vehicle.AdapterChoice
import com.smsoft.carnavigationhelper.vehicle.CarState

// Why "Start" is not available yet. The first one in this order is shown (OtaStartRules.blocker), nothing else is
// needed to explain the button. Pure, unit-tested.
enum class OtaBlocker {
    MOCK_ADAPTER, // the vehicle adapter setting is Mock
    NOT_PAIRED,
    NAVIGATING, // a navigation or EV trip is active
    CAR_ACTIVE, // the vehicle signals say the car drives or charges
    NOT_CHECKED, // the adapter has not been read yet (or the check failed)
    RUNNING, // an update is running
    NO_PACKAGE,
    PACKAGE_INVALID,
    ADAPTER_REFUSES, // the adapter's own Info says a preflight rule fails (window, board, keys, version, interlock)
    NOT_CONFIRMED, // the safety checkbox is not ticked
}

data class OtaStartInputs(
    val choice: AdapterChoice,
    val paired: Boolean,
    val navigating: Boolean,
    // null = no vehicle data (no Status from the adapter)
    val carState: CarState?,
    val info: OtaInfo?,
    val running: Boolean,
    val selected: OtaPackageEntry?,
    val confirmed: Boolean,
)

object OtaStartRules {
    fun blocker(i: OtaStartInputs): OtaBlocker? = when {
        i.running -> OtaBlocker.RUNNING
        i.choice != AdapterChoice.REAL -> OtaBlocker.MOCK_ADAPTER
        !i.paired -> OtaBlocker.NOT_PAIRED
        i.navigating -> OtaBlocker.NAVIGATING
        carActive(i.carState) -> OtaBlocker.CAR_ACTIVE
        i.info == null -> OtaBlocker.NOT_CHECKED
        i.selected == null -> OtaBlocker.NO_PACKAGE
        !i.selected.usable -> OtaBlocker.PACKAGE_INVALID
        i.selected.header != null && OtaPreflight.check(i.info, i.selected.header) != null -> OtaBlocker.ADAPTER_REFUSES
        !i.confirmed -> OtaBlocker.NOT_CONFIRMED
        else -> null
    }

    // The vehicle signals that rule an update out. Without vehicle data (null) only the owner's confirmation counts
    fun carActive(state: CarState?): Boolean =
        state == CarState.READY_DRIVING || state == CarState.CHARGING_AC || state == CarState.CHARGING_DC

    // The problem of the adapter's Info against the package, for the text under the list
    fun adapterProblem(i: OtaStartInputs): OtaProblem? {
        val info = i.info ?: return null
        val header = i.selected?.header ?: return null
        return OtaPreflight.check(info, header)
    }

    fun noVehicleData(carState: CarState?): Boolean = carState == null || carState == CarState.UNKNOWN
}

// How a version number shows when only the number is known (the adapter reports the integer, a package carries a string)
object OtaVersionText {
    fun of(version: Long, known: List<OtaPackageEntry>): String =
        known.firstOrNull { it.header?.fwVersion == version }?.header?.versionStr?.let { "$it ($version)" } ?: version.toString()
}

// The worker's own check right before it connects (the screen's rules may be minutes old, and a re-run by the system
// has no screen at all): the real adapter, paired, no navigation or EV trip, and the vehicle signals do not say the car
// drives or charges. The adapter's fresh Info is then checked by OtaClient (OtaPreflight) before BEGIN. Pure, unit-tested
object OtaWorkerRules {
    fun refusal(choice: AdapterChoice?, address: String?, navigating: Boolean, carState: CarState?): OtaProblem? = when {
        choice != AdapterChoice.REAL || address == null -> OtaProblem.NOT_PAIRED
        navigating -> OtaProblem.INTERLOCK
        OtaStartRules.carActive(carState) -> OtaProblem.CAR_ACTIVE
        else -> null
    }
}

// The result of a run that was stopped and not started again (OtaRunGate): where it got to is unknown, it may have
// sent FINISH, so never "the old firmware stays". Pure, unit-tested
object OtaInterrupted {
    val outcome: OtaOutcome.Failed get() = OtaOutcome.Failed(OtaProblem.INTERRUPTED, newImageMayRun = true)
}

// A run starts only once, and only from the user's Start: Start writes a one-shot token (stored, and in the work's
// input). The worker takes it before it does anything; a second run of the same work (WorkManager re-runs work that
// the system stopped or that died with the process: runAttemptCount > 0, or the token is already taken) ends at once
// without touching the adapter. Pure, unit-tested
object OtaRunGate {
    interface TokenStore {
        // Stores [token] as the one live token
        fun arm(token: String)

        // True exactly once for the live token (and clears it); false for any other or an already taken one
        fun take(token: String): Boolean
    }

    fun admit(runAttemptCount: Int, token: String?, store: TokenStore): Boolean {
        val fresh = token != null && store.take(token)
        return fresh && runAttemptCount == 0
    }
}

// A package built for mock CAN (header flag) going onto an adapter that runs a real-CAN build (Info bit 5 clear): the
// adapter would then show simulated vehicle data. Allowed (it is the owner's own signed package) but warned about
object OtaMockWarning {
    fun applies(header: OtaHeader?, info: OtaInfo?): Boolean = header != null && info != null && header.mockBuild && !info.mock
}
