package com.smsoft.carnavigationhelper.nav.search

import com.smsoft.carnavigationhelper.nav.RoutePoint
import org.junit.Assert.assertEquals
import org.junit.Test

class RankerTest {
    private fun row(
        id: Long, name: String, kind: String = "address", importance: Int = 0,
        lat: Double = 49.0, lon: Double = 12.0, city: String? = "Regensburg",
    ) = PlaceRow(id, name, kind, null, null, "93047", city, lat, lon, importance)

    private fun ids(rs: List<PlaceResult>) = rs.map { it.id }

    @Test fun importanceWins() {
        val r = Ranker.rank(listOf(row(1, "Hauptstrasse", importance = 1), row(2, "Hauptstrasse", importance = 50)), "haupt", null)
        assertEquals(listOf(2L, 1L), ids(r))
    }

    @Test fun exactWordBeatsPrefix() {
        val r = Ranker.rank(listOf(row(1, "Domplatzchen"), row(2, "Dom")), "dom", null)
        assertEquals(listOf(2L, 1L), ids(r))
    }

    @Test fun kindOrder() {
        val rows = listOf(row(1, "x", "poi"), row(2, "x", "place"), row(3, "x", "street"), row(4, "x", "address"))
        assertEquals(listOf(4L, 3L, 2L, 1L), ids(Ranker.rank(rows, "x", null)))
    }

    @Test fun closerIsBetter() {
        val near = RoutePoint(49.0, 12.0)
        val rows = listOf(row(1, "Bahnhof", lat = 50.0), row(2, "Bahnhof", lat = 49.01))
        assertEquals(listOf(2L, 1L), ids(Ranker.rank(rows, "bahnhof", near)))
    }

    @Test fun stableOnTies() {
        val rows = (1L..5L).map { row(it, "Same") }
        assertEquals(listOf(1L, 2L, 3L, 4L, 5L), ids(Ranker.rank(rows, "same", null)))
    }

    @Test fun limitsToTwenty() {
        val rows = (1L..50L).map { row(it, "Same", importance = it.toInt()) }
        val r = Ranker.rank(rows, "same", null)
        assertEquals(20, r.size)
        assertEquals(50L, r.first().id)
    }

    @Test fun subtitleHasStreetNumberAndCity() {
        val r = Ranker.toResult(PlaceRow(1, "Cafe Mitte", "poi", "Hauptstrasse", "5", "93047", "Regensburg", 1.0, 2.0, 0))
        assertEquals("Hauptstrasse 5, 93047 Regensburg", r.subtitle)
        val p = Ranker.toResult(row(2, "Dom"))
        assertEquals("93047 Regensburg", p.subtitle)
    }
}
