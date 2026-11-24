package com.smsoft.carnavigationhelper.data.transfer

// What may slow a transfer down. Read by the controller every window.
// thermalStatus: android.os.PowerManager.THERMAL_STATUS_* (0 none, 1 light, 2 moderate, 3 severe, 4+ critical)
data class TransferSignals(
    val thermalStatus: Int = 0,
    // The navigation service runs
    val navigationActive: Boolean = false,
    // The vehicle reports driving. Nothing in the app sets it yet: only the app's own navigation service counts on a
    // device (AndroidTransferSignals); a source that knows more (a vehicle bridge) can fill it in
    val driving: Boolean = false,
) {
    // One stream only, and no bandwidth probe
    val restricted: Boolean get() = navigationActive || driving

    // The transfer should be gentler: halve the streams (moderate), one stream (severe and worse)
    val hot: Boolean get() = thermalStatus >= THERMAL_MODERATE

    companion object {
        const val THERMAL_MODERATE = 2
        const val THERMAL_SEVERE = 3
    }
}

fun interface SignalSource {
    fun current(): TransferSignals
}

object NoSignals : SignalSource {
    override fun current() = TransferSignals()
}
