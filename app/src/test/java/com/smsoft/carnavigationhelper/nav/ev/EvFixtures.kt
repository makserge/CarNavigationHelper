package com.smsoft.carnavigationhelper.nav.ev

import com.smsoft.carnavigationhelper.nav.Maneuver
import com.smsoft.carnavigationhelper.nav.Route
import com.smsoft.carnavigationhelper.nav.RoutePoint
import kotlin.math.cos

/** Synthetic straight route going north from (48, 12), one shape point per km. */
object EvFixtures {
    private const val LAT0 = 48.0
    private const val LON0 = 12.0

    fun pointAt(km: Double, lateralM: Double = 0.0): RoutePoint {
        val lat = LAT0 + km * 1000.0 / RouteIndex.M_PER_DEG
        val lon = LON0 + lateralM / (RouteIndex.M_PER_DEG * cos(Math.toRadians(lat)))
        return RoutePoint(lat, lon)
    }

    fun route(km: Int, speedKmh: Double = 100.0, maneuverKm: Int = 50): Route {
        val shape = (0..km).map { pointAt(it.toDouble()) }
        val maneuvers = ArrayList<Maneuver>()
        var from = 0
        while (from < km) {
            val to = minOf(km, from + maneuverKm)
            val len = (to - from) * 1000.0
            maneuvers.add(Maneuver(10, "Continue", null, null, emptyList(), len, len / (speedKmh / 3.6), from, to))
            from = to
        }
        return Route(shape, maneuvers, km * 1000.0, km * 1000.0 / (speedKmh / 3.6))
    }

    fun flatElevation(km: Int): List<Double> = List(km + 1) { 300.0 }

    fun charger(
        id: String,
        km: Double,
        kw: Double = 150.0,
        operator: String? = null,
        lateralM: Double = 0.0,
        onMotorway: Boolean = true,
        dc: Boolean = true,
        points: Int = 4,
        sharedKw: Double? = null,
        status: ChargerStatus = ChargerStatus.UNKNOWN,
        price: PriceInfo? = null,
    ): Charger {
        val type = if (dc) CurrentType.DC else CurrentType.AC
        return Charger(
            id = id,
            location = pointAt(km, lateralM),
            name = id,
            operator = operator,
            points = List(points) { ChargePoint(listOf(Connector(ConnectorType.CCS2, kw, type)), kw, type) },
            siteSharedKw = sharedKw,
            onMotorway = onMotorway,
            status = status,
            price = price,
        )
    }
}
