package com.smsoft.carnavigationhelper.data.transfer

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Random

class TransferControllerTest {
    private val mb = 1048576.0

    // A simulated link: goodput as a function of the streams, with optional noise. Returns the streams per window
    private fun simulate(
        controller: TransferController,
        windows: Int,
        link: (Int) -> Double,
        noise: Double = 0.0,
        signals: (Int) -> TransferSignals = { TransferSignals() },
        errors: (Int, Int) -> Int = { _, _ -> 0 },
    ): List<Pair<Int, Double>> {
        val rnd = Random(3)
        val trace = ArrayList<Pair<Int, Double>>()
        var k = controller.streams
        for (w in 0 until windows) {
            val g = link(k) * (1 + noise * (rnd.nextDouble() * 2 - 1))
            trace += k to g
            k = controller.onWindow(g, errors(w, k), false, signals(w))
        }
        return trace
    }

    private fun efficiency(trace: List<Pair<Int, Double>>, max: Double) = trace.sumOf { it.second } / (trace.size * max)

    @Test
    fun climbsToTheKneeOfALinkThatSaturatesAtTwoStreams() {
        val c = TransferController(kMax = 8, initialStreams = 1)
        val trace = simulate(c, 12, { k -> minOf(k, 2) * 10 * mb })
        assertEquals(2, trace.last().first)
        assertTrue(trace.drop(4).all { it.first == 2 })
    }

    @Test
    fun climbsToEightOnALinkThatKeepsGrowingAndReachesEightyPercent() {
        val c = TransferController(kMax = 8, initialStreams = 1)
        val trace = simulate(c, 14, { k -> k * 5 * mb })
        assertEquals(8, trace.last().first)
        assertTrue("reaches 8 within 10 windows", trace.take(10).any { it.first == 8 })
        assertTrue(efficiency(trace.drop(8), 40 * mb) >= 0.8)
    }

    @Test
    fun convergesWithinTenWindowsAndKeepsEightyPercentOfTheMaximum() {
        val c = TransferController(kMax = 8, initialStreams = 1)
        // saturates at 4 streams: 40 MB/s
        val trace = simulate(c, 30, { k -> minOf(k, 4) * 10 * mb }, noise = 0.02)
        assertTrue(trace.drop(10).all { it.first in 3..5 })
        assertTrue(efficiency(trace, 40 * mb) >= 0.8)
    }

    @Test
    fun aDiskBoundLinkSettlesAtOneOrTwoStreams() {
        val c = TransferController(kMax = 8, initialStreams = 4, startRamp = false)
        // goodput is the disk's 15 MB/s from the first stream on
        val trace = simulate(c, 30, { _ -> 15 * mb }, noise = 0.01)
        assertTrue("settles low: ${trace.last().first}", trace.last().first <= 4)
        assertTrue(efficiency(trace, 15 * mb) >= 0.95)
    }

    @Test
    fun tooManyStreamsThatHurtAreTakenBack() {
        val c = TransferController(kMax = 8, initialStreams = 1)
        // best at 3 streams, worse beyond
        val trace = simulate(c, 20, { k -> if (k <= 3) k * 10 * mb else (30 - (k - 3) * 6) * mb })
        assertEquals(3, trace.last().first)
    }

    @Test
    fun errorsHalveTheStreamsAndHold() {
        val c = TransferController(kMax = 8, initialStreams = 8, startRamp = false)
        assertEquals(4, c.onWindow(30 * mb, errors = 1, server503 = false))
        // held two windows: no climb
        assertEquals(4, c.onWindow(30 * mb, 0, false))
        assertEquals(4, c.onWindow(30 * mb, 0, false))
        assertTrue(c.streams == 4)
    }

    @Test
    fun a503HalvesTheStreams() {
        val c = TransferController(kMax = 8, initialStreams = 6, startRamp = false)
        assertEquals(3, c.onWindow(20 * mb, 0, true))
    }

    @Test
    fun navigationOrDrivingForcesOneStream() {
        val c = TransferController(kMax = 8, initialStreams = 8, startRamp = false)
        assertEquals(1, c.onWindow(20 * mb, 0, false, TransferSignals(navigationActive = true)))
        val d = TransferController(kMax = 8, initialStreams = 8, startRamp = false)
        assertEquals(1, d.onWindow(20 * mb, 0, false, TransferSignals(driving = true)))
        // and it stays at one while the signal lasts, even with the ramp
        val trace = simulate(TransferController(8, 1), 20, { k -> k * 5 * mb }, signals = { TransferSignals(driving = true) })
        assertTrue(trace.all { it.first == 1 })
    }

    @Test
    fun aHotDeviceGetsFewerStreams() {
        val moderate = TransferController(kMax = 8, initialStreams = 8, startRamp = false)
        assertEquals(4, moderate.onWindow(30 * mb, 0, false, TransferSignals(thermalStatus = 2)))
        val trace = simulate(TransferController(8, 8, startRamp = false), 10, { k -> k * 5 * mb }, signals = { TransferSignals(thermalStatus = 3) })
        assertTrue(trace.drop(1).all { it.first == 1 })
        assertEquals(4, TransferController(8).cap(TransferSignals(thermalStatus = 2)))
        assertEquals(1, TransferController(8).cap(TransferSignals(thermalStatus = 3)))
        assertEquals(8, TransferController(8).cap(TransferSignals(thermalStatus = 1)))
    }

    @Test
    fun recoversAfterTheSignalEnds() {
        val c = TransferController(kMax = 4, initialStreams = 1)
        val trace = simulate(c, 40, { k -> k * 10 * mb }, signals = { w -> TransferSignals(driving = w < 10) })
        assertTrue(trace.take(10).all { it.first == 1 })
        assertEquals(4, trace.last().first)
    }

    @Test
    fun reprobesUpwardEverySixtySeconds() {
        val c = TransferController(kMax = 4, initialStreams = 1, startRamp = false)
        // flat link at 10 MB/s: the periodic try of one more stream shows up after 20 windows and is taken back
        var sawTwo = false
        repeat(25) {
            val k = c.streams
            if (k == 2) sawTwo = true
            c.onWindow(10 * mb, 0, false)
        }
        assertTrue(sawTwo)
        assertEquals(1, c.streams)
    }

    @Test
    fun theServerLimitCapsTheStreams() {
        val c = TransferController(kMax = 8, initialStreams = 1)
        c.setKMax(2)
        val trace = simulate(c, 15, { k -> k * 10 * mb })
        assertTrue(trace.all { it.first <= 2 })
        assertEquals(2, trace.last().first)
    }

    @Test
    fun aKnownCeilingStopsTheClimb() {
        val c = TransferController(kMax = 8, initialStreams = 1)
        c.ceiling = 20 * mb
        val trace = simulate(c, 12, { k -> k * 10 * mb })
        assertTrue(trace.last().first <= 3)
    }

    @Test
    fun decaysTheBestSoAnOldCeilingDoesNotMakeTheLinkLookBad() {
        val c = TransferController(kMax = 4, initialStreams = 2, startRamp = false)
        c.onWindow(100 * mb, 0, false)
        repeat(60) { c.onWindow(20 * mb, 0, false) }
        assertTrue(c.best < 100 * mb)
    }
}
