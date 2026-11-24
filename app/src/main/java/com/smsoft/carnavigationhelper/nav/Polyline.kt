package com.smsoft.carnavigationhelper.nav

/** Encoded polylines, the format routing engines use for the route line. Valhalla uses 6 digits. */
object Polyline {
    fun decode(encoded: String, precision: Int = 6): List<RoutePoint> {
        val factor = Math.pow(10.0, precision.toDouble())
        val points = ArrayList<RoutePoint>(encoded.length / 4)
        var index = 0
        var lat = 0L
        var lon = 0L
        while (index < encoded.length) {
            val (dLat, afterLat) = readValue(encoded, index)
            if (afterLat >= encoded.length) break // a latitude without its longitude, the string was cut
            val (dLon, afterLon) = readValue(encoded, afterLat)
            index = afterLon
            lat += dLat
            lon += dLon
            points += RoutePoint(lat / factor, lon / factor)
        }
        return points
    }

    /** The reverse, used by tests and for storing a route. */
    fun encode(points: List<RoutePoint>, precision: Int = 6): String {
        val factor = Math.pow(10.0, precision.toDouble())
        val out = StringBuilder()
        var lastLat = 0L
        var lastLon = 0L
        for (p in points) {
            val lat = Math.round(p.lat * factor)
            val lon = Math.round(p.lon * factor)
            writeValue(out, lat - lastLat)
            writeValue(out, lon - lastLon)
            lastLat = lat
            lastLon = lon
        }
        return out.toString()
    }

    private fun readValue(s: String, start: Int): Pair<Long, Int> {
        var result = 0L
        var shift = 0
        var i = start
        while (i < s.length) {
            val b = s[i++].code - 63
            result = result or ((b and 0x1f).toLong() shl shift)
            shift += 5
            if (b < 0x20) break
        }
        val value = if (result and 1L != 0L) (result shr 1).inv() else result shr 1
        return value to i
    }

    private fun writeValue(out: StringBuilder, value: Long) {
        var v = if (value < 0) (value shl 1).inv() else value shl 1
        while (v >= 0x20) {
            out.append((((v and 0x1f) or 0x20) + 63).toInt().toChar())
            v = v shr 5
        }
        out.append((v + 63).toInt().toChar())
    }
}
