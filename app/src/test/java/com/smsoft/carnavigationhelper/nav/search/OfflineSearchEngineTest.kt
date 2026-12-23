package com.smsoft.carnavigationhelper.nav.search

import com.smsoft.carnavigationhelper.nav.RoutePoint
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** The search against a small fixture shaped like the real region files (street rows carry the district, POIs no city). */
class OfflineSearchEngineTest {
    private var nextId = 1L
    private fun row(name: String, kind: String, lat: Double, lon: Double, city: String = "", imp: Int = 10, hn: String? = null, street: String? = null) =
        PlaceRow(nextId++, name, kind, street, hn, "", city, lat, lon, imp)

    private val rows = listOf(
        row("Schwandorf", "place", 49.3304, 12.1077, imp = 60),
        row("München", "place", 48.1371, 11.5754, imp = 80),
        row("Dachelhofen", "place", 49.3100, 12.0776, imp = 40),
        row("Maienstraße", "street", 49.3100, 12.0776, city = "Dachelhofen", imp = 30),
        row("Maienstraße", "street", 48.0000, 11.0000, city = "Fernort", imp = 30),
        row("Maienstraße 5", "address", 48.0000, 11.0000, city = "Fernort", hn = "5", street = "Maienstraße"),
        row("BMW Welt", "poi", 48.1769, 11.5575, imp = 20),
        row("BMW Museum", "poi", 48.1773, 11.5594, imp = 20),
        row("Museumsinsel 1", "address", 48.130, 11.583, city = "München", hn = "1", street = "Museumsinsel"),
        row("Hauptstraße 5", "address", 49.33, 12.10, city = "Schwandorf", hn = "5", street = "Hauptstraße"),
    )

    /** Mimics the FTS table: all prefix terms must match some word of normalize(name city postcode). */
    private val source = object : RowSource {
        private fun inBox(r: PlaceRow, b: SearchArea.Box?) = b == null || (r.lat in b.minLat..b.maxLat && r.lon in b.minLon..b.maxLon)
        private fun fts(match: String, r: PlaceRow): Boolean {
            val words = QueryBuilder.tokens(r.name + " " + (r.city ?: "") + " " + r.postcode)
            return match.split(' ').all { t -> words.any { it.startsWith(t.removeSuffix("*")) } }
        }
        override fun strict(match: String, box: SearchArea.Box?) = rows.filter { fts(match, it) && inBox(it, box) }
        override fun places(match: String) = rows.filter { it.kind == "place" && fts(match, it) }
        override fun candidates(match: String, box: SearchArea.Box?) = rows.filter { fts(match, it) && inBox(it, box) }
    }

    private val engine = OfflineSearchEngine(source)
    private fun titles(q: String, near: RoutePoint? = null) = engine.search(q, near).map { it.title }

    @Test fun maienstrWithNumberAndTown() {
        val r = engine.search("maienstr 3 schwandorf", null)
        assertEquals("Maienstraße", r.first().title)
        assertEquals(49.31, r.first().point.lat, 0.01)
        assertFalse(r.any { it.point.lat < 49.0 })
    }

    @Test fun bmwMuseumWithoutUmlaut() {
        val r = titles("bmw museum munchen")
        assertTrue(r.toString(), "BMW Museum" in r)
        assertEquals("BMW Museum", r.first())
    }

    @Test fun partialTokens() {
        assertTrue("Maienstraße" in titles("maien schwand"))
        assertTrue("BMW Museum" in titles("bmw mus mün"))
        assertTrue("Maienstraße" in titles("schwandorf maienstr"))
        assertTrue("BMW Museum" in titles("museum münch"))
        assertEquals("Maienstraße 5", titles("maien 5").first())
    }

    @Test fun typos() {
        assertTrue("Maienstraße" in titles("maienstrase"))
        assertTrue("Maienstraße" in titles("maiestr"))
        assertTrue("Maienstraße" in titles("maienstr schwandorff"))
        assertTrue("Maienstraße" in titles("maienstr schwanndorf"))
        assertTrue("BMW Museum" in titles("bmv museum"))
        assertTrue("BMW Museum" in titles("bmw museum muenchen"))
    }

    @Test fun spacing() {
        assertTrue("BMW Museum" in titles("bmwmuseum"))
        assertTrue("BMW Museum" in titles("bmw-museum"))
    }

    @Test fun fuzzyIsMarkedAndExactIsNot() {
        val r = engine.search("bmv museum", null)
        assertTrue(r.first { it.title == "BMW Museum" }.fuzzy)
        assertFalse(engine.search("bmw museum", null).first().fuzzy)
    }

    @Test fun nearerBreaksTies() {
        assertEquals(48.0, engine.search("maienstr", RoutePoint(48.0, 11.0)).first().point.lat, 0.1)
        assertEquals(49.31, engine.search("maienstr", RoutePoint(49.3, 12.08)).first().point.lat, 0.1)
    }

    @Test fun farTownIsFoundAlthoughManyNearStreetsMatch() {
        val many = (1..8).map { row("Hamburger Strasse $it", "street", 49.0 + it * 0.001, 12.0, city = "Nahort") } +
            row("Hamburg", "place", 53.55, 10.0, imp = 90)
        val e = OfflineSearchEngine(object : RowSource {
            private fun inBox(r: PlaceRow, b: SearchArea.Box?) = b == null || (r.lat in b.minLat..b.maxLat && r.lon in b.minLon..b.maxLon)
            private fun fts(match: String, r: PlaceRow) = QueryBuilder.tokens(r.name).any { w -> match.split(' ').all { w.startsWith(it.removeSuffix("*")) } }
            override fun strict(match: String, box: SearchArea.Box?) = many.filter { fts(match, it) && inBox(it, box) }
            override fun places(match: String) = many.filter { it.kind == "place" && fts(match, it) }
            override fun candidates(match: String, box: SearchArea.Box?) = many.filter { fts(match, it) && inBox(it, box) }
        })
        assertEquals("Hamburg", e.search("hamburg", RoutePoint(49.0, 12.0)).first().title)
    }
}
