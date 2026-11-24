package com.smsoft.carnavigationhelper.nav

/** The arrow shapes of the maneuver card. [angleDeg] is the direction of the arrow head, 0 = up, negative = left. */
enum class ArrowKind(val angleDeg: Int) {
    STRAIGHT(0),
    SLIGHT_LEFT(-45),
    LEFT(-90),
    SHARP_LEFT(-135),
    SLIGHT_RIGHT(45),
    RIGHT(90),
    SHARP_RIGHT(135),
    UTURN_LEFT(180),
    UTURN_RIGHT(180),
    ROUNDABOUT(0),
    MERGE(0),
    EXIT_LEFT(-30),
    EXIT_RIGHT(30),
    DESTINATION(0),
    START(0),
}

/** Pure choice of the arrow for a Valhalla maneuver type, and the helpers around it (unit-tested). */
object ManeuverArrow {
    /**
     * Valhalla maneuver types: 0 none, 1-3 start, 4-6 destination, 7 becomes, 8 continue, 9 slight right, 10 right,
     * 11 sharp right, 12/13 u-turn right/left, 14 sharp left, 15 left, 16 slight left, 17 ramp straight, 18 ramp right,
     * 19 ramp left, 20 exit right, 21 exit left, 22 stay straight, 23 stay right, 24 stay left, 25 merge,
     * 26 roundabout enter, 27 roundabout exit, 28/29 ferry, 30-36 transit, 37 merge right, 38 merge left.
     */
    fun kindOf(type: Int): ArrowKind = when (type) {
        1, 2, 3 -> ArrowKind.START
        4, 5, 6 -> ArrowKind.DESTINATION
        9, 23 -> ArrowKind.SLIGHT_RIGHT
        10 -> ArrowKind.RIGHT
        11 -> ArrowKind.SHARP_RIGHT
        12 -> ArrowKind.UTURN_RIGHT
        13 -> ArrowKind.UTURN_LEFT
        14 -> ArrowKind.SHARP_LEFT
        15 -> ArrowKind.LEFT
        16, 24 -> ArrowKind.SLIGHT_LEFT
        18, 20 -> ArrowKind.EXIT_RIGHT
        19, 21 -> ArrowKind.EXIT_LEFT
        25, 37, 38 -> ArrowKind.MERGE
        26, 27 -> ArrowKind.ROUNDABOUT
        else -> ArrowKind.STRAIGHT // 0, 7, 8, 17, 22, ferries, transit and anything unknown
    }

    /**
     * Where a roundabout exit points, in degrees seen from the entry (0 = straight on, positive = right). Right-hand
     * traffic: the first exit is on the right. 0 (count unknown) draws straight on.
     */
    fun roundaboutExitAngle(exitCount: Int): Int = when {
        exitCount == 1 -> 90
        exitCount == 2 -> 0
        exitCount == 3 -> -90
        exitCount >= 4 -> 180
        else -> 0
    }

    /** The label for the middle of the roundabout arrow, empty when the exit count is unknown. */
    fun roundaboutLabel(exitCount: Int): String = if (exitCount in 1..9) exitCount.toString() else ""

    /** The following maneuver and the distance between it and the current one. */
    class Following(val maneuver: Maneuver, val gapMeters: Double)

    /** The maneuver after [index] when it comes within [maxGapMeters] of it, else null. */
    fun following(maneuvers: List<Maneuver>, index: Int, maxGapMeters: Double = THEN_MAX_METERS): Following? {
        val current = maneuvers.getOrNull(index) ?: return null
        val next = maneuvers.getOrNull(index + 1) ?: return null
        // The destination is not a "then" turn
        if (kindOf(next.type) == ArrowKind.DESTINATION) return null
        return if (current.lengthMeters <= maxGapMeters) Following(next, current.lengthMeters) else null
    }

    /** Street line of the card: the first street name, else the toward text, else the instruction. */
    fun streetLine(m: Maneuver?): String {
        if (m == null) return ""
        m.streetNames.firstOrNull { it.isNotBlank() }?.let { return it }
        m.towardNames.firstOrNull { it.isNotBlank() }?.let { return it }
        return m.instruction
    }

    const val THEN_MAX_METERS = 300.0
}
