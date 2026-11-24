package com.un4seen.bass

import kotlin.random.Random

// The play order of the shuffle mode, by media id (the queue itself keeps its natural order, so switching shuffle off
// goes on from the current song in that order). Pure, so it can be unit-tested without BASS or Android.
// The order is a list of ids and pos is the song that plays now: everything before pos is the history (Previous goes
// back through it), everything after is not played yet. No song comes twice before all the others were played
class ShuffleOrder(private val random: Random = Random.Default) {
    var enabled = false
        private set

    private val order = mutableListOf<String>()
    private var pos = -1

    // The song the order is at now, null when off or empty
    val currentId: String? get() = order.getOrNull(pos)

    // Shuffle was switched on or off. On: the current song becomes the first of a new order, so it keeps playing.
    // Off: the order is dropped, the natural order goes on from the current song
    fun setEnabled(on: Boolean, ids: List<String>, currentId: String?) {
        enabled = on
        order.clear()
        pos = -1
        if (on) rebuild(ids, currentId)
    }

    // The queue changed (added, removed, replaced, rescanned). The current song stays current (by id) and the part that
    // was played stays played: ids that are gone leave the order, new ones are put at random places among the songs
    // that are not played yet. When the current song is not in the old order, the order starts again from it
    fun sync(ids: List<String>, currentId: String?) {
        if (!enabled) return
        val wanted = ids.distinct()
        val kept = order.filter { it in wanted }.toMutableList()
        val newPos = if (currentId == null) -1 else kept.indexOf(currentId)
        if (currentId != null && newPos < 0) {
            rebuild(ids, currentId)
            return
        }
        val keptSet = kept.toHashSet()
        for (id in wanted) {
            if (id in keptSet) continue
            kept.add(random.nextInt(newPos + 1, kept.size + 1), id)
        }
        order.clear()
        order.addAll(kept)
        pos = if (order.isEmpty()) -1 else maxOf(newPos, 0)
    }

    // The song after the current one in the order, and the order moves on to it. At the end of the order: null (the end
    // of the queue, as without shuffle) or, with wrapAround, a new order of all songs in which the first one is not
    // the song that just played (when there is another)
    fun next(ids: List<String>, wrapAround: Boolean): String? {
        if (!enabled) return null
        if (pos + 1 < order.size) return order[++pos]
        if (!wrapAround || ids.isEmpty()) return null
        rebuild(ids, null, avoid = currentId)
        return currentId
    }

    // The song that was played before the current one, the order moves back to it. Null at the start of the history
    fun previous(): String? {
        if (!enabled || pos <= 0) return null
        return order[--pos]
    }

    // A song was chosen on purpose (a tap in the list, a skip over an unreadable song): the order follows it. A song
    // from the history is stepped back to. A song not played yet is taken out of its place and put right after the
    // current one, so the others keep their turn and none is played twice
    fun focus(id: String) {
        if (!enabled) return
        val at = order.indexOf(id)
        if (at < 0 || at == pos) return
        if (at < pos) {
            pos = at
        } else {
            order.removeAt(at)
            order.add(++pos, id)
        }
    }

    // First = the current song when it is given (it keeps playing), the others shuffled behind it. avoid is a song that
    // must not come first (the one that just ended a round)
    private fun rebuild(ids: List<String>, currentId: String?, avoid: String? = null) {
        val rest = ids.distinct().filter { it != currentId }.shuffled(random).toMutableList()
        if (currentId == null && avoid != null && rest.size > 1 && rest.first() == avoid) {
            rest.add(rest.removeAt(0))
        }
        order.clear()
        if (currentId != null && currentId in ids) order.add(currentId)
        order.addAll(rest)
        pos = if (order.isEmpty()) -1 else 0
    }

    // For tests and logs
    fun snapshot(): List<String> = order.toList()
}

// The stored shuffle setting: a missing value means off
object ShuffleSetting {
    const val DEFAULT = false

    fun fromStored(value: Boolean?): Boolean = value ?: DEFAULT
}
