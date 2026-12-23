package com.smsoft.carnavigationhelper.vehicle.ui

import com.smsoft.carnavigationhelper.vehicle.ble.AdvCompat
import com.smsoft.carnavigationhelper.vehicle.ble.PairingProblem
import com.smsoft.carnavigationhelper.vehicle.ble.PairingUi
import com.smsoft.carnavigationhelper.vehicle.ble.RowState
import com.smsoft.carnavigationhelper.vehicle.ble.ScannedDevice

// Pure state mapping of the pairing step screen (no Compose): the controller's PairingUi becomes one of 20 screen states,
// each with its step, its one primary action and its one secondary action (design review 2026-12-10, section 2.5)

enum class PairingStep { REPLUG, CHOOSE, CONFIRM }

enum class PairingScreenState {
    PERMISSION, BT_OFF, SEARCHING, NONE_FOUND, SEARCH_FAILED, CLOSED, OTHER, BLOCKED,
    OLD_BOND, OLD_BOND_SETTINGS, FOUND, CHOOSE, FOUND_REPLACE, CONFIRM_REPLACE, PAIRING, DONE,
    REFUSED, NOT_CONFIRMED, NO_ANSWER, UPDATE,
}

enum class PairingAction { ALLOW_BLUETOOTH, BLUETOOTH_SETTINGS, SEARCH, REMOVE_OLD, PAIR, REPLACE, CANCEL_REPLACE, DONE, BACK }

data class PairingView(
    val state: PairingScreenState,
    val step: PairingStep,
    /** The adapters offered as cards (step 2): only selectable ones. */
    val adapters: List<ScannedDevice>,
    val selected: String?,
    val primary: PairingAction?,
    val secondary: PairingAction?,
    /** The primary button exists but is off (several adapters, none chosen yet). */
    val primaryEnabled: Boolean = true,
    /** The name shown in the one line (%s): the adapter found, paired, or the old pairing to remove. */
    val subject: String? = null,
    /** The Android pairing "Remove old pairing" acts on. */
    val oldAddress: String? = null,
    val allDone: Boolean = false,
    /** PAIRING: when the bonding request started (the 30 s countdown counts from here). */
    val startedAtMs: Long? = null,
) {
    /** Leaving the screen while Android bonds could leave a bond the app does not know: Back is blocked then. */
    val canLeave: Boolean get() = state != PairingScreenState.PAIRING
}

private fun PairingScreenState.step(): PairingStep = when (this) {
    PairingScreenState.FOUND, PairingScreenState.CHOOSE, PairingScreenState.FOUND_REPLACE -> PairingStep.CHOOSE
    PairingScreenState.CONFIRM_REPLACE, PairingScreenState.PAIRING, PairingScreenState.DONE, PairingScreenState.NOT_CONFIRMED -> PairingStep.CONFIRM
    else -> PairingStep.REPLUG
}

private fun PairingScreenState.primary(): PairingAction? = when (this) {
    PairingScreenState.PERMISSION -> PairingAction.ALLOW_BLUETOOTH
    PairingScreenState.BT_OFF, PairingScreenState.OLD_BOND_SETTINGS -> PairingAction.BLUETOOTH_SETTINGS
    PairingScreenState.NONE_FOUND, PairingScreenState.SEARCH_FAILED, PairingScreenState.REFUSED,
    PairingScreenState.NOT_CONFIRMED, PairingScreenState.NO_ANSWER -> PairingAction.SEARCH
    PairingScreenState.OLD_BOND -> PairingAction.REMOVE_OLD
    PairingScreenState.FOUND, PairingScreenState.CHOOSE, PairingScreenState.FOUND_REPLACE -> PairingAction.PAIR
    PairingScreenState.CONFIRM_REPLACE -> PairingAction.REPLACE
    PairingScreenState.DONE -> PairingAction.DONE
    PairingScreenState.UPDATE -> PairingAction.BACK
    PairingScreenState.SEARCHING, PairingScreenState.CLOSED, PairingScreenState.OTHER,
    PairingScreenState.BLOCKED, PairingScreenState.PAIRING -> null
}

private fun PairingScreenState.secondary(): PairingAction? = when (this) {
    PairingScreenState.CONFIRM_REPLACE -> PairingAction.CANCEL_REPLACE
    PairingScreenState.PAIRING, PairingScreenState.DONE, PairingScreenState.UPDATE -> null
    else -> PairingAction.BACK
}

private val WAITING = setOf(PairingScreenState.CLOSED, PairingScreenState.OTHER, PairingScreenState.BLOCKED)

/** [selected]: the address the user chose among several adapters (null = none). */
fun PairingUi.toView(selected: String?): PairingView {
    fun label(address: String?): String? =
        address?.let { a -> devices.firstOrNull { it.address == a }?.label ?: oldBonds.firstOrNull { it.address == a }?.label ?: a }

    val rows = devices.map { it to rowState(it.address) }
    val selectable = rows.filter { it.second == RowState.SELECTABLE }.map { it.first }
    val staleDevice = rows.firstOrNull { it.second == RowState.STALE }?.first
    val oldDevice = rows.firstOrNull { it.second == RowState.OLD_BOND }?.first ?: oldBonds.firstOrNull()

    fun make(
        state: PairingScreenState,
        adapters: List<ScannedDevice> = emptyList(),
        chosen: String? = null,
        enabled: Boolean = true,
        subject: String? = null,
        old: String? = null,
    ) = PairingView(
        state, state.step(), adapters, chosen,
        // The search by itself has ended (10 minutes): the waiting states then offer "Search again" instead of a dead end
        state.primary() ?: if (!scanning && state in WAITING) PairingAction.SEARCH else null,
        state.secondary(),
        primaryEnabled = enabled, subject = subject, oldAddress = old, allDone = state == PairingScreenState.DONE,
    )

    return when {
        pairedAddress != null -> make(PairingScreenState.DONE, subject = label(pairedAddress))
        pairingAddress != null -> make(PairingScreenState.PAIRING, subject = label(pairingAddress)).copy(startedAtMs = pairingStartedAtMs)
        confirmReplace != null -> make(PairingScreenState.CONFIRM_REPLACE, subject = label(confirmReplace), chosen = confirmReplace)
        problem != null -> when (problem) {
            PairingProblem.PERMISSION_MISSING -> make(PairingScreenState.PERMISSION)
            PairingProblem.BLUETOOTH_OFF -> make(PairingScreenState.BT_OFF)
            PairingProblem.SCAN_FAILED -> make(PairingScreenState.SEARCH_FAILED)
            PairingProblem.STALE_BOND -> make(PairingScreenState.OLD_BOND_SETTINGS, subject = label(staleAddress))
            PairingProblem.REFUSED -> make(PairingScreenState.REFUSED)
            PairingProblem.BOND_FAILED -> make(PairingScreenState.NOT_CONFIRMED)
            PairingProblem.ADAPTER_NO_ANSWER -> make(PairingScreenState.NO_ANSWER)
            null -> error("unreachable")
        }
        removeFailed -> make(PairingScreenState.OLD_BOND_SETTINGS, subject = oldDevice?.label ?: label(staleAddress))
        oldDevice != null -> make(PairingScreenState.OLD_BOND, subject = oldDevice.label, old = oldDevice.address)
        staleDevice != null -> make(PairingScreenState.OLD_BOND_SETTINGS, subject = staleDevice.label)
        selectable.isNotEmpty() -> {
            val chosen = if (selectable.size == 1) selectable[0].address else selected?.takeIf { s -> selectable.any { it.address == s } }
            val one = selectable.firstOrNull { it.address == chosen }
            when {
                selectable.size > 1 -> make(PairingScreenState.CHOOSE, selectable, chosen, enabled = chosen != null, subject = one?.label)
                replacesOtherDevice(chosen!!) -> make(PairingScreenState.FOUND_REPLACE, selectable, chosen, subject = one?.label)
                else -> make(PairingScreenState.FOUND, selectable, chosen, subject = one?.label)
            }
        }
        else -> {
            val states = rows.map { it.second }.toSet()
            val unknown = devices.any { d -> d.adv != null && d.adv.compat != AdvCompat.OK }
            when {
                RowState.UPDATE_UNKNOWN in states || unknown -> make(PairingScreenState.UPDATE)
                RowState.BLOCKED in states -> make(PairingScreenState.BLOCKED)
                RowState.OTHER in states -> make(PairingScreenState.OTHER)
                RowState.CLOSED in states -> make(PairingScreenState.CLOSED)
                scanning -> make(PairingScreenState.SEARCHING)
                else -> make(PairingScreenState.NONE_FOUND)
            }
        }
    }
}
