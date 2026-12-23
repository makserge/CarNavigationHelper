package com.smsoft.carnavigationhelper.nav

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder

class SpeedHintsTest {
    // A straight route going east along lat 48.0 for about 1.5 km
    private val shape = (0..15).map { RoutePoint(48.0, 11.0 + it * 0.001) }
    private val route = Route(shape, emptyList(), 1100.0, 100.0)
    private val total = RouteProgressShape(shape).totalMeters

    private fun way(kmh: Int, lat: Double, lon0: Double, lon1: Double) =
        SpeedHint(kmh, listOf(RoutePoint(lat, lon0), RoutePoint(lat, lon1)))

    private class Fixed(val hints: List<SpeedHint>) : SpeedHintSource {
        override suspend fun near(minLat: Double, minLon: Double, maxLat: Double, maxLon: Double) = hints
    }

    @Test
    fun distanceToPolylineIsInMeters() {
        val d = SpeedHints.distanceTo(RoutePoint(48.0001, 11.0005), listOf(RoutePoint(48.0, 11.0), RoutePoint(48.0, 11.001)))
        assertEquals(11.1, d, 0.5)
        assertTrue(SpeedHints.distanceTo(RoutePoint(0.0, 0.0), emptyList()).isInfinite())
    }

    @Test
    fun nearestIgnoresFarWays() {
        val near = way(30, 48.00005, 11.0, 11.002)
        val far = way(20, 48.01, 11.0, 11.002)
        assertEquals(30, SpeedHints.nearest(RoutePoint(48.0, 11.001), listOf(far, near)))
        assertNull(SpeedHints.nearest(RoutePoint(48.0, 11.001), listOf(far)))
    }

    @Test
    fun hintsFillOnlyTheGaps() = runBlocking {
        val half = total / 2
        val segments = listOf(
            SpeedLimitSegment(0.0, half, 70),
            SpeedLimitSegment(half, total, null),
        )
        val hints = Fixed(listOf(way(30, 48.0, 10.99, 11.02)))
        val out = SpeedHints.fill(segments, route, hints)
        assertEquals(70, out[0].limitKmh)
        assertEquals(false, out[0].inferred)
        assertEquals(30, out[1].limitKmh)
        assertEquals(true, out[1].inferred)
    }

    @Test
    fun hintOverridesAnInferredFiftyButNotAMeantNoLimit() = runBlocking {
        val half = total / 2
        val segments = listOf(
            SpeedLimitSegment(0.0, half, 50, inferred = true),
            SpeedLimitSegment(half, total, null, unlimited = true),
        )
        val out = SpeedHints.fill(segments, route, Fixed(listOf(way(20, 48.0, 10.99, 11.02))))
        assertEquals(20, out[0].limitKmh)
        assertNull(out[1].limitKmh)
        assertTrue(out[1].unlimited)
    }

    @Test
    fun aVillageInsideALongGapGetsItsOwnLimit() = runBlocking {
        val segments = listOf(SpeedLimitSegment(0.0, total, null))
        // a hint way over the middle third of the route only (about 500 m)
        val mid = way(50, 48.0, 11.005, 11.010)
        val out = SpeedHints.fill(segments, route, Fixed(listOf(mid)))
        assertEquals(3, out.size)
        assertNull(out[0].limitKmh)
        assertEquals(50, out[1].limitKmh)
        assertEquals(true, out[1].inferred)
        assertNull(out[2].limitKmh)
        assertEquals(0.0, out.first().startMeters, 0.0)
        assertEquals(total, out.last().endMeters, 0.0)
        for (i in 0 until out.size - 1) assertEquals(out[i].endMeters, out[i + 1].startMeters, 1e-9)
        assertTrue(out[1].startMeters in 300.0..420.0 && out[1].endMeters in 650.0..780.0)
    }

    @Test
    fun noHintsLeaveTheSegmentsAlone() = runBlocking {
        val segments = listOf(SpeedLimitSegment(0.0, total, null))
        assertEquals(segments, SpeedHints.fill(segments, route, NoSpeedHints))
    }

    @Test
    fun decodeReadsMicroDegreePairs() {
        val b = ByteBuffer.allocate(16).order(ByteOrder.LITTLE_ENDIAN)
        b.putInt(48_000_000).putInt(11_500_000).putInt(48_000_100).putInt(11_500_200)
        val pts = SqliteSpeedHints.decode(b.array())
        assertEquals(2, pts.size)
        assertEquals(48.0, pts[0].lat, 1e-9)
        assertEquals(11.5002, pts[1].lon, 1e-9)
    }
}
