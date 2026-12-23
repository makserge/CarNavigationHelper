package com.smsoft.carnavigationhelper.nav

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.intOrNull

/** The arrows that can be painted on a lane (Valhalla's lane direction bits). */
enum class LaneDirection(val bit: Int, val angleDeg: Int) {
    NONE(1, 0), THROUGH(2, 0), SHARP_LEFT(4, -135), LEFT(8, -90), SLIGHT_LEFT(16, -45), SLIGHT_RIGHT(32, 45),
    RIGHT(64, 90), SHARP_RIGHT(128, 135), REVERSE(256, 180), MERGE_TO_LEFT(512, -30), MERGE_TO_RIGHT(1024, 30),
}

/**
 * One lane of the road before a maneuver, left to right. [recommended] = Valhalla "active" (the lane to take), [allowed] = "valid" (also leads the right
 * way), neither = a wrong lane. [useDirection] is the arrow of the lane that the route follows (null for a wrong lane).
 */
data class Lane(
    val directions: Set<LaneDirection>,
    val recommended: Boolean = false,
    val allowed: Boolean = false,
    val useDirection: LaneDirection? = null,
)

/** Lane guidance from Valhalla's `lanes` of a maneuver (request option `turn_lanes`). Pure; nothing is derived or guessed, no data means no lanes. */
object LaneGuidance {
    /** The lane card shows when the maneuver is this close. */
    const val SHOW_WITHIN_METERS = 400.0
    const val MIN_LANES = 2
    const val MAX_LANES = 8
    private val ALL_BITS = LaneDirection.entries.fold(0) { a, d -> a or d.bit }
    private val ROUNDABOUT_TYPES = setOf(26, 27)

    /** All or nothing: any malformed lane gives an empty list. */
    fun parse(element: JsonElement?): List<Lane> {
        val array = element as? JsonArray ?: return emptyList()
        val out = ArrayList<Lane>()
        for (e in array) {
            val o = e as? JsonObject ?: return emptyList()
            val mask = o.intValue("directions") ?: return emptyList()
            if (mask <= 0 || mask and ALL_BITS.inv() != 0) return emptyList()
            val dirs = LaneDirection.entries.filter { mask and it.bit != 0 }.toSet()
            val active = o.intValue("active")
            val valid = o.intValue("valid")
            val use = active ?: valid
            val useDir = if (use == null) null else {
                if (use <= 0 || use and mask.inv() != 0) return emptyList()
                LaneDirection.entries.firstOrNull { use and it.bit != 0 }
            }
            out += Lane(dirs, recommended = active != null, allowed = active == null && valid != null, useDirection = useDir)
        }
        return out
    }

    private fun JsonObject.intValue(key: String): Int? = (this[key] as? JsonPrimitive)?.intOrNull

    /** The lanes worth showing for [m], or null: 2..8 lanes, at least one recommended, at least one wrong, no roundabout. */
    fun hint(m: Maneuver?): List<Lane>? {
        m ?: return null
        val lanes = m.lanes
        if (lanes.size !in MIN_LANES..MAX_LANES) return null
        if (m.type in ROUNDABOUT_TYPES) return null
        if (lanes.none { it.recommended }) return null
        if (lanes.none { !it.recommended && !it.allowed }) return null
        return lanes
    }

    /** The lanes to show now: the hint of the next maneuver when it is within [SHOW_WITHIN_METERS], never when off route. Hidden once the maneuver is passed (the index moves on). */
    fun visible(m: Maneuver?, distanceToManeuverMeters: Double, offRoute: Boolean): List<Lane>? {
        if (offRoute || distanceToManeuverMeters.isNaN() || distanceToManeuverMeters < 0.0 || distanceToManeuverMeters > SHOW_WITHIN_METERS) return null
        return hint(m)
    }

    /** 1-based numbers (from the left) of the lanes to use: recommended or allowed. */
    fun usable(lanes: List<Lane>): List<Int> = lanes.indices.filter { lanes[it].recommended || lanes[it].allowed }.map { it + 1 }
}
