package com.un4seen.bass

// The queue of the player with the per-item data that Media3 gets, kept in step with it. Pure, so the cost of a change
// can be tested by counting: the data of an item is built once, when it comes into the queue (factory), and every
// getState hands out the same list. A 15,000-song queue was rebuilt completely four times per Next before.
//
// timelineVersion changes exactly when what the controllers see of the queue changes (ids and order of the items, the
// duration shown for an item): a plain song change (advance, previous, seek) leaves it as it is, so Media3 has no
// timeline change to push to the platform session. Not thread safe: used on the player's looper only
class PlayerQueue<T, D>(
    private val idOf: (T) -> String,
    // The duration stored with the item (ms), 0 or less when unknown
    private val storedMsOf: (T) -> Long,
    // Builds the data of one item; durationMs is the duration to show, null = unknown
    private val factory: (item: T, durationMs: Long?) -> D,
) {
    private val itemList = ArrayList<T>()
    private val dataList = ArrayList<D>()

    val items: List<T> get() = itemList

    // Number of the changes of the timeline (see above)
    var timelineVersion = 0
        private set

    // How many times the factory ran, for the tests
    var factoryCalls = 0
        private set

    // The item whose duration comes from the stream because none is stored: its index and the duration shown now
    private var overrideIndex = -1
    private var overrideMs = 0L

    private fun build(item: T, durationMs: Long?): D {
        factoryCalls++
        return factory(item, durationMs)
    }

    private fun stored(item: T): Long? = PlaybackRules.itemDurationMs(storedMsOf(item), null, false)

    fun set(newItems: List<T>) {
        itemList.clear()
        dataList.clear()
        overrideIndex = -1
        overrideMs = 0L
        itemList.addAll(newItems)
        newItems.forEach { dataList.add(build(it, stored(it))) }
        timelineVersion++
    }

    fun add(index: Int, newItems: List<T>) {
        if (newItems.isEmpty()) return
        itemList.addAll(index, newItems)
        dataList.addAll(index, newItems.map { build(it, stored(it)) })
        if (overrideIndex >= index) overrideIndex += newItems.size
        timelineVersion++
    }

    // One timeline change for the whole range, however many items it has
    fun removeRange(fromIndex: Int, toIndex: Int) {
        if (toIndex <= fromIndex) return
        itemList.subList(fromIndex, toIndex).clear()
        dataList.subList(fromIndex, toIndex).clear()
        if (overrideIndex >= toIndex) overrideIndex -= toIndex - fromIndex
        else if (overrideIndex >= fromIndex) {
            overrideIndex = -1
            overrideMs = 0L
        }
        timelineVersion++
    }

    // The data of every item, in queue order. The song that is loaded shows the duration of its stream (streamMs, null
    // = no stream) only when none is stored for it; every other duration is the stored one, so becoming the current
    // song does not change the timeline
    fun data(currentIndex: Int, streamMs: Long?): List<D> {
        val wantMs = if (currentIndex in itemList.indices && storedMsOf(itemList[currentIndex]) <= 0) {
            PlaybackRules.itemDurationMs(0, streamMs, true) ?: 0L
        } else 0L
        val wantIndex = if (wantMs > 0) currentIndex else -1
        if (wantIndex != overrideIndex || wantMs != overrideMs) {
            if (overrideIndex in itemList.indices) {
                dataList[overrideIndex] = build(itemList[overrideIndex], stored(itemList[overrideIndex]))
            }
            if (wantIndex >= 0) dataList[wantIndex] = build(itemList[wantIndex], wantMs)
            overrideIndex = wantIndex
            overrideMs = wantMs
            timelineVersion++
        }
        return dataList
    }

    fun indexOfId(id: String): Int = itemList.indexOfFirst { idOf(it) == id }
}
