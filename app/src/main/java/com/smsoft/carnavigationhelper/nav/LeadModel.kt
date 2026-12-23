package com.smsoft.carnavigationhelper.nav

/** The kinds of maneuver the lead times distinguish (Valhalla maneuver types). */
enum class ManeuverClass {
    TURN, SHARP, UTURN, SLIGHT, EXIT, FORK, MERGE, ROUNDABOUT_ENTER, ROUNDABOUT_EXIT, CONTINUE, DESTINATION;

    companion object {
        fun of(type: Int): ManeuverClass = when (type) {
            10, 15 -> TURN
            11, 14 -> SHARP
            12, 13 -> UTURN
            9, 16 -> SLIGHT
            17, 18, 19, 20, 21 -> EXIT
            22, 23, 24 -> FORK
            25, 37, 38 -> MERGE
            26 -> ROUNDABOUT_ENTER
            27 -> ROUNDABOUT_EXIT
            4, 5, 6 -> DESTINATION
            else -> CONTINUE
        }
    }
}

/** Seconds between the END of a prompt and the maneuver, per stage. */
data class Leads(val far: Double, val near: Double, val now: Double)

/**
 * Lead times by speed and maneuver class (late guidance review 2026-12-14, 4.3). The "now" lead covers the driver's reaction and part of the braking, the
 * "near" lead the whole braking and, above 60 km/h, a lane change; "far" stays 30 s (35 s for exits and forks). At town speeds the values are those of before
 * (30 / 12 / 4 s). Pure.
 */
object LeadModel {
    const val REACTION_S = 1.5
    const val DECEL_MPS2 = 2.0
    const val FAR_S = 30.0
    const val NEAR_MIN_S = 12.0
    const val NOW_MIN_S = 4.0
    const val LANE_CHANGE_S = 6.0
    const val LANE_FROM_MPS = 16.7
    const val LANE_FULL_MPS = 25.0

    fun targetSpeed(c: ManeuverClass, v: Double): Double = when (c) {
        ManeuverClass.TURN, ManeuverClass.ROUNDABOUT_ENTER -> 7.0
        ManeuverClass.SHARP, ManeuverClass.UTURN -> 3.0
        ManeuverClass.SLIGHT, ManeuverClass.EXIT, ManeuverClass.FORK, ManeuverClass.MERGE -> 0.7 * v
        else -> v
    }

    fun leads(speedMps: Double, c: ManeuverClass): Leads {
        val v = speedMps.coerceAtLeast(0.0)
        val brake = (v - minOf(v, targetSpeed(c, v))) / DECEL_MPS2
        val laneShare = ((v - LANE_FROM_MPS) / (LANE_FULL_MPS - LANE_FROM_MPS)).coerceIn(0.0, 1.0)
        val lane = when (c) {
            ManeuverClass.EXIT, ManeuverClass.FORK, ManeuverClass.UTURN, ManeuverClass.TURN, ManeuverClass.SHARP -> LANE_CHANGE_S * laneShare
            else -> 0.0
        }
        val nowExtra = when (c) {
            ManeuverClass.EXIT, ManeuverClass.UTURN -> 2.0
            ManeuverClass.FORK, ManeuverClass.ROUNDABOUT_ENTER -> 1.0
            else -> 0.0
        }
        val now = maxOf(NOW_MIN_S + nowExtra, REACTION_S + 0.5 * brake)
        val near = maxOf(maxOf(NEAR_MIN_S, REACTION_S + brake + 3.0) + lane, now + 6.0)
        val far = maxOf(FAR_S + (if (c == ManeuverClass.EXIT || c == ManeuverClass.FORK) 5.0 else 0.0), near + 12.0)
        return Leads(far, near, now)
    }
}

/** The distance to the maneuver now, [ageSeconds] after the fix (the car has driven on). Used for the prompt decision only. */
object PositionPrediction {
    const val MAX_AGE_S = 2.0

    /** Age of a fix in seconds; 0 when the clocks do not fit (negative, or older than 5 s: not a fix age but a different clock). */
    fun ageSeconds(fixTimeMs: Long, nowMs: Long): Double {
        val d = nowMs - fixTimeMs
        return if (d < 0 || d > 5_000) 0.0 else (d / 1000.0).coerceIn(0.0, MAX_AGE_S)
    }

    fun distance(distanceMeters: Double, speedMps: Float, ageSeconds: Double): Double =
        if (ageSeconds <= 0.0 || distanceMeters >= VoicePrompter.FAR_AWAY_METERS) distanceMeters
        else (distanceMeters - speedMps * ageSeconds).coerceAtLeast(0.0)
}
