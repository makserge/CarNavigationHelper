package com.smsoft.carnavigationhelper.vehicle.ui

import com.smsoft.carnavigationhelper.vehicle.ble.ScannedDevice
import kotlinx.coroutines.flow.MutableStateFlow

/**
 * Lets a debug build show any of the 20 pairing screen states (for screenshots). Only the debug receiver
 * (src/debug, PairingDebugReceiver) ever sets it; in a release build it stays null and changes nothing.
 */
object PairingPreviewState {
    val state = MutableStateFlow<PairingScreenState?>(null)

    private val one = ScannedDevice("AA:BB:CC:DD:EE:01", "CarNav-1234", -50)
    private val two = ScannedDevice("AA:BB:CC:DD:EE:02", "CarNav-5678", -60)
    private val three = ScannedDevice("AA:BB:CC:DD:EE:03", "CarNav-9012", -70)

    /** A made-up view of [s]: the real step, buttons and texts, a sample adapter name, 3 adapters for CHOOSE. */
    fun view(s: PairingScreenState): PairingView {
        val adapters = when (s) {
            PairingScreenState.CHOOSE -> listOf(one, two, three)
            PairingScreenState.FOUND, PairingScreenState.FOUND_REPLACE -> listOf(one)
            else -> emptyList()
        }
        val (primary, secondary) = actions(s)
        return PairingView(
            state = s,
            step = stepOf(s),
            adapters = adapters,
            selected = if (s == PairingScreenState.CHOOSE) two.address else adapters.firstOrNull()?.address,
            primary = primary,
            secondary = secondary,
            subject = one.label,
            allDone = s == PairingScreenState.DONE,
        )
    }

    /** The countdown shown in the WINDOW states: 10:00. */
    fun window(s: PairingScreenState): WindowView =
        if (s == PairingScreenState.FOUND || s == PairingScreenState.CHOOSE || s == PairingScreenState.FOUND_REPLACE || s == PairingScreenState.CONFIRM_REPLACE) {
            WindowView(WindowMode.TIME, 600, 600)
        } else if (s == PairingScreenState.PAIRING) PairingCountdown.window(null, 0L)
        else WindowView(WindowMode.NONE)

    private fun stepOf(s: PairingScreenState) = when (s) {
        PairingScreenState.FOUND, PairingScreenState.CHOOSE, PairingScreenState.FOUND_REPLACE -> PairingStep.CHOOSE
        PairingScreenState.CONFIRM_REPLACE, PairingScreenState.PAIRING, PairingScreenState.DONE, PairingScreenState.NOT_CONFIRMED -> PairingStep.CONFIRM
        else -> PairingStep.REPLUG
    }

    private fun actions(s: PairingScreenState): Pair<PairingAction?, PairingAction?> = when (s) {
        PairingScreenState.PERMISSION -> PairingAction.ALLOW_BLUETOOTH to PairingAction.BACK
        PairingScreenState.BT_OFF, PairingScreenState.OLD_BOND_SETTINGS -> PairingAction.BLUETOOTH_SETTINGS to PairingAction.BACK
        PairingScreenState.NONE_FOUND, PairingScreenState.SEARCH_FAILED, PairingScreenState.REFUSED,
        PairingScreenState.NOT_CONFIRMED, PairingScreenState.NO_ANSWER -> PairingAction.SEARCH to PairingAction.BACK
        PairingScreenState.OLD_BOND -> PairingAction.REMOVE_OLD to PairingAction.BACK
        PairingScreenState.FOUND, PairingScreenState.CHOOSE, PairingScreenState.FOUND_REPLACE -> PairingAction.PAIR to PairingAction.BACK
        PairingScreenState.CONFIRM_REPLACE -> PairingAction.REPLACE to PairingAction.CANCEL_REPLACE
        PairingScreenState.DONE -> PairingAction.DONE to null
        PairingScreenState.UPDATE -> PairingAction.BACK to null
        PairingScreenState.PAIRING -> null to null
        PairingScreenState.SEARCHING, PairingScreenState.CLOSED, PairingScreenState.OTHER, PairingScreenState.BLOCKED -> null to PairingAction.BACK
    }
}
