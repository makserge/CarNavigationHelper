package com.smsoft.carnavigationhelper.nav.events

import com.smsoft.carnavigationhelper.nav.Polyline
import com.smsoft.carnavigationhelper.nav.RoutePoint
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.time.ZonedDateTime

/** Loads the road data fixtures captured from live data on 2026-11-26 (src/test/resources/roaddata). */
object RoadDataFixtures {
    fun text(path: String): String =
        javaClass.classLoader!!.getResourceAsStream("roaddata/$path")!!.readBytes().toString(Charsets.UTF_8)

    fun events(path: String, type: RoadEventType): List<RoadEvent> = AutobahnParser.parse(text(path), type)!!

    /** The route line of a fixture in the routes folder (Valhalla polyline6). */
    fun route(path: String): List<RoutePoint> =
        Polyline.decode(Json.parseToJsonElement(text(path)).jsonObject["polyline6"]!!.jsonPrimitive.content, 6)

    fun berlin(iso: String): Long = ZonedDateTime.parse(iso).toInstant().toEpochMilli()
}
