package com.smsoft.carnavigationhelper.data.server

// What the second sync server really does in this process. The stored switch only says what the user wants: when
// Android refused a start in the background, the switch stays on while nothing runs
enum class ServerState {
    STOPPED,
    // A start was requested, or the service is setting the server up (also a restart after Apply)
    STARTING,
    // The server socket is open: ContentServer.start() succeeded
    RUNNING,
}

// Pure decisions about the server's real state, kept apart so they can be unit-tested without Android
object ServerStateRules {
    // How long a switched-on server may be not running before the settings warn about it, so that a normal start
    // (a second or two) does not flash the warning
    const val NOT_RUNNING_GRACE_MS = 5_000L

    // The process started or the app came to the foreground: start the server if the user switched it on and none
    // runs or is on its way. A server that can not start turns its switch off (ContentServerService.refuse), so
    // this never loops
    fun shouldStartOnForeground(switchOn: Boolean, state: ServerState): Boolean =
        switchOn && state == ServerState.STOPPED

    // A start request marks "starting" only when stopped. A running or starting server keeps its state: the service
    // reports a restart itself
    fun afterStartRequest(state: ServerState): ServerState =
        if (state == ServerState.STOPPED) ServerState.STARTING else state

    // Android refused the start (12+, from the background): takes back the mark that request made, never a state
    // the service has reached since. before is the state the request found
    fun afterStartRefused(state: ServerState, before: ServerState): ServerState =
        if (before == ServerState.STOPPED && state == ServerState.STARTING) ServerState.STOPPED else state

    // The settings warn "Switched on, but not running" once the grace period is over and the server still does not run
    fun showNotRunningHint(switchOn: Boolean, state: ServerState, graceOver: Boolean): Boolean =
        switchOn && state != ServerState.RUNNING && graceOver

    // Apply always saves the port and key, which needs no network. Only a switched-on server is restarted, and that
    // needs the Local network permission; with the server off nothing starts, so nothing is asked
    fun applyNeedsLocalNetwork(serverEnabled: Boolean): Boolean = serverEnabled
}
