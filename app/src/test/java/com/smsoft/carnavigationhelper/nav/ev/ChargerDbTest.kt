package com.smsoft.carnavigationhelper.nav.ev

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ChargerDbTest {

    private val all = ChargerDb.COLUMNS.toSet()

    private fun row(
        id: String? = "X1", lat: Double = 49.0, lon: Double = 12.0, maxKw: Double? = 150.0, points: Int? = 4,
        connectors: String? = "CCS:150;Type2:22", operator: String? = " ExampleCharge ", motorway: Boolean = false,
    ) = ChargerRow(id, "Name", operator, lat, lon, maxKw, points, connectors, motorway)

    @Test
    fun selectWithAllColumns() {
        assertEquals(
            "SELECT id, name, operator, lat, lon, max_kw, points, connectors, motorway FROM chargers " +
                "WHERE lat BETWEEN ? AND ? AND lon BETWEEN ? AND ?",
            ChargerDb.selectSql(all),
        )
    }

    @Test
    fun missingColumnsAreReadAsNull() {
        val sql = ChargerDb.selectSql(setOf("lat", "lon", "max_kw"))
        assertTrue(sql.contains("CAST(rowid AS TEXT) AS id"))
        assertTrue(sql.contains("NULL AS name"))
        assertTrue(sql.contains("NULL AS operator"))
        assertTrue(sql.contains("NULL AS connectors"))
        assertTrue(sql.contains("NULL AS motorway"))
        assertTrue(sql.contains(" max_kw,"))
    }

    @Test
    fun usableNeedsPosition() {
        assertTrue(ChargerDb.usable(setOf("lat", "lon")))
        assertFalse(ChargerDb.usable(setOf("lat", "id")))
        assertFalse(ChargerDb.usable(emptySet()))
    }

    @Test
    fun boxArgumentsOrder() {
        val args = ChargerDb.selectArgs(BoundingBox(48.5, 11.0, 49.5, 12.5))
        assertArrayEquals(arrayOf("48.5", "49.5", "11.0", "12.5"), args)
    }

    @Test
    fun connectorsParse() {
        val c = ChargerDb.parseConnectors("CCS:150;Type2:22;CHAdeMO:50; combo : 350 ;Schuko:3,7")
        assertEquals(5, c.size)
        assertEquals(Connector(ConnectorType.CCS2, 150.0, CurrentType.DC), c[0])
        assertEquals(Connector(ConnectorType.TYPE2, 22.0, CurrentType.AC), c[1])
        assertEquals(Connector(ConnectorType.CHADEMO, 50.0, CurrentType.DC), c[2])
        assertEquals(Connector(ConnectorType.CCS2, 350.0, CurrentType.DC), c[3])
        assertEquals(ConnectorType.SCHUKO, c[4].type)
    }

    @Test
    fun connectorsTolerateGarbage() {
        assertTrue(ChargerDb.parseConnectors(null).isEmpty())
        assertTrue(ChargerDb.parseConnectors("").isEmpty())
        assertTrue(ChargerDb.parseConnectors(";;:5;CCS:abc;CCS:-4").isEmpty())
        // No power: the default (max_kw) is used
        assertEquals(listOf(Connector(ConnectorType.CCS2, 100.0, CurrentType.DC)), ChargerDb.parseConnectors("CCS", 100.0))
        assertEquals(listOf(Connector(ConnectorType.OTHER, 11.0, CurrentType.AC)), ChargerDb.parseConnectors("Foo:11"))
    }

    @Test
    fun dcSiteWithAcConnector() {
        val c = ChargerDb.toCharger(row())!!
        assertEquals("X1", c.id)
        assertEquals("ExampleCharge", c.operator)
        assertEquals(5, c.points.size)
        assertEquals(4, c.points.count { it.currentType == CurrentType.DC })
        assertEquals(150.0, c.maxDcKw, 1e-9)
        assertEquals(22.0, c.maxAcKw, 1e-9)
    }

    @Test
    fun acOnlySite() {
        val c = ChargerDb.toCharger(row(connectors = "Type2:22", maxKw = 22.0, points = 2))!!
        assertEquals(2, c.points.size)
        assertEquals(0.0, c.maxDcKw, 1e-9)
        assertEquals(22.0, c.maxAcKw, 1e-9)
    }

    @Test
    fun withoutConnectorsMaxKwDecides() {
        val dc = ChargerDb.toCharger(row(connectors = null, maxKw = 120.0, points = null))!!
        assertEquals(1, dc.points.size)
        assertEquals(120.0, dc.maxDcKw, 1e-9)
        val ac = ChargerDb.toCharger(row(connectors = null, maxKw = 11.0))!!
        assertEquals(11.0, ac.maxAcKw, 1e-9)
        assertEquals(0.0, ac.maxDcKw, 1e-9)
    }

    @Test
    fun badRowsAreDropped() {
        assertNull(ChargerDb.toCharger(row(connectors = null, maxKw = null)))
        assertNull(ChargerDb.toCharger(row(lat = Double.NaN)))
        assertNull(ChargerDb.toCharger(row(lat = 95.0)))
        assertNull(ChargerDb.toCharger(row(lon = 200.0)))
    }

    @Test
    fun idFallbackOperatorBlankAndMotorway() {
        val c = ChargerDb.toCharger(row(id = " ", operator = "  ", motorway = true))!!
        assertEquals("49.0,12.0", c.id)
        assertNull(c.operator)
        assertTrue(c.onMotorway)
    }

    @Test
    fun pointsAreClamped() {
        assertEquals(100, ChargerDb.toCharger(row(connectors = "CCS:150", points = 5000))!!.points.size)
        assertEquals(1, ChargerDb.toCharger(row(connectors = "CCS:150", points = 0))!!.points.size)
    }
}
