package com.smsoft.carnavigationhelper.nav.search

import com.smsoft.carnavigationhelper.nav.RoutePoint
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PhotonParserTest {
    private fun feature(lon: String, lat: String, props: String) =
        """{"type":"Feature","geometry":{"type":"Point","coordinates":[$lon,$lat]},"properties":{$props}}"""

    private fun collection(vararg features: String) =
        """{"type":"FeatureCollection","features":[${features.joinToString(",")}]}"""

    @Test fun addressWithHousenumber() {
        val json = collection(
            feature(
                "12.1", "49.3",
                """"name":"Hauptstrasse 5","street":"Hauptstrasse","housenumber":"5","postcode":"93047","city":"Regensburg","osm_key":"place","osm_value":"house"""",
            )
        )
        val r = PhotonParser.parse(json)!!.single()
        assertEquals("address", r.kind)
        assertEquals(RoutePoint(49.3, 12.1), r.point)
        assertEquals("Hauptstrasse 5", r.title)
        assertEquals("93047 Regensburg", r.subtitle)
        assertTrue(r.online)
    }

    @Test fun addressWithoutNameUsesStreetAndNumber() {
        val json = collection(feature("12.1", "49.3", """"street":"Ring","housenumber":"7","city":"Bonn""""))
        val r = PhotonParser.parse(json)!!.single()
        assertEquals("Ring 7", r.title)
        assertEquals("Bonn", r.subtitle)
    }

    @Test fun cityFeature() {
        val json = collection(feature("11.5", "48.1", """"name":"Muenchen","osm_key":"place","osm_value":"city","state":"Bayern""""))
        val r = PhotonParser.parse(json)!!.single()
        assertEquals("place", r.kind)
        assertEquals("Muenchen", r.title)
        assertEquals("", r.subtitle)
    }

    @Test fun poiWithoutStreetFallsBackToDistrict() {
        val json = collection(
            feature("8.0", "50.0", """"name":"Cafe Central","osm_key":"amenity","osm_value":"cafe","district":"Altstadt","postcode":"12345""""),
        )
        val r = PhotonParser.parse(json)!!.single()
        assertEquals("poi", r.kind)
        assertEquals("12345 Altstadt", r.subtitle)
    }

    @Test fun emptyFeatures() {
        assertEquals(emptyList<PlaceResult>(), PhotonParser.parse(collection()))
    }

    @Test fun malformedJson() {
        assertNull(PhotonParser.parse("{not json"))
        assertNull(PhotonParser.parse("""{"foo":1}"""))
        assertNull(PhotonParser.parse("[]"))
    }

    @Test fun missingCoordinatesAreSkipped() {
        val noGeometry = """{"type":"Feature","properties":{"name":"A"}}"""
        val short = """{"type":"Feature","geometry":{"coordinates":[12.0]},"properties":{"name":"B"}}"""
        val ok = feature("1.0", "2.0", """"name":"C"""")
        val r = PhotonParser.parse(collection(noGeometry, short, ok))!!
        assertEquals(listOf("C"), r.map { it.title })
    }

    @Test fun requestUrl() {
        val url = PhotonParser.requestUrl("https://photon.komoot.io/", "Haupt str 5", "de", RoutePoint(49.5, 12.25))
        assertEquals("https://photon.komoot.io/api/?q=Haupt+str+5&limit=10&lang=de&lat=49.50&lon=12.25", url)
        // A precise fix is rounded to about 1 km before it is sent
        val precise = PhotonParser.requestUrl("https://p.example", "x", "en", RoutePoint(48.137154, -11.576124))
        assertEquals("https://p.example/api/?q=x&limit=10&lang=en&lat=48.14&lon=-11.58", precise)
        assertEquals("0.00", PhotonParser.coarse(-0.004))
        val noPos = PhotonParser.requestUrl("http://h:2322", "xü", "fr", null)
        assertEquals("http://h:2322/api/?q=x%C3%BC&limit=10&lang=en", noPos)
    }

    @Test fun urlNormalize() {
        assertEquals("https://a.b", OnlineSearchUrl.normalize(" https://a.b/ "))
        assertNull(OnlineSearchUrl.normalize("ftp://a.b"))
        assertNotNull(OnlineSearchUrl.normalize(""))
    }
}

class CompositePlaceSearchTest {
    private fun place(t: String) = PlaceResult(1, t, "", "address", RoutePoint(1.0, 2.0))

    private class FakeOffline(val data: Boolean, val found: List<PlaceResult>) : PlaceSearch {
        var calls = 0
        override suspend fun hasData() = data
        override suspend fun search(query: String, near: RoutePoint?): List<PlaceResult> {
            calls++
            return found
        }
    }

    private class FakeOnline(val outcome: OnlineOutcome) : OnlineSearch {
        var calls = 0
        override suspend fun search(query: String, near: RoutePoint?): OnlineOutcome {
            calls++
            return outcome
        }
    }

    @Test fun settingOffNeverCallsOnline() = runBlocking {
        val on = FakeOnline(OnlineOutcome(listOf(place("x"))))
        val c = CompositePlaceSearch(FakeOffline(false, emptyList()), on) { false }
        assertFalse(c.hasData())
        assertEquals(emptyList<PlaceResult>(), c.searchWithStatus("hauptstrasse", null).results)
        assertEquals(0, on.calls)
    }

    @Test fun offlineHitsSkipOnline() = runBlocking {
        val on = FakeOnline(OnlineOutcome(listOf(place("x"))))
        val five = (1..5).map { PlaceResult(it.toLong(), "Hauptstrasse $it", "", "address", RoutePoint(1.0, 2.0)) }
        val c = CompositePlaceSearch(FakeOffline(true, five), on) { true }
        val out = c.searchWithStatus("hauptstrasse", null)
        assertEquals(five.map { it.title }, out.results.map { it.title })
        assertFalse(out.results.any { it.online })
        assertEquals(0, on.calls)
    }

    @Test fun noInternetSkipsOnlineAndKeepsOfflineWithoutError() = runBlocking {
        val on = FakeOnline(OnlineOutcome(listOf(place("on"))))
        val c = CompositePlaceSearch(FakeOffline(true, listOf(place("off"))), on, isConnected = { false }) { true }
        val out = c.searchWithStatus("hauptstrasse", null)
        assertEquals(listOf("off"), out.results.map { it.title })
        assertFalse(out.onlineError)
        assertEquals(0, on.calls)
    }

    @Test fun slowOnlineIsCutAndOfflineResultsRemain() = runBlocking {
        val slow = object : OnlineSearch {
            override suspend fun search(query: String, near: RoutePoint?): OnlineOutcome {
                kotlinx.coroutines.delay(60_000)
                return OnlineOutcome(emptyList())
            }
        }
        val c = CompositePlaceSearch(FakeOffline(true, listOf(place("off"))), slow) { true }
        val t0 = System.currentTimeMillis()
        val out = c.searchWithStatus("hauptstrasse", null)
        assertTrue(System.currentTimeMillis() - t0 < 10_000)
        assertEquals(listOf("off"), out.results.map { it.title })
        assertFalse(out.onlineError)
    }

    @Test fun noDataCallsOnlineAndMarksResults() = runBlocking {
        val on = FakeOnline(OnlineOutcome(listOf(place("on"))))
        val c = CompositePlaceSearch(FakeOffline(false, emptyList()), on) { true }
        assertTrue(c.hasData())
        val out = c.searchWithStatus("hauptstrasse", null)
        assertEquals(1, on.calls)
        assertTrue(out.results.single().online)
        assertFalse(out.onlineError)
    }

    @Test fun offlineEmptyCallsOnline() = runBlocking {
        val on = FakeOnline(OnlineOutcome(listOf(place("on"))))
        val off = FakeOffline(true, emptyList())
        val c = CompositePlaceSearch(off, on) { true }
        assertEquals(1, c.searchWithStatus("hauptstrasse", null).results.size)
        assertEquals(1, off.calls)
        assertEquals(1, on.calls)
    }

    @Test fun shortQueryDoesNotCallOnline() = runBlocking {
        val on = FakeOnline(OnlineOutcome(listOf(place("on"))))
        val c = CompositePlaceSearch(FakeOffline(false, emptyList()), on) { true }
        assertTrue(c.searchWithStatus(" ab ", null).results.isEmpty())
        assertEquals(0, on.calls)
    }

    @Test fun onlineFailureGivesEmptyAndErrorFlag() = runBlocking {
        val on = FakeOnline(OnlineOutcome(emptyList(), error = true))
        val c = CompositePlaceSearch(FakeOffline(false, emptyList()), on) { true }
        val out = c.searchWithStatus("hauptstrasse", null)
        assertTrue(out.results.isEmpty())
        assertTrue(out.onlineError)
    }

    @Test fun streetPrefixHitsOnlyAreWeakForTownQuery() = runBlocking {
        val streets = (1..6).map { PlaceResult(it.toLong(), "Hamburger Strasse $it", "", "address", RoutePoint(1.0, 2.0)) }
        val hamburg = PlaceResult(99, "Hamburg", "", "place", RoutePoint(53.55, 10.0), online = true)
        val on = FakeOnline(OnlineOutcome(listOf(hamburg)))
        val c = CompositePlaceSearch(FakeOffline(true, streets), on) { true }
        val out = c.searchWithStatus("Hamburg", null)
        assertEquals(1, on.calls)
        assertEquals("Hamburg", out.results.first().title)
        assertEquals(7, out.results.size)
    }

    @Test fun weakOfflineWithOnlineSettingOffStaysOffline() = runBlocking {
        val streets = (1..6).map { PlaceResult(it.toLong(), "Hamburger Strasse $it", "", "address", RoutePoint(1.0, 2.0)) }
        val on = FakeOnline(OnlineOutcome(listOf(place("x"))))
        val c = CompositePlaceSearch(FakeOffline(true, streets), on) { false }
        assertEquals(6, c.searchWithStatus("hamburg", null).results.size)
        assertEquals(0, on.calls)
    }

    @Test fun needsOnlineDecision() {
        fun r(t: String, k: String = "address") = PlaceResult(1, t, "", k, RoutePoint(1.0, 2.0))
        val streets = (1..6).map { r("Hamburger Strasse $it") }
        assertTrue(CompositePlaceSearch.needsOnline(streets, "hamburg"))
        assertTrue(CompositePlaceSearch.needsOnline(streets.take(2), "hamburger strasse 1"))
        assertFalse(CompositePlaceSearch.needsOnline(streets, "hamburger strasse 1"))
        assertFalse(CompositePlaceSearch.needsOnline(streets + r("Hamburg", "place"), "hamburg"))
        assertFalse(CompositePlaceSearch.needsOnline((1..6).map { r("Hauptstrasse $it") }, "hauptstrasse"))
    }

    @Test fun exactTownIsLiftedAboveOfflineStreets() {
        fun r(t: String, k: String) = PlaceResult(1, t, "", k, RoutePoint(1.0, 2.0))
        val merged = listOf(r("Hamburger Weg", "street"), r("Hamburg", "place"), r("Hamburg Hafen", "poi"))
        assertEquals(listOf("Hamburg", "Hamburger Weg", "Hamburg Hafen"), CompositePlaceSearch.liftExactNames(merged, "hamburg").map { it.title })
    }
}

class PoiCategoryTest {
    @Test fun pureCategoryWords() {
        assertEquals("amenity:fuel", PoiCategory.parse("Tankstelle")!!.tag)
        assertEquals("", PoiCategory.parse("Tankstelle")!!.rest)
        assertEquals("amenity:charging_station", PoiCategory.parse("charging station")!!.tag)
        assertEquals("amenity:charging_station", PoiCategory.parse("Ladestation")!!.tag)
    }

    @Test fun categoryWithName() {
        val m = PoiCategory.parse("aral tankstelle")!!
        assertEquals("amenity:fuel", m.tag)
        assertEquals("aral", m.rest)
    }

    @Test fun ordinaryQueriesAreNoCategory() {
        assertNull(PoiCategory.parse("Hamburg"))
        assertNull(PoiCategory.parse("hauptstrasse 5 tankstelle"))
        assertNull(PoiCategory.parse(""))
    }

    @Test fun photonUrlGetsOsmTagOnlyWhenGiven() {
        val url = PhotonParser.requestUrl("https://p.example", "fuel", "en", null, "amenity:fuel")
        assertEquals("https://p.example/api/?q=fuel&osm_tag=amenity%3Afuel&limit=10&lang=en", url)
        assertFalse(PhotonParser.requestUrl("https://p.example", "x", "en", null).contains("osm_tag"))
    }
}
