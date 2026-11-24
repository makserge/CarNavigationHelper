package com.smsoft.carnavigationhelper.vehicle

import com.smsoft.carnavigationhelper.vehicle.mock.ScenarioCsv
import com.smsoft.carnavigationhelper.vehicle.mock.ScenarioFormatException
import com.smsoft.carnavigationhelper.vehicle.mock.UdsMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class ScenarioCsvTest {
    private val header = "t_s,mode,bus_fps,v12_mV,bus_err,uds,ble,SPEED,SOC_DISPLAY,expect_state"
    private val meta = "#carnav-scenario proto=1.0 id=77 name=unit"

    private fun csv(vararg rows: String, metaLine: String = meta, head: String = header) =
        (listOf(metaLine, head) + rows).joinToString("\n")

    private fun failsWith(text: String, part: String) {
        try {
            ScenarioCsv.parse(text)
            fail("expected a format error containing '$part'")
        } catch (e: ScenarioFormatException) {
            assertTrue(e.message, e.message!!.contains(part))
        }
    }

    @Test
    fun blankCellsKeepTheValueOfTheRowBefore() {
        val s = ScenarioCsv.parse(
            csv(
                "0,step,400,14200,0,ok,up,10,64.0,LISTEN_ONLY_ASLEEP",
                "5,,,,,,,20,,ACTIVE_POLLING",
                "9,,,,1,timeout,drop,,,",
            ),
        )
        assertEquals(77, s.id)
        assertEquals("unit", s.name)
        assertEquals(3, s.rows.size)
        val r1 = s.rows[1]
        assertEquals(5000L, r1.tMs)
        assertEquals(400.0, r1.busFps, 0.0)
        assertEquals(AdapterState.ACTIVE_POLLING, r1.expectState)
        assertEquals(20.0, r1.signals["SPEED"]!!, 0.0)
        assertEquals(64.0, r1.signals["SOC_DISPLAY"]!!, 0.0) // held
        val r2 = s.rows[2]
        assertTrue(r2.busErr)
        assertEquals(UdsMode.TIMEOUT, r2.uds)
        assertFalse(r2.bleUp)
        assertEquals(AdapterState.ACTIVE_POLLING, r2.expectState)
    }

    @Test
    fun stepHoldsAndRampInterpolatesToTheNextRow() {
        val s = ScenarioCsv.parse(
            csv(
                "0,ramp,100,14000,0,ok,up,0,60.0,ACTIVE_POLLING",
                "10,step,300,12000,,,,100,50.0,",
                "20,,,,,,,,,",
            ),
        )
        val mid = s.sampleAt(5_000)
        assertEquals(50.0, mid.signals["SPEED"]!!, 1e-9)
        assertEquals(55.0, mid.signals["SOC_DISPLAY"]!!, 1e-9)
        assertEquals(200.0, mid.busFps, 1e-9)
        assertEquals(13000.0, mid.v12mV, 1e-9)
        // the step row holds until the next keyframe
        val held = s.sampleAt(19_999)
        assertEquals(100.0, held.signals["SPEED"]!!, 0.0)
        assertEquals(1, held.rowIndex)
        // before 0 and after the last row
        assertEquals(0.0, s.sampleAt(-5).signals["SPEED"]!!, 0.0)
        assertEquals(100.0, s.sampleAt(1_000_000).signals["SPEED"]!!, 0.0)
        assertEquals(2, s.sampleAt(1_000_000).rowIndex)
    }

    @Test
    fun columnsAreFoundByNameInAnyOrderAndUnknownOnesAreIgnored() {
        val s = ScenarioCsv.parse(
            "$meta\nexpect_state,ble,uds,bus_err,v12_mV,bus_fps,mode,t_s,FUTURE_SIGNAL,SPEED\n" +
                "FAULT,drop,nrc22,1,11900,0,step,0,5,7",
        )
        assertEquals(AdapterState.FAULT, s.rows[0].expectState)
        assertEquals(UdsMode.NRC22, s.rows[0].uds)
        assertEquals(listOf("FUTURE_SIGNAL"), s.ignoredColumns)
        assertEquals(setOf("SPEED"), s.rows[0].signals.keys)
    }

    @Test
    fun aSignalWithoutAValueYetIsNotInTheRow() {
        val s = ScenarioCsv.parse(csv("0,step,0,12000,0,ok,up,,,ACTIVE_POLLING", "1,,,,,,,3,,"))
        assertTrue(s.rows[0].signals.isEmpty())
        assertEquals(3.0, s.rows[1].signals["SPEED"]!!, 0.0)
    }

    @Test
    fun newerProtocolMajorIsRefused() {
        failsWith(csv("0,step,0,12000,0,ok,up,1,1,FAULT", metaLine = "#carnav-scenario proto=2.0 id=1 name=x"), "newer")
        // a newer minor is fine
        assertEquals(3, ScenarioCsv.parse(csv("0,step,0,12000,0,ok,up,1,1,FAULT", metaLine = "#carnav-scenario proto=1.3 id=1 name=x")).protoMinor)
    }

    @Test
    fun malformedFilesAreRefusedWithAReason() {
        failsWith("t_s,mode\n0,step", "header line")
        failsWith("$meta\nt_s,mode\n0,step", "missing column")
        failsWith(csv("0,step,0,12000,0,ok,up,1,1,FAULT", "0,step,0,12000,0,ok,up,1,1,FAULT"), "increase")
        failsWith(csv("0,step,0,12000,0,ok,up,1,1"), "cells")
        failsWith(csv("0,step,0,12000,0,ok,up,abc,1,FAULT"), "bad number")
        failsWith(csv("0,step,0,12000,0,ok,up,1,1,NOPE"), "expect_state")
        failsWith(csv("0,jump,0,12000,0,ok,up,1,1,FAULT"), "mode")
        failsWith(csv("0,step,0,12000,0,maybe,up,1,1,FAULT"), "uds")
        failsWith(csv("0,step,0,12000,0,ok,sideways,1,1,FAULT"), "ble")
        failsWith(csv("0,step,0,12000,2,ok,up,1,1,FAULT"), "bus_err")
        failsWith(csv("0,step,,12000,0,ok,up,1,1,FAULT"), "required")
        failsWith("$meta\n$header", "no rows")
        failsWith(csv("0,step,0,12000,0,ok,up,1,1,FAULT", metaLine = "#carnav-scenario proto=1.0 name=x"), "id=")
    }

    @Test
    fun everyShippedScenarioParsesAndCoversTheSpecSet() {
        val all = Scenarios.source.load()
        assertEquals(
            listOf("parked_asleep", "wake_up", "driving_100", "dc_fast_120kW", "ac_11kW", "cold_battery", "low_12v", "ble_link_loss", "adapter_fault"),
            all.map { it.name },
        )
        assertEquals((1..9).toList(), all.map { it.id })
        for (s in all) {
            assertEquals(s.name, 1, s.protoMajor)
            assertTrue(s.name + " has no unknown columns", s.ignoredColumns.isEmpty())
            assertTrue(s.name, s.rows.size >= 2)
        }
        // lengths of section 5.2 (in minutes): 60, 2, 10, 30, 30, 10, 20, 5, 3
        assertEquals(listOf(60, 2, 10, 30, 30, 10, 20, 5, 3), all.map { (it.durationMs / 60_000).toInt() })
    }
}
