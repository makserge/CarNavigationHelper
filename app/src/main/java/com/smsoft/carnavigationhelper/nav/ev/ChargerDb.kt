package com.smsoft.carnavigationhelper.nav.ev

import com.smsoft.carnavigationhelper.nav.RoutePoint

/** One row of the charger table (tools/CHARGER_DB.md). Everything but the position is optional. */
data class ChargerRow(
    val id: String?,
    val name: String?,
    val operator: String?,
    val lat: Double,
    val lon: Double,
    val maxKw: Double?,
    val points: Int?,
    val connectors: String?,
    val motorway: Boolean,
)

/** Pure helpers of the SQLite charger source: query building, connector text, row to [Charger]. */
object ChargerDb {
    const val TABLE = "chargers"

    /** Columns the query reads; lat and lon must exist, a missing one of the others is read as NULL. */
    val COLUMNS = listOf("id", "name", "operator", "lat", "lon", "max_kw", "points", "connectors", "motorway")

    /** True when the table has the columns without which no query is possible. */
    fun usable(existing: Set<String>): Boolean = "lat" in existing && "lon" in existing

    /** SELECT with the bounding box as 4 arguments (see [selectArgs]). */
    fun selectSql(existing: Set<String>): String {
        val cols = COLUMNS.joinToString(", ") { c ->
            when {
                c in existing -> c
                c == "id" -> "CAST(rowid AS TEXT) AS id"
                else -> "NULL AS $c"
            }
        }
        return "SELECT $cols FROM $TABLE WHERE lat BETWEEN ? AND ? AND lon BETWEEN ? AND ?"
    }

    /** Order: minLat, maxLat, minLon, maxLon. */
    fun selectArgs(box: BoundingBox): Array<String> =
        arrayOf(box.minLat, box.maxLat, box.minLon, box.maxLon).map { it.toString() }.toTypedArray()

    const val OPERATORS_SQL =
        "SELECT operator, SUM(COALESCE(points, 1)) AS n FROM $TABLE WHERE operator IS NOT NULL AND TRIM(operator) <> '' " +
            "GROUP BY operator ORDER BY n DESC, operator"

    /** Parses "CCS:150;Type2:22". Bad parts are skipped. A part without power uses [defaultKw] when given. */
    fun parseConnectors(text: String?, defaultKw: Double? = null): List<Connector> {
        if (text.isNullOrBlank()) return emptyList()
        return text.split(';', ',').mapNotNull { part ->
            val bits = part.split(':', limit = 2)
            val type = connectorType(bits[0]) ?: return@mapNotNull null
            val kw = bits.getOrNull(1)?.trim()?.replace(',', '.')?.toDoubleOrNull() ?: defaultKw ?: return@mapNotNull null
            if (kw <= 0.0 || !kw.isFinite()) return@mapNotNull null
            Connector(type, kw, if (isDc(type)) CurrentType.DC else CurrentType.AC)
        }
    }

    private fun connectorType(raw: String): ConnectorType? = when (raw.trim().uppercase().filter { it.isLetterOrDigit() }) {
        "" -> null
        "CCS", "CCS2", "COMBO", "COMBO2" -> ConnectorType.CCS2
        "TYPE2", "T2", "MENNEKES" -> ConnectorType.TYPE2
        "CHADEMO" -> ConnectorType.CHADEMO
        "SCHUKO" -> ConnectorType.SCHUKO
        else -> ConnectorType.OTHER
    }

    private fun isDc(t: ConnectorType) = t == ConnectorType.CCS2 || t == ConnectorType.CHADEMO

    /**
     * Row to [Charger]. DC connectors give [ChargerRow.points] DC points of the highest DC power; with AC connectors
     * as well, one AC point is added. Without usable connectors max_kw decides (50 kW and more is DC).
     * A row without a valid position, or without any power information, gives null.
     */
    fun toCharger(row: ChargerRow, minDcKw: Double = 50.0): Charger? {
        if (!row.lat.isFinite() || !row.lon.isFinite() || row.lat !in -90.0..90.0 || row.lon !in -180.0..180.0) return null
        val n = (row.points ?: 1).coerceIn(1, 100)
        val conns = parseConnectors(row.connectors, row.maxKw)
        val dcConns = conns.filter { it.currentType == CurrentType.DC }
        val acConns = conns.filter { it.currentType == CurrentType.AC }
        val dcMax = dcConns.maxOfOrNull { it.kw }
        val acMax = acConns.maxOfOrNull { it.kw }
        val points = ArrayList<ChargePoint>()
        if (dcMax != null) {
            repeat(n) { points += ChargePoint(dcConns, dcMax, CurrentType.DC) }
            if (acMax != null) points += ChargePoint(acConns, acMax, CurrentType.AC)
        } else if (acMax != null) {
            repeat(n) { points += ChargePoint(acConns, acMax, CurrentType.AC) }
        } else {
            val kw = row.maxKw?.takeIf { it > 0.0 && it.isFinite() } ?: return null
            val dc = kw >= minDcKw
            val type = if (dc) CurrentType.DC else CurrentType.AC
            val conn = Connector(if (dc) ConnectorType.CCS2 else ConnectorType.TYPE2, kw, type)
            repeat(n) { points += ChargePoint(listOf(conn), kw, type) }
        }
        val id = row.id?.takeIf { it.isNotBlank() } ?: "${row.lat},${row.lon}"
        return Charger(
            id = id,
            location = RoutePoint(row.lat, row.lon),
            name = row.name?.takeIf { it.isNotBlank() },
            operator = row.operator?.trim()?.takeIf { it.isNotEmpty() },
            points = points,
            onMotorway = row.motorway,
        )
    }
}
