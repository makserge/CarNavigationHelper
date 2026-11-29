package com.smsoft.carnavigationhelper.nav.events

/** The same event reported by two sources shows once: the source earlier in the registry wins and gets missing figures from the other. */
object EventDedup {
    /** Two events of one type whose stretches overlap or lie within this distance along the route are the same event. */
    const val SAME_PLACE_METERS = 200.0

    fun merge(events: List<RouteEvent>, priority: (String) -> Int): List<RouteEvent> {
        if (events.size < 2) return events
        val ranked = events.sortedWith(compareBy({ priority(it.event.sourceId) }, { it.distanceAlongMeters }))
        val kept = ArrayList<RouteEvent>()
        for (re in ranked) {
            val twin = kept.indexOfFirst { k -> k.event.sourceId != re.event.sourceId && same(k, re) }
            if (twin < 0) {
                kept += re
            } else {
                val k = kept[twin]
                val e = k.event
                val o = re.event
                kept[twin] = k.copy(
                    event = e.copy(
                        maxSpeedKmh = e.maxSpeedKmh ?: o.maxSpeedKmh,
                        delayMinutes = e.delayMinutes ?: o.delayMinutes,
                        averageSpeedKmh = e.averageSpeedKmh ?: o.averageSpeedKmh,
                    ),
                )
            }
        }
        return kept.sortedBy { it.distanceAlongMeters }
    }

    private fun same(a: RouteEvent, b: RouteEvent): Boolean {
        if (a.event.type != b.event.type) return false
        val gap = maxOf(a.distanceAlongMeters, b.distanceAlongMeters) - minOf(a.endAlongMeters, b.endAlongMeters)
        return gap <= SAME_PLACE_METERS
    }
}
