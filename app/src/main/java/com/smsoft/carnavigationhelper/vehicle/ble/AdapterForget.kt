package com.smsoft.carnavigationhelper.vehicle.ble

/** What "Forget adapter" achieved on the Android side. */
data class ForgetOutcome(
    /** The Android bond is gone (or there was none). false: Android refused, the user removes it in the Bluetooth settings. */
    val osBondGone: Boolean,
    /** The adapter itself still holds its bond: it accepts a new device only after a replug or a release. */
    val adapterHoldsBond: Boolean = true,
)

/** App and Android disagree about the paired adapter (found when the screen opens). */
enum class AdapterMismatch {
    NONE,

    // The app has the adapter stored but Android has no bond with it: forget it, then pair again
    APP_ONLY,
}

object AdapterForget {
    /**
     * Forget = stop the link's retries, clear the stored adapter, remove the Android bond. The adapter's own bond is NOT
     * touched (that needs the adapter's rules: replug, or release from its page). Order: the link first, so nothing
     * reconnects while the bond goes.
     */
    fun forget(
        address: String?,
        stopLink: () -> Unit,
        clearStored: () -> Unit,
        bonds: BondTransport,
        adapterReleased: Boolean = false,
        diag: (String) -> Unit = {},
    ): ForgetOutcome {
        stopLink()
        clearStored()
        if (address == null) return ForgetOutcome(osBondGone = true, adapterHoldsBond = !adapterReleased)
        val gone = when {
            bonds.bondState(address) == BondState.NONE -> true
            else -> try { bonds.removeBond(address) } catch (_: Exception) { false }
        }
        diag("forget $address osBondGone=$gone")
        return ForgetOutcome(gone, adapterHoldsBond = !adapterReleased)
    }

    fun mismatch(storedAddress: String?, osBonded: Boolean): AdapterMismatch =
        if (storedAddress != null && !osBonded) AdapterMismatch.APP_ONLY else AdapterMismatch.NONE

    /** "AB:CD:EF:12:34:56" -> "..3456" */
    fun addressTail(address: String): String = address.replace(":", "").takeLast(4).let { "…$it" }
}
