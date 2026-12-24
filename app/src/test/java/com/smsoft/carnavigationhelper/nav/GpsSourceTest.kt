package com.smsoft.carnavigationhelper.nav

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class GpsSourceTest {
    private val detected = MutableStateFlow(true)
    private val choice = MutableStateFlow(GpsSource.CAR)
    private var answer = GpsSourceStatus.APPLIED
    private val told = mutableListOf<GpsSource>()
    private val scope = CoroutineScope(Job() + Dispatchers.Unconfined)
    private val control = GpsSourceControl(detected, choice, { told += it; answer }, scope)

    @After
    fun tearDown() = scope.cancel()

    @Test
    fun theCarPositionIsTheDefault() {
        assertEquals(GpsSource.CAR, GpsSource.fromTag(null))
        assertEquals(GpsSource.CAR, GpsSource.fromTag("other"))
        GpsSource.entries.forEach { assertEquals(it, GpsSource.fromTag(it.tag)) }
    }

    @Test
    fun onlyTheFlagOfTheBootScriptCountsAsDetected() {
        assertTrue(GpsSourceRules.detected("1"))
        listOf(null, "", "0", "null", "true").forEach { assertFalse(GpsSourceRules.detected(it)) }
    }

    @Test
    fun aareIsToldAtStartAndOnEveryChange() {
        control.start()
        control.start()
        choice.value = GpsSource.BN220
        choice.value = GpsSource.CAR
        assertEquals(listOf(GpsSource.CAR, GpsSource.BN220, GpsSource.CAR), told)
        assertEquals(GpsSourceStatus.APPLIED, control.status.value)
    }

    @Test
    fun withoutABn220AareIsNeverCalled() {
        detected.value = false
        choice.value = GpsSource.BN220
        control.start()
        control.refresh()
        assertTrue(told.isEmpty())
        assertEquals(GpsSourceStatus.IDLE, control.status.value)
        // Plugged in: the saved choice counts from now on
        detected.value = true
        assertEquals(listOf(GpsSource.BN220), told)
        detected.value = false
        assertEquals(GpsSourceStatus.IDLE, control.status.value)
    }

    @Test
    fun aRefusedChoiceIsTriedAgainOnRefresh() {
        answer = GpsSourceStatus.REFUSED
        choice.value = GpsSource.BN220
        control.start()
        assertTrue(GpsSourceRules.showRefused(choice.value, control.status.value))
        answer = GpsSourceStatus.APPLIED
        control.refresh()
        assertEquals(2, told.size)
        assertFalse(GpsSourceRules.showRefused(choice.value, control.status.value))
    }

    @Test
    fun theHintIsOnlyForABn220ThatHasNoEffect() {
        assertFalse(GpsSourceRules.showRefused(GpsSource.CAR, GpsSourceStatus.REFUSED))
        assertFalse(GpsSourceRules.showRefused(GpsSource.BN220, GpsSourceStatus.NO_AARE))
    }
}
