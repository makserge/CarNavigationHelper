package com.smsoft.carnavigationhelper.nav.ev

import com.smsoft.carnavigationhelper.nav.NavigationState

/**
 * Whether an EV trip holds the audio keep-alive (pure, unit-tested). Only while a leg is driven: the charging stop
 * (AT_STOP, 30-60 minutes until "Continue") and an un-dismissed navigation error must not keep the output and the car's
 * media source busy. The prompt at the stop is covered by the grace period that follows the end of the hold
 * ([com.smsoft.carnavigationhelper.nav.AudioPathPolicy.GRACE_MS]), and "Continue" starts the next leg, which holds again.
 */
object EvAudioHold {
    fun active(phase: EvPhase, nav: NavigationState): Boolean = phase == EvPhase.NAVIGATING && nav !is NavigationState.Error
}
