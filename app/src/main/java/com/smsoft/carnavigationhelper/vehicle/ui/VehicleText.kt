package com.smsoft.carnavigationhelper.vehicle.ui

import androidx.compose.runtime.Composable
import androidx.compose.ui.res.stringResource
import com.smsoft.carnavigationhelper.R
import com.smsoft.carnavigationhelper.vehicle.AdapterState
import com.smsoft.carnavigationhelper.vehicle.AgeText
import com.smsoft.carnavigationhelper.vehicle.CarState
import com.smsoft.carnavigationhelper.vehicle.ChargeState
import com.smsoft.carnavigationhelper.vehicle.ErrorCodes
import com.smsoft.carnavigationhelper.vehicle.LinkIssue
import com.smsoft.carnavigationhelper.vehicle.LinkProblem
import com.smsoft.carnavigationhelper.vehicle.LinkState

// Maps the pure enums and codes of the vehicle package to the English strings of strings_vehicle.xml

@Composable
fun linkStateText(s: LinkState): String = stringResource(
    when (s) {
        LinkState.DISCONNECTED -> R.string.vehicle_link_disconnected
        LinkState.CONNECTING -> R.string.vehicle_link_connecting
        LinkState.CONNECTED -> R.string.vehicle_link_connected
        LinkState.WAITING_RETRY -> R.string.vehicle_link_retry
        LinkState.FAILED -> R.string.vehicle_link_failed
    },
)

@Composable
fun issueText(i: LinkIssue): String = when (i.problem) {
    LinkProblem.GATT_ERROR -> stringResource(R.string.vehicle_issue_gatt_error, i.code)
    LinkProblem.MTU_TOO_SMALL -> stringResource(R.string.vehicle_issue_mtu_small, i.code)
    LinkProblem.CONTROL_REJECTED -> stringResource(R.string.vehicle_issue_control_rejected, i.code)
    else -> stringResource(
        when (i.problem) {
            LinkProblem.NOT_PAIRED -> R.string.vehicle_issue_not_paired
            LinkProblem.BLUETOOTH_OFF -> R.string.vehicle_issue_bluetooth_off
            LinkProblem.PERMISSION_MISSING -> R.string.vehicle_issue_permission
            LinkProblem.AUTH_FAILED -> R.string.vehicle_issue_auth_failed
            LinkProblem.PROTOCOL_MISMATCH -> R.string.vehicle_issue_protocol_mismatch
            LinkProblem.APP_UPDATE_REQUIRED -> R.string.vehicle_issue_app_update
            LinkProblem.CONNECT_TIMEOUT -> R.string.vehicle_issue_connect_timeout
            LinkProblem.SERVICE_MISSING -> R.string.vehicle_issue_service_missing
            LinkProblem.ADAPTER_ASLEEP -> R.string.vehicle_issue_adapter_asleep
            LinkProblem.CELL_BLOCK_UNSUPPORTED -> R.string.vehicle_issue_cell_unsupported
            LinkProblem.CELL_BLOCK_TIMEOUT -> R.string.vehicle_issue_cell_timeout
            else -> R.string.vehicle_issue_bad_frames
        },
    )
}

@Composable
fun adapterStateText(raw: Int): String = stringResource(
    when (AdapterState.fromValue(raw)) {
        AdapterState.BOOT -> R.string.vehicle_state_boot
        AdapterState.LISTEN_ONLY_ASLEEP -> R.string.vehicle_state_listen_asleep
        AdapterState.CAR_AWAKE_PASSIVE -> R.string.vehicle_state_awake_passive
        AdapterState.ACTIVE_POLLING -> R.string.vehicle_state_active
        AdapterState.CHARGING_POLLING -> R.string.vehicle_state_charging
        AdapterState.ADAPTER_SLEEP -> R.string.vehicle_state_adapter_sleep
        AdapterState.FAULT -> R.string.vehicle_state_fault
        null -> R.string.vehicle_state_unknown
    },
)

@Composable
fun carStateText(raw: Int): String = stringResource(
    when (CarState.fromValue(raw)) {
        CarState.ASLEEP -> R.string.vehicle_car_asleep
        CarState.AWAKE_PARKED -> R.string.vehicle_car_awake_parked
        CarState.READY_DRIVING -> R.string.vehicle_car_driving
        CarState.CHARGING_AC -> R.string.vehicle_car_charging_ac
        CarState.CHARGING_DC -> R.string.vehicle_car_charging_dc
        CarState.GOING_TO_SLEEP -> R.string.vehicle_car_going_to_sleep
        CarState.UNKNOWN, null -> R.string.vehicle_car_unknown
    },
)

@Composable
fun chargeStateText(value: Int?): String = stringResource(
    when (value?.let { ChargeState.fromValue(it) }) {
        ChargeState.UNPLUGGED -> R.string.vehicle_charge_unplugged
        ChargeState.PLUGGED_IDLE -> R.string.vehicle_charge_plugged_idle
        ChargeState.AC -> R.string.vehicle_charge_ac
        ChargeState.DC -> R.string.vehicle_charge_dc
        ChargeState.COMPLETE -> R.string.vehicle_charge_complete
        ChargeState.FAULT -> R.string.vehicle_charge_fault
        null -> R.string.vehicle_charge_unknown
    },
)

@Composable
fun errorCodeText(code: Int): String = stringResource(
    when (code) {
        ErrorCodes.NONE -> R.string.vehicle_error_none
        ErrorCodes.BUS_OFF -> R.string.vehicle_error_bus_off
        ErrorCodes.ERROR_PASSIVE -> R.string.vehicle_error_error_passive
        ErrorCodes.BITRATE_UNCONFIRMED -> R.string.vehicle_error_bitrate
        ErrorCodes.UDS_TIMEOUT_BACKOFF -> R.string.vehicle_error_uds_timeout
        ErrorCodes.NRC_BACKOFF -> R.string.vehicle_error_nrc
        ErrorCodes.WATCHDOG_RESET -> R.string.vehicle_error_watchdog
        ErrorCodes.BROWNOUT_RESET -> R.string.vehicle_error_brownout
        ErrorCodes.UNDERVOLTAGE_GUARD -> R.string.vehicle_error_undervoltage
        ErrorCodes.TX_GATE_REJECT -> R.string.vehicle_error_tx_gate
        ErrorCodes.BLE_AUTH_FAILURE -> R.string.vehicle_error_ble_auth
        ErrorCodes.MOCK_SCENARIO_ERROR -> R.string.vehicle_error_mock_scenario
        else -> R.string.vehicle_error_unknown
    },
)

@Composable
fun ageText(age: AgeText): String = when (age) {
    is AgeText.Seconds -> stringResource(R.string.vehicle_age_s, age.n.toInt())
    is AgeText.Minutes -> stringResource(R.string.vehicle_age_min, age.n.toInt())
    is AgeText.Hours -> stringResource(R.string.vehicle_age_h, age.n.toInt())
    AgeText.Unknown -> stringResource(R.string.vehicle_age_unknown)
}
