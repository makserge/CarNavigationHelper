package com.smsoft.carnavigationhelper.ui.map

import androidx.lifecycle.Lifecycle
import com.smsoft.carnavigationhelper.ui.map.MapViewLifecycle.Step
import org.junit.Assert.assertEquals
import org.junit.Test

class MapViewLifecycleTest {
    @Test
    fun replayedEventsCallEachStepOnce() {
        val t = MapViewLifecycle()
        val steps = ArrayList<Step>()
        for (e in listOf(Lifecycle.Event.ON_CREATE, Lifecycle.Event.ON_START, Lifecycle.Event.ON_RESUME)) steps += t.onEvent(e)
        // the old code additionally called create, start and resume by hand
        steps += t.onEvent(Lifecycle.Event.ON_CREATE) + t.onEvent(Lifecycle.Event.ON_START) + t.onEvent(Lifecycle.Event.ON_RESUME)
        assertEquals(listOf(Step.CREATE, Step.START, Step.RESUME), steps)
    }

    @Test
    fun nothingRunsAfterDestroyOnRotation() {
        val t = MapViewLifecycle()
        for (e in listOf(Lifecycle.Event.ON_CREATE, Lifecycle.Event.ON_START, Lifecycle.Event.ON_RESUME)) t.onEvent(e)
        val down = t.onEvent(Lifecycle.Event.ON_PAUSE) + t.onEvent(Lifecycle.Event.ON_STOP) + t.onEvent(Lifecycle.Event.ON_DESTROY)
        assertEquals(listOf(Step.PAUSE, Step.STOP, Step.DESTROY), down)
        // the composable is disposed afterwards: no second pause, stop or destroy
        assertEquals(emptyList<Step>(), t.dispose())
    }

    @Test
    fun disposeWhileRunningDoesWhatIsStillDue() {
        val t = MapViewLifecycle()
        t.onEvent(Lifecycle.Event.ON_CREATE)
        t.onEvent(Lifecycle.Event.ON_START)
        assertEquals(listOf(Step.STOP, Step.DESTROY), t.dispose())
    }
}
