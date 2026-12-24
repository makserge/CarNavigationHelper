package com.smsoft.carnavigationhelper.nav

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch

/** Setting "GPS source": where Android's position comes from while Android Auto is connected. */
enum class GpsSource(val tag: String) {
    /** AARE replaces Android's position with the car's one (default). */
    CAR("car"),

    /** AARE leaves Android's position alone, so it is the one of the BN-220 module. */
    BN220("bn220");

    companion object {
        fun fromTag(tag: String?): GpsSource = entries.firstOrNull { it.tag == tag } ?: CAR
    }
}

/** What AARE said to the chosen source. */
enum class GpsSourceStatus {
    /** Nothing to tell AARE: no BN-220. */
    IDLE,
    APPLIED,

    /** No AARE on this device: nothing replaces Android's position. */
    NO_AARE,

    /** AARE is there but did not confirm (an older build): it keeps sending the car position. */
    REFUSED,
}

/** Tells AARE whether it may replace Android's position. Blocking calls belong off the main thread. */
fun interface CarPositionGate {
    suspend fun apply(source: GpsSource): GpsSourceStatus
}

object GpsSourceRules {
    /** The boot script of the box writes this Settings.Global key: "1" when the BN-220 sent data at boot, else "0". */
    const val DETECTED_KEY = "bn220_detected"

    fun detected(value: String?): Boolean = value?.trim() == "1"

    /** The choice has no effect as long as AARE did not take it. */
    fun showRefused(source: GpsSource, status: GpsSourceStatus): Boolean =
        source == GpsSource.BN220 && status == GpsSourceStatus.REFUSED
}

/**
 * Hands the setting "GPS source" to AARE: at start, when it changes, when the BN-220 is detected and on [refresh].
 * Without a BN-220 (every other device) AARE is never called.
 */
class GpsSourceControl(
    val detected: Flow<Boolean>,
    private val choice: Flow<GpsSource>,
    private val gate: CarPositionGate,
    private val scope: CoroutineScope,
) {
    private val refreshes = MutableStateFlow(0)
    private val statusPrivate = MutableStateFlow(GpsSourceStatus.IDLE)
    val status: StateFlow<GpsSourceStatus> = statusPrivate.asStateFlow()
    private var started = false

    /** Idempotent. */
    fun start() {
        if (started) return
        started = true
        scope.launch {
            combine(detected, choice, refreshes) { present, source, tick -> Triple(present, source, tick) }
                .distinctUntilChanged()
                // One after the other: the last choice is also the last one AARE gets
                .collect { (present, source, _) ->
                    statusPrivate.value = if (present) gate.apply(source) else GpsSourceStatus.IDLE
                }
        }
    }

    /** Tells AARE again (the app came to the front): it may have been updated or reinstalled since. */
    fun refresh() {
        refreshes.value++
    }
}
