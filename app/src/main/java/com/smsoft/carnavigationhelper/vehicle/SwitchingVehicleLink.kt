package com.smsoft.carnavigationhelper.vehicle

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/** Named wishes for an up link; the link is connected while at least one owner holds it. */
interface LinkHolds {
    fun hold(owner: String, wanted: Boolean)
}

// The one VehicleLink the screens inject: follows the "Vehicle adapter" setting and delegates to the mock or the real
// link. Switching disconnects the old link first. Nothing connects before the setting has been read (the screen's
// connect() is remembered and applied then), so a user with the real adapter selected never sees the mock start.
@OptIn(ExperimentalCoroutinesApi::class)
class SwitchingVehicleLink(
    private val scope: CoroutineScope,
    choice: Flow<AdapterChoice?>,
    private val mockLink: VehicleLink,
    private val realLink: VehicleLink,
) : VehicleLink, LinkHolds {
    private val active = MutableStateFlow(mockLink)
    // Who wants the link up: the vehicle screen (connect/disconnect) and the app keeper (hold). It stays connected
    // while anyone wants it; the owners are named, so a repeated connect() or a double disconnect() can not unbalance it
    private val owners = HashSet<String>()
    private var loaded = false
    // Paused: the link is down and stays down (an adapter firmware update needs the one BLE connection), whoever wants it up
    private val pausers = HashSet<String>()
    private val paused: Boolean get() = pausers.isNotEmpty()

    init {
        scope.launch {
            choice.filterNotNull().distinctUntilChanged().collect { c ->
                synchronized(this@SwitchingVehicleLink) {
                    val next = if (c == AdapterChoice.REAL) realLink else mockLink
                    val old = active.value
                    loaded = true
                    if (old !== next) {
                        old.disconnect()
                        active.value = next
                    }
                    if (owners.isNotEmpty() && !paused) next.connect()
                }
            }
        }
    }

    private fun <T> follow(initial: T, pick: (VehicleLink) -> StateFlow<T>): StateFlow<T> =
        active.flatMapLatest { pick(it) }.stateIn(scope, SharingStarted.Eagerly, initial)

    override val source = follow(mockLink.source.value) { it.source }
    override val dataIsMock = follow(mockLink.dataIsMock.value) { it.dataIsMock }
    override val connectionState = follow(mockLink.connectionState.value) { it.connectionState }
    override val issue = follow(mockLink.issue.value) { it.issue }
    override val status = follow(mockLink.status.value) { it.status }
    override val deviceInfo = follow(mockLink.deviceInfo.value) { it.deviceInfo }
    override val signals = follow(mockLink.signals.value) { it.signals }
    override val cellBlock = follow(mockLink.cellBlock.value) { it.cellBlock }
    override val mock: MockControl? get() = active.value.mock

    override fun connect() = hold(OWNER_SCREEN, true)

    override fun disconnect() = hold(OWNER_SCREEN, false)

    @Synchronized
    override fun hold(owner: String, wanted: Boolean) {
        if (wanted) owners.add(owner) else owners.remove(owner)
        if (!loaded) return
        if (owners.isNotEmpty()) {
            if (wanted && !paused) active.value.connect()
        } else {
            active.value.disconnect()
        }
    }

    // Takes the link down while the adapter firmware is checked or updated, and lets it come back afterwards (when
    // somebody wants it). Idempotent
    // Named, like the owners of the connection: the check and the update can overlap without un-pausing each other
    @Synchronized
    fun setPaused(owner: String, value: Boolean) {
        val before = paused
        if (value) pausers.add(owner) else pausers.remove(owner)
        if (before == paused || !loaded) return
        if (paused) active.value.disconnect() else if (owners.isNotEmpty()) active.value.connect()
    }

    val isPaused: Boolean @Synchronized get() = paused

    // Pauses and waits until the vehicle link has really let the adapter go: the adapter takes exactly one BLE connection
    // (the OTA service is a second service on that same connection), and disconnect() of the link only posts the
    // teardown. Waits for DISCONNECTED (or FAILED) and then [settleMs] more for the controller to drop the link. False
    // when the link did not report down within [timeoutMs] (the caller goes on: its connect retries)
    suspend fun pauseAndWait(owner: String, timeoutMs: Long = PAUSE_TIMEOUT_MS, settleMs: Long = PAUSE_SETTLE_MS): Boolean {
        setPaused(owner, true)
        val down = withTimeoutOrNull(timeoutMs) {
            // the delegate's own state (always current), not the followed copy
            active.value.connectionState.first { it == LinkState.DISCONNECTED || it == LinkState.FAILED }
        } != null
        if (settleMs > 0) delay(settleMs)
        return down
    }

    companion object {
        const val OWNER_SCREEN = "screen"
        const val PAUSE_TIMEOUT_MS = 8_000L
        const val PAUSE_SETTLE_MS = 500L
    }

    override fun requestCellBlock() = active.value.requestCellBlock()
    // Nothing reaches the adapter while an OTA check or update holds the pause (e.g. no REQUEST_ADAPTER_SLEEP during a
    // session; the v3.1 firmware would only run it after the session anyway)
    override fun send(command: ControlCommand) {
        if (isPaused) return
        active.value.send(command)
    }
}
