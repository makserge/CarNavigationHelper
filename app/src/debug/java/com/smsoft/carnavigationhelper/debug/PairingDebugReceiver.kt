package com.smsoft.carnavigationhelper.debug

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import com.smsoft.carnavigationhelper.vehicle.ui.PairingPreviewState
import com.smsoft.carnavigationhelper.vehicle.ui.PairingScreenState

/**
 * DEBUG BUILDS ONLY (src/debug). Forces one of the 20 pairing screen states while the pairing screen is open:
 *   adb shell am broadcast -n com.smsoft.carnavigationhelper/.debug.PairingDebugReceiver -e state BT_OFF
 * state = a PairingScreenState name, or "clear" to show the real state again.
 */
class PairingDebugReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (context.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE == 0) return
        val name = intent.getStringExtra("state") ?: return
        PairingPreviewState.state.value = PairingScreenState.values().firstOrNull { it.name.equals(name, ignoreCase = true) }
    }
}
