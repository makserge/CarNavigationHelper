package com.smsoft.carnavigationhelper.ui.screen.player

// How the running player session follows a changed playlist table (rescan, sync, back from the settings).
// Pure, so it can be unit-tested; PlayerViewModel applies it. None of these changes play/pause
sealed interface SessionUpdate {
    data object None : SessionUpdate

    // The session has none of the stored songs (the rows were replaced, for example another folder was scanned):
    // a new queue. startId is the stored song with the playing song's uri, which goes on where it is; null = none
    data class Replace(val startId: String?) : SessionUpdate

    // Songs that are gone leave the queue (never the playing one, so the music is not cut off), new ones are appended.
    // removeIndices are in descending order, so each removal leaves the remaining indices valid
    data class Patch(val removeIndices: List<Int>, val addIds: List<String>) : SessionUpdate

    companion object {
        // Contiguous runs of removeIndices (descending) as (from, toExclusive), still in descending order: one removal per
        // run is one timeline change instead of one per song
        fun ranges(removeIndices: List<Int>): List<Pair<Int, Int>> {
            val runs = ArrayList<Pair<Int, Int>>()
            var from = -1
            var to = -1
            for (index in removeIndices) {
                if (from >= 0 && index == from - 1) {
                    from = index
                } else {
                    if (from >= 0) runs.add(from to to)
                    from = index
                    to = index + 1
                }
            }
            if (from >= 0) runs.add(from to to)
            return runs
        }

        // sessionIds: mediaIds of the queue in order; currentIndex: the playing item (-1 = none);
        // currentUri: its file; stored: (id, uri) of the playable songs in the table
        fun plan(
            sessionIds: List<String>,
            currentIndex: Int,
            currentUri: String?,
            stored: List<Pair<String, String?>>,
        ): SessionUpdate {
            // An empty table (a failed scan, or every file removed) never empties a playing session
            if (stored.isEmpty()) return None
            if (sessionIds.isEmpty()) return Replace(startId = null)
            val storedIds = stored.map { it.first }.toSet()
            if (sessionIds.none { it in storedIds }) {
                val startId = currentUri?.let { uri -> stored.firstOrNull { it.second == uri }?.first }
                return Replace(startId)
            }
            val removeIndices = sessionIds.indices
                .filter { it != currentIndex && sessionIds[it] !in storedIds }
                .sortedDescending()
            val sessionIdSet = sessionIds.toSet()
            val addIds = stored.map { it.first }.filter { it !in sessionIdSet }
            return if (removeIndices.isEmpty() && addIds.isEmpty()) None else Patch(removeIndices, addIds)
        }
    }
}
