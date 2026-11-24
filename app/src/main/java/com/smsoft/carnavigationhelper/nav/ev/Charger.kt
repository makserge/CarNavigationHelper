package com.smsoft.carnavigationhelper.nav.ev

import com.smsoft.carnavigationhelper.nav.RoutePoint

enum class ConnectorType { CCS2, TYPE2, CHADEMO, TYPE2_CABLE, SCHUKO, OTHER }

enum class CurrentType { AC, DC }

enum class ChargerAccess { PUBLIC, RESTRICTED, CUSTOMERS, UNKNOWN }

enum class ChargerStatus { AVAILABLE, OCCUPIED, OUT_OF_ORDER, UNKNOWN }

data class Connector(val type: ConnectorType, val kw: Double, val currentType: CurrentType)

/** One charge point (one car at a time). */
data class ChargePoint(val connectors: List<Connector>, val maxKw: Double, val currentType: CurrentType)

/** Optional price known for a charger itself. User tariffs take precedence over it. */
data class PriceInfo(
    val perKwh: Double? = null,
    val perMinute: Double? = null,
    val perSession: Double = 0.0,
    val observedAtEpochS: Long? = null,
)

/** Canonical charger (site) record of the planner. */
data class Charger(
    val id: String,
    val location: RoutePoint,
    val name: String? = null,
    val operator: String? = null,
    val points: List<ChargePoint>,
    val siteSharedKw: Double? = null,
    val access: ChargerAccess = ChargerAccess.PUBLIC,
    val onMotorway: Boolean = false,
    val status: ChargerStatus = ChargerStatus.UNKNOWN,
    val price: PriceInfo? = null,
) {
    val pointCount: Int get() = points.size
    val maxDcKw: Double get() = points.filter { it.currentType == CurrentType.DC }.maxOfOrNull { it.maxKw } ?: 0.0
    val maxAcKw: Double get() = points.filter { it.currentType == CurrentType.AC }.maxOfOrNull { it.maxKw } ?: 0.0
}

data class BoundingBox(val minLat: Double, val minLon: Double, val maxLat: Double, val maxLon: Double) {
    fun contains(p: RoutePoint): Boolean = p.lat in minLat..maxLat && p.lon in minLon..maxLon
}

/**
 * Where chargers come from. The design's suspend and network members (fetchArea, fetchLive, capabilities) belong to the
 * Android side; the pure planner needs only a synchronous query over data that is already cached.
 */
interface ChargerSource {
    val id: String
    val displayName: String
    fun chargersIn(box: BoundingBox): List<Charger>
}

/** Fixed list of chargers, for tests and demos. */
class InMemoryChargerSource(
    private val chargers: List<Charger>,
    override val id: String = "memory",
    override val displayName: String = "In memory",
) : ChargerSource {
    override fun chargersIn(box: BoundingBox): List<Charger> = chargers.filter { box.contains(it.location) }
}
