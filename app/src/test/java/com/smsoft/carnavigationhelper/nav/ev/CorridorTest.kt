package com.smsoft.carnavigationhelper.nav.ev

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CorridorTest {
    private val config = EvConfig()
    private val corridor = Corridor(config)
    private val route = EvFixtures.route(100)
    private val index = RouteIndex(route.shape)

    private fun extract(chargers: List<Charger>, accept: (Charger) -> Boolean = { true }) =
        corridor.extract(index, InMemoryChargerSource(chargers), accept)

    @Test
    fun projection_gives_along_and_lateral_distance() {
        val p = index.project(EvFixtures.pointAt(42.5, lateralM = 1500.0))
        assertEquals(42_500.0, p.alongM, 5.0)
        assertEquals(1500.0, p.lateralM, 15.0)
    }

    @Test
    fun projection_clamps_before_the_start_and_after_the_end() {
        val before = index.project(EvFixtures.pointAt(-5.0))
        assertEquals(0.0, before.alongM, 1.0)
        assertEquals(5000.0, before.lateralM, 20.0)
        val after = index.project(EvFixtures.pointAt(105.0))
        assertEquals(index.totalM, after.alongM, 1.0)
    }

    @Test
    fun dense_bins_use_5km_and_sparse_bins_8km() {
        val chargers = listOf(
            EvFixtures.charger("a", 5.0), EvFixtures.charger("b", 15.0), EvFixtures.charger("c", 25.0),
            EvFixtures.charger("far-in-dense-bin", 30.0, lateralM = 6000.0),
            EvFixtures.charger("sparse-ok", 70.0, lateralM = 7000.0),
            EvFixtures.charger("sparse-too-far", 90.0, lateralM = 9000.0),
            EvFixtures.charger("way-off", 80.0, lateralM = 40_000.0),
        )
        val ids = extract(chargers).map { it.charger.id }
        assertEquals(listOf("a", "b", "c", "sparse-ok"), ids)
    }

    @Test
    fun result_is_sorted_by_position_along_the_route() {
        val chargers = listOf(
            EvFixtures.charger("z", 80.0), EvFixtures.charger("m", 40.0), EvFixtures.charger("a", 10.0),
        )
        val along = extract(chargers).map { it.alongM }
        assertEquals(along.sorted(), along)
        assertEquals(listOf("a", "m", "z"), extract(chargers).map { it.charger.id })
    }

    @Test
    fun acceptance_filter_and_duplicates_are_applied() {
        val chargers = listOf(
            EvFixtures.charger("keep", 10.0),
            EvFixtures.charger("drop", 20.0, operator = "X"),
            EvFixtures.charger("keep", 10.0),
        )
        val ids = extract(chargers) { it.operator != "X" }.map { it.charger.id }
        assertEquals(listOf("keep"), ids)
    }

    @Test
    fun detour_model() {
        val onWay = extract(listOf(EvFixtures.charger("m", 10.0, onMotorway = true))).single()
        assertEquals(1000.0, onWay.detourDistanceM, 1e-9)
        assertEquals(240.0, onWay.detourSeconds, 1e-9)
        val off = extract(listOf(EvFixtures.charger("o", 30.0, onMotorway = false, lateralM = 3000.0))).single()
        assertEquals(2 * 1.4 * off.lateralM, off.detourDistanceM, 1e-6)
        assertEquals(off.detourDistanceM / (50.0 / 3.6), off.detourSeconds, 1e-6)
        assertEquals(8400.0, off.detourDistanceM, 100.0)
    }

    @Test
    fun thinning_merges_close_sites_and_keeps_the_better_one() {
        val list = extract(
            listOf(
                EvFixtures.charger("weak", 10.0, kw = 50.0),
                EvFixtures.charger("strong", 10.1, kw = 150.0),
                EvFixtures.charger("other", 12.0, kw = 100.0),
            ),
        )
        val thin = corridor.thin(list).map { it.charger.id }
        assertEquals(listOf("strong", "other"), thin)
    }

    @Test
    fun thinning_keeps_the_best_three_per_10km_bin() {
        val chargers = (0 until 6).map { EvFixtures.charger("c$it", 11.0 + it * 1.2, kw = 50.0 + it * 20.0) }
        val thin = corridor.thin(extract(chargers)).map { it.charger.id }
        assertEquals(3, thin.size)
        assertTrue("c5" in thin && "c4" in thin && "c3" in thin)
        assertFalse("c0" in thin)
    }

    @Test
    fun route_without_shape_has_no_corridor() {
        val none = corridor.extract(RouteIndex(emptyList()), InMemoryChargerSource(emptyList()))
        assertTrue(none.isEmpty())
    }

    @Test
    fun in_memory_source_filters_by_box() {
        val src = InMemoryChargerSource(listOf(EvFixtures.charger("in", 10.0), EvFixtures.charger("out", 90.0)))
        val box = BoundingBox(47.9, 11.9, 48.2, 12.1)
        assertEquals(listOf("in"), src.chargersIn(box).map { it.id })
    }
}
