package com.smsoft.carnavigationhelper.nav.ev

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

/** Charger source that counts the database lookups (the "charger requests" of a plan). */
class CountingChargerSource(private val inner: ChargerSource) : ChargerSource {
    var lookups = 0
    override val id: String get() = inner.id
    override val displayName: String get() = inner.displayName
    override fun chargersIn(box: BoundingBox): List<Charger> {
        lookups++
        return inner.chargersIn(box)
    }
}

/**
 * The cost of a plan (E2): the planner makes no routing call of its own, the route is fetched once; the lookups in the charger
 * database are bounded and shared by the three plan types of one trip; the faster pieces give the same numbers as the plain ones.
 */
class EvPlanSpeedTest {
    private fun options(km: Int, mode: PlanMode, prefs: OperatorPreferences = OperatorPreferences.NONE) = PlanOptions(
        startSocFrac = 0.8, vehicle = VehicleProfile.id3Pro77(), mode = mode, tempC = 20.0,
        prefs = prefs, elevationM = EvFixtures.flatElevation(km),
    )

    private fun denseChargers(km: Int, perKm: Int, seed: Int = 1): List<Charger> {
        val rnd = Random(seed)
        return (0 until km * perKm).map {
            val at = it.toDouble() / perKm
            EvFixtures.charger("c$it", at, kw = if (it % 5 == 0) 150.0 else 50.0 + rnd.nextInt(100), lateralM = rnd.nextDouble(0.0, 4000.0), onMotorway = false)
        }
    }

    @Test
    fun threePlanTypesOfOneTripLookUpTheChargersOnce() {
        val route = EvFixtures.route(600)
        val src = CountingChargerSource(InMemoryChargerSource(denseChargers(600, 2)))
        val planner = Planner()
        val results = PlanMode.ordered.map { planner.plan(route, src, options(600, it)) }
        assertTrue(results.all { it.ok })
        assertEquals("one corridor lookup serves cheapest, fastest and fewest stops", 1, src.lookups)
        // Going back and forth costs nothing more, and gives the very same plan
        val again = planner.plan(route, src, options(600, PlanMode.CHEAPEST))
        assertEquals(1, src.lookups)
        assertEquals(results[0], again)
    }

    @Test
    fun theCachedModesGiveTheSamePlanAsAFreshPlanner() {
        val route = EvFixtures.route(450)
        val chargers = denseChargers(450, 1, seed = 7)
        val shared = Planner()
        val src = InMemoryChargerSource(chargers)
        for (mode in PlanMode.ordered) {
            val viaCache = shared.plan(route, src, options(450, mode))
            val fresh = Planner().plan(route, InMemoryChargerSource(chargers), options(450, mode))
            assertEquals(mode.name, fresh.stops.map { it.charger.id }, viaCache.stops.map { it.charger.id })
            assertEquals(mode.name, fresh.totals.totalMinutes, viaCache.totals.totalMinutes, 1e-6)
            assertEquals(mode.name, fresh.totals.cost, viaCache.totals.cost, 1e-6)
        }
    }

    @Test
    fun otherInputsOrAnotherRouteDoNotUseTheCache() {
        val route = EvFixtures.route(500)
        val src = CountingChargerSource(InMemoryChargerSource(denseChargers(500, 1)))
        val planner = Planner()
        planner.plan(route, src, options(500, PlanMode.FASTEST))
        assertEquals(1, src.lookups)
        planner.plan(route, src, options(500, PlanMode.FASTEST).copy(startSocFrac = 0.6))
        assertEquals("a new SOC is a new plan", 2, src.lookups)
        planner.plan(EvFixtures.route(500), src, options(500, PlanMode.FASTEST))
        assertEquals("a new route is a new plan", 3, src.lookups)
    }

    @Test
    fun theLookupsOfOnePlanAreBoundedEvenWhenTheFallbacksRun() {
        // Chargers only far apart: the normal attempt fails, the fallbacks run; each distinct corridor is looked up once
        val route = EvFixtures.route(700)
        val src = CountingChargerSource(InMemoryChargerSource(listOf(EvFixtures.charger("only", 100.0))))
        val planner = Planner()
        for (mode in PlanMode.ordered) assertEquals(PlanStatus.NO_CHARGER_REACHABLE, planner.plan(route, src, options(700, mode)).status)
        // normal corridor, wide fallback corridor, failure report: three lookups at most for all three plan types
        assertTrue("lookups ${src.lookups}", src.lookups <= 3)
    }

    @Test
    fun aLongTripWithManyChargersPlansInReasonableTime() {
        val route = EvFixtures.route(800)
        val src = CountingChargerSource(InMemoryChargerSource(denseChargers(800, 3)))
        val planner = Planner()
        val t0 = System.nanoTime()
        for (mode in PlanMode.ordered) assertTrue(planner.plan(route, src, options(800, mode)).ok)
        val ms = (System.nanoTime() - t0) / 1_000_000
        println("EV plan 800 km, 2400 chargers, three plan types: $ms ms, ${src.lookups} lookups")
        assertEquals(1, src.lookups)
        assertTrue("took $ms ms", ms < 60_000)
    }

    @Test
    fun theChargeProfileGivesTheNumbersOfTheStepwiseIntegration() {
        val model = ChargeModel(EvConfig())
        val v = VehicleProfile.id3Pro77()
        val rnd = Random(3)
        repeat(300) {
            val dc = rnd.nextBoolean()
            val kw = if (dc) 50.0 + rnd.nextInt(250) else 11.0
            val from = rnd.nextDouble(0.05, 0.7)
            val max = minOf(1.0, from + rnd.nextDouble(0.05, 0.5))
            val bat = rnd.nextDouble(-5.0, 35.0)
            val prof = model.profile(v, dc, kw, from, max, bat)
            val to = from + rnd.nextDouble(0.0, 1.0) * (max - from)
            val a = model.charge(v, dc, kw, from, to, bat)
            val b = prof.at(to)
            assertEquals("minutes dc=$dc kw=$kw $from->$to", a.minutes, b.minutes, 1e-6)
            assertEquals(a.gridKwh, b.gridKwh, 1e-9)
            assertEquals(a.batteryKwh, b.batteryKwh, 1e-9)
        }
        // targets on the 1 percent grid, the ones the planner asks for
        val prof = model.profile(v, true, 150.0, 0.2, 0.8, 25.0)
        for (t in listOf(0.5, 0.6, 0.7, 0.8)) assertEquals(model.charge(v, true, 150.0, 0.2, t, 25.0).minutes, prof.at(t).minutes, 1e-6)
        assertEquals(0.0, prof.at(0.2).minutes, 0.0)
    }

    @Test
    fun theBoxRejectionProjectsLikeThePlainProjection() {
        val route = EvFixtures.route(120)
        val index = RouteIndex(route.shape)
        val rnd = Random(11)
        repeat(500) {
            val p = EvFixtures.pointAt(rnd.nextDouble(-5.0, 125.0), rnd.nextDouble(-20_000.0, 20_000.0))
            val plain = index.project(p)
            val fast = index.projectWithin(p, 8_000.0)
            if (plain.lateralM <= 8_000.0) {
                assertNotNull(fast)
                assertEquals(plain.alongM, fast!!.alongM, 1e-6)
                assertEquals(plain.lateralM, fast.lateralM, 1e-6)
            } else {
                assertNull(fast)
            }
        }
    }

    @Test
    fun theCancelHookStopsTheBlockingWork() {
        val route = EvFixtures.route(600)
        val src = InMemoryChargerSource(denseChargers(600, 2))
        var calls = 0
        val hooks = PlanHooks(cancel = { if (++calls > 3) throw kotlinx.coroutines.CancellationException("stop") })
        var cancelled = false
        try {
            Planner().plan(route, src, options(600, PlanMode.CHEAPEST).copy(hooks = hooks))
        } catch (e: kotlinx.coroutines.CancellationException) {
            cancelled = true
        }
        assertTrue(cancelled)
        assertTrue("stopped early, ${calls} checks", calls <= 10)
    }

    @Test
    fun stagesAreReportedInOrder() {
        val route = EvFixtures.route(500)
        val stages = ArrayList<EvStage>()
        Planner().plan(route, InMemoryChargerSource(denseChargers(500, 1)), options(500, PlanMode.FASTEST).copy(hooks = PlanHooks(stage = { stages += it })))
        assertEquals(listOf(EvStage.CHARGERS, EvStage.STOPS), stages)
    }
}

/** E3: operator names, the preferred and subscribed networks in the cheapest plan. */
class EvOperatorChoiceTest {
    private fun prefs(
        vararg settings: Pair<String, OperatorSetting>,
        cards: Set<String> = emptySet(),
        restrict: Boolean = false,
        default: DefaultTariff? = null,
    ) = OperatorPreferences(settings.toMap(), cards, default, restrict)

    private fun plan(km: Int, chargers: List<Charger>, prefs: OperatorPreferences, mode: PlanMode): PlanResult = Planner().plan(
        EvFixtures.route(km), InMemoryChargerSource(chargers),
        PlanOptions(startSocFrac = 0.8, vehicle = VehicleProfile.id3Pro77(), mode = mode, tempC = 20.0, prefs = prefs, elevationM = EvFixtures.flatElevation(km)),
    )

    @Test
    fun spellingsOfOneBrandMatch() {
        val p = prefs("EnBW" to OperatorSetting(OperatorMode.PREFER), "Mer" to OperatorSetting(OperatorMode.AVOID))
        for (name in listOf("EnBW", "EnBW mobility+", "EnBW mobility+ AG und Co. KG", "enbw", "ENBW Energie Baden-Württemberg AG")) {
            assertEquals(name, OperatorMode.PREFER, p.effectiveMode(name))
        }
        for (name in listOf("MER", "Mer Germany GmbH", "mer")) assertEquals(name, OperatorMode.AVOID, p.effectiveMode(name))
        assertEquals(OperatorMode.NEUTRAL, p.effectiveMode("Enbwtech"))
        assertEquals(OperatorMode.NEUTRAL, p.effectiveMode("Merkur Ladepark"))
        assertEquals(OperatorMode.NEUTRAL, p.effectiveMode("Ionity"))
        // the other direction: the setting is the long name, the charger the short one
        val q = prefs("EnBW mobility+" to OperatorSetting(OperatorMode.PREFER))
        assertEquals(OperatorMode.PREFER, q.effectiveMode("EnBW"))
        // the tariff follows the same match
        val t = prefs("EnBW" to OperatorSetting(tariff = Tariff(dcPerKwh = 0.49)))
        assertEquals(0.49, t.tariffFor("EnBW mobility+")!!.dcPerKwh!!, 1e-9)
    }

    @Test
    fun aGenericOneWordNameMatchesOnlyExactly() {
        val p = prefs("Stadtwerke" to OperatorSetting(OperatorMode.PREFER))
        assertEquals(OperatorMode.PREFER, p.effectiveMode("Stadtwerke"))
        assertEquals(OperatorMode.NEUTRAL, p.effectiveMode("Stadtwerke Augsburg"))
        val q = prefs("Stadtwerke Augsburg" to OperatorSetting(OperatorMode.PREFER))
        assertEquals(OperatorMode.PREFER, q.effectiveMode("Stadtwerke Augsburg Energie GmbH"))
        assertEquals(OperatorMode.NEUTRAL, q.effectiveMode("Stadtwerke Ulm"))
    }

    @Test
    fun aCardNamedLikeTheBrandMakesTheNetworkSubscribedAndUsable() {
        val p = prefs(cards = setOf("EnBW mobility+"), restrict = true)
        assertTrue(p.isSubscribed("EnBW"))
        assertTrue(p.isUsable("EnBW mobility+ AG"))
        assertEquals(OperatorMode.PREFER, p.planningMode("EnBW"))
        assertEquals(OperatorMode.EXCLUDE, p.effectiveMode("Mer"))
        // a card of the network does not turn the list of the others on
        assertEquals(OperatorMode.NEUTRAL, prefs(cards = setOf("Ionity")).planningMode("Mer"))
    }

    @Test
    fun aPreferredNetworkIsUsableWhenRestrictedEvenWithoutCardOrTariff() {
        val p = prefs("EnBW" to OperatorSetting(OperatorMode.PREFER), restrict = true)
        assertEquals(OperatorMode.PREFER, p.effectiveMode("EnBW mobility+"))
        assertEquals(OperatorMode.EXCLUDE, p.effectiveMode("Mer"))
        // but not when it needs a card that is not owned
        val q = prefs("EnBW" to OperatorSetting(OperatorMode.PREFER, requiredCards = setOf("EnBW card")), restrict = true)
        assertEquals(OperatorMode.EXCLUDE, q.effectiveMode("EnBW"))
    }

    // Two operators on one rest area, Mer a little cheaper per kWh and the faster site
    private val sameSite = listOf(
        EvFixtures.charger("mer", 200.0, kw = 300.0, operator = "Mer"),
        EvFixtures.charger("enbw", 200.1, kw = 150.0, operator = "EnBW mobility+"),
    )
    private val merCheaper = "Mer" to OperatorSetting(tariff = Tariff(dcPerKwh = 0.55))

    @Test
    fun cheapestPicksTheEnbwSiteWhenEnbwIsPreferredAtComparableCost() {
        val p = prefs("EnBW" to OperatorSetting(OperatorMode.PREFER), merCheaper, default = DefaultTariff(dcPerKwh = 0.59))
        val r = plan(400, sameSite, p, PlanMode.CHEAPEST)
        assertTrue(r.ok)
        assertEquals(listOf("EnBW mobility+"), r.stops.map { it.charger.operator })
        assertEquals(OperatorMode.PREFER, r.stops[0].operatorMode)
    }

    @Test
    fun cheapestPicksTheEnbwSiteWhenOnlyAnEnbwCardIsOwned() {
        val p = prefs(merCheaper, cards = setOf("EnBW"), default = DefaultTariff(dcPerKwh = 0.59))
        val r = plan(400, sameSite, p, PlanMode.CHEAPEST)
        assertEquals(listOf("EnBW mobility+"), r.stops.map { it.charger.operator })
    }

    @Test
    fun withoutAPreferenceTheCheaperOperatorWins() {
        val p = prefs(merCheaper, default = DefaultTariff(dcPerKwh = 0.59))
        val r = plan(400, sameSite, p, PlanMode.CHEAPEST)
        assertEquals(listOf("Mer"), r.stops.map { it.charger.operator })
    }

    @Test
    fun aPreferredOperatorMuchMoreExpensiveStillLoses() {
        val p = prefs("EnBW" to OperatorSetting(OperatorMode.PREFER, tariff = Tariff(dcPerKwh = 0.90)), merCheaper)
        val r = plan(400, sameSite, p, PlanMode.CHEAPEST)
        assertEquals(listOf("Mer"), r.stops.map { it.charger.operator })
    }

    @Test
    fun theSiteOfAPreferredOperatorIsNotThinnedAwayByAStrongerNeighbour() {
        val config = EvConfig()
        val corridor = Corridor(config)
        val route = EvFixtures.route(300)
        val index = RouteIndex(route.shape)
        val cands = corridor.extract(index, InMemoryChargerSource(sameSite), { true })
        assertEquals(2, cands.size)
        val kept = corridor.thin(cands)
        assertEquals("two operators on one site are two choices", 2, kept.size)
        // a crowded bin keeps the preferred one first
        val crowd = (0 until 6).map { EvFixtures.charger("m$it", 100.0 + it, kw = 150.0, operator = "Mer") } +
            EvFixtures.charger("e", 105.5, kw = 150.0, operator = "EnBW")
        val cc = corridor.extract(index, InMemoryChargerSource(crowd), { true })
        val withBonus = corridor.thin(cc) { if (it.operator == "EnBW") 150_000.0 else 0.0 }
        assertTrue(withBonus.any { it.charger.id == "e" })
        assertTrue(corridor.thin(cc).none { it.charger.id == "e" })
    }

    @Test
    fun theOperatorIsPartOfTheResult() {
        val p = prefs("EnBW" to OperatorSetting(OperatorMode.PREFER))
        val r = plan(400, sameSite, p, PlanMode.FASTEST)
        assertNotNull(r.stops[0].charger.operator)
        assertNotEquals("", r.stops[0].charger.operator)
    }

    @Test
    fun theThreeModesStillPlanWithPreferences() {
        val p = prefs("EnBW" to OperatorSetting(OperatorMode.PREFER), merCheaper)
        for (m in PlanMode.ordered) assertTrue(m.name, plan(400, sameSite, p, m).ok)
    }
}
