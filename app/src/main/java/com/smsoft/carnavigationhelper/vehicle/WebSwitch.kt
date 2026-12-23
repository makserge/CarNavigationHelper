package com.smsoft.carnavigationhelper.vehicle

import com.smsoft.carnavigationhelper.vehicle.ble.AdapterWire

// The adapter's Wi-Fi network and web page switch (Settings > Vehicle adapter). The state shown always comes from the
// adapter's Status flags, never from the last command that was sent.
enum class WebSwitchMessage { NONE, BUSY, FAILED, WAIT }

data class WebSwitchUi(
    /** The row is shown: the link is up and the adapter has the capability. */
    val visible: Boolean,
    /** The stored setting is off. */
    val off: Boolean,
    /** The network is up now. */
    val apUp: Boolean,
    /** The network name: "CarNav-" + the last 4 hex digits of the hardware id (the advertised BLE name). */
    val network: String = "CarNav",
) {
    // "On until parked" is offered only while the switch is off
    val onceOffered: Boolean get() = visible && off

    companion object {
        val HIDDEN = WebSwitchUi(visible = false, off = false, apUp = false)
    }
}

object WebSwitchRules {
    // Not shown without the link, the capability or a first Status (the state would be a guess)
    fun ui(state: LinkState, info: DeviceInfo?, status: AdapterStatus?): WebSwitchUi =
        if (state == LinkState.CONNECTED && info?.hasWebSwitch == true && status != null) {
            WebSwitchUi(visible = true, off = status.webOff, apUp = status.webApUp, network = networkName(info))
        } else {
            WebSwitchUi.HIDDEN
        }

    fun networkName(info: DeviceInfo): String = "CarNav-" + info.hwId.takeLast(4).uppercase()

    // The adapter's refusal of a 0x24 write as a message: 0x84 = an update runs, anything else = not accepted
    fun message(result: ControlResult): WebSwitchMessage = when {
        result.opcode != AdapterWire.OP_SET_WEB || result.ok -> WebSwitchMessage.NONE
        result.status == AdapterWire.ERR_NOT_ALLOWED_NOW -> WebSwitchMessage.BUSY
        else -> WebSwitchMessage.FAILED
    }
}

// Sends 0x24 with the spacing the adapter demands (one per 2 s): a tap that comes too soon is not sent, so the adapter never
// has to answer 0x83. Only the three modes can be built (ControlCommand.SetWeb checks)
class WebSwitchSender(
    private val send: (ControlCommand) -> Unit,
    private val nowMs: () -> Long,
    private val spacingMs: Long = AdapterWire.SET_WEB_APP_SPACING_MS,
) {
    enum class Outcome { SENT, TOO_SOON, BAD_MODE }

    private var lastSentMs: Long? = null

    fun set(mode: Int): Outcome {
        if (mode !in 0..AdapterWire.WEB_MODE_MAX) return Outcome.BAD_MODE
        val now = nowMs()
        val last = lastSentMs
        if (last != null && now - last < spacingMs) return Outcome.TOO_SOON
        lastSentMs = now
        send(ControlCommand.SetWeb(mode))
        return Outcome.SENT
    }
}
