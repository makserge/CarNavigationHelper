package com.smsoft.carnavigationhelper.nav.search

/**
 * Category words of a point-of-interest search ("tankstelle", "charging", "restaurant") and the OSM tag they stand for.
 * Used by the online search only: the offline rows carry no category, they are found by name.
 */
object PoiCategory {
    /** [tag] is an OSM "key:value" for the Photon osm_tag filter, [term] an English word Photon can match as free text. */
    data class Match(val tag: String, val term: String, val rest: String)

    private val words: Map<String, Pair<String, String>> = buildMap {
        fun add(tag: String, term: String, vararg names: String) = names.forEach { put(it, tag to term) }
        add("amenity:fuel", "fuel", "tankstelle", "tanken", "fuel", "petrol", "gas station")
        add("amenity:charging_station", "charging station", "ladestation", "ladesaule", "charging", "charger", "charging station")
        add("amenity:restaurant", "restaurant", "restaurant")
        add("amenity:cafe", "cafe", "cafe")
        add("amenity:parking", "parking", "parkplatz", "parkhaus", "parking")
        add("amenity:pharmacy", "pharmacy", "apotheke", "pharmacy")
        add("amenity:hospital", "hospital", "krankenhaus", "hospital")
        add("shop:supermarket", "supermarket", "supermarkt", "supermarket")
        add("tourism:hotel", "hotel", "hotel")
    }

    /**
     * The category of [query] when its words are a category word alone or with at most one more word (a name, for
     * example "aral tankstelle"); [Match.rest] is the remaining text (empty for a pure category). Null otherwise.
     */
    fun parse(query: String): Match? {
        val tokens = QueryBuilder.tokens(query)
        if (tokens.isEmpty() || tokens.size > 3) return null
        // longest category phrase first ("charging station" before "charging")
        for (len in minOf(2, tokens.size) downTo 1) {
            if (tokens.size - len > 1) continue
            for (start in 0..tokens.size - len) {
                val hit = words[tokens.subList(start, start + len).joinToString(" ")] ?: continue
                val rest = (tokens.subList(0, start) + tokens.subList(start + len, tokens.size)).joinToString(" ")
                return Match(hit.first, hit.second, rest)
            }
        }
        return null
    }
}
