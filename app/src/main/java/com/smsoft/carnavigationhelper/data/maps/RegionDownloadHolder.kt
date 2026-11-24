package com.smsoft.carnavigationhelper.data.maps

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import javax.inject.Inject
import javax.inject.Singleton

// Application-wide owner of the live state of the region pack downloads. The background worker writes it, the Regions
// screen only observes it, so leaving, rotating or returning to the screen shows the same progress
@Singleton
class RegionDownloadHolder @Inject constructor() {
    private val _states = MutableStateFlow<Map<String, RegionDlState>>(emptyMap())

    // By region id; a region that is not in the map is idle
    val states: StateFlow<Map<String, RegionDlState>> = _states.asStateFlow()

    fun state(regionId: String): RegionDlState = _states.value[regionId] ?: RegionDlState.Idle

    fun set(regionId: String, state: RegionDlState) {
        _states.update { it + (regionId to state) }
    }

    fun onEvent(regionId: String, event: PackDownloadState) {
        _states.update { it + (regionId to RegionDlRules.reduce(it[regionId] ?: RegionDlState.Idle, event)) }
    }

    fun onCancelled(regionId: String) {
        _states.update { it + (regionId to RegionDlRules.cancelled(it[regionId] ?: RegionDlState.Idle)) }
    }

    // A result the user has seen or deleted the pack
    fun clear(regionId: String) {
        _states.update { it - regionId }
    }
}
