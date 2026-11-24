package com.smsoft.carnavigationhelper.data.transfer

// The byte ranges of a file that are written: sorted, merged, half open [start, end). Thread safe.
class RangeMap() {
    private val starts = ArrayList<Long>()
    private val ends = ArrayList<Long>()

    constructor(vararg ranges: LongRange) : this() {
        for (r in ranges) if (!r.isEmpty()) add(r.first, r.last + 1)
    }

    @get:Synchronized
    val isEmpty: Boolean get() = starts.isEmpty()

    // Adds [start, end) and returns how many bytes were not covered before (an overlap is not counted twice)
    @Synchronized
    fun add(start: Long, end: Long): Long {
        if (end <= start) return 0
        var newStart = start
        var newEnd = end
        var covered = 0L
        var i = 0
        // First range that touches or follows the new one
        while (i < starts.size && ends[i] < newStart) i++
        var j = i
        while (j < starts.size && starts[j] <= newEnd) {
            val overlap = minOf(ends[j], end) - maxOf(starts[j], start)
            if (overlap > 0) covered += overlap
            newStart = minOf(newStart, starts[j])
            newEnd = maxOf(newEnd, ends[j])
            j++
        }
        for (k in j - 1 downTo i) {
            starts.removeAt(k)
            ends.removeAt(k)
        }
        starts.add(i, newStart)
        ends.add(i, newEnd)
        return (end - start) - covered
    }

    @Synchronized
    fun total(): Long {
        var sum = 0L
        for (i in starts.indices) sum += ends[i] - starts[i]
        return sum
    }

    // The contiguous bytes from 0
    @Synchronized
    fun prefix(): Long = if (starts.isNotEmpty() && starts[0] == 0L) ends[0] else 0L

    @Synchronized
    fun isComplete(size: Long): Boolean = size >= 0 && prefix() >= size

    // The gaps inside [0, size)
    @Synchronized
    fun missing(size: Long): List<LongRange> {
        val result = ArrayList<LongRange>()
        var at = 0L
        for (i in starts.indices) {
            if (starts[i] >= size) break
            if (starts[i] > at) result += at until starts[i]
            at = maxOf(at, ends[i])
        }
        if (at < size) result += at until size
        return result
    }

    @Synchronized
    fun contains(start: Long, end: Long): Boolean {
        for (i in starts.indices) if (starts[i] <= start && ends[i] >= end) return true
        return false
    }

    // Drops everything at or beyond size
    @Synchronized
    fun clip(size: Long) {
        var i = starts.size - 1
        while (i >= 0) {
            if (starts[i] >= size) {
                starts.removeAt(i)
                ends.removeAt(i)
            } else if (ends[i] > size) {
                ends[i] = size
            }
            i--
        }
    }

    @Synchronized
    fun clear() {
        starts.clear()
        ends.clear()
    }

    @Synchronized
    fun copy(): RangeMap {
        val c = RangeMap()
        c.starts.addAll(starts)
        c.ends.addAll(ends)
        return c
    }

    @Synchronized
    fun ranges(): List<LongRange> = starts.indices.map { starts[it] until ends[it] }

    // "0-1048576,2097152-3145728" (end exclusive)
    @Synchronized
    fun encode(): String = starts.indices.joinToString(",") { "${starts[it]}-${ends[it]}" }

    override fun toString() = "RangeMap(${encode()})"

    companion object {
        // A text that is not a list of ranges gives null (the meta file is then not trusted)
        fun decode(text: String?): RangeMap? {
            if (text == null) return null
            val map = RangeMap()
            if (text.isBlank()) return map
            for (part in text.split(',')) {
                val dash = part.indexOf('-')
                if (dash <= 0) return null
                val a = part.substring(0, dash).trim().toLongOrNull() ?: return null
                val b = part.substring(dash + 1).trim().toLongOrNull() ?: return null
                if (a < 0 || b <= a) return null
                map.add(a, b)
            }
            return map
        }
    }
}

// The meta file next to a partial file (<name>.part.meta). Same lines as the region downloader's PartMeta (sha256, size,
// synced, etag, lastModified), so an older build still reads it, plus ranges=. synced is the contiguous prefix.
// identity: what the partial file was started from (the catalogue SHA-256 of a region; any stable text elsewhere)
data class RangeMeta(
    val identity: String,
    val size: Long,
    val etag: String? = null,
    val lastModified: String? = null,
    val ranges: RangeMap? = null,
    // Used when ranges is null (a file of an older build): the bytes known to be on the disk
    val synced: Long? = null,
) {
    fun encode(): String = buildString {
        append("sha256=").append(identity.lowercase()).append('\n')
        append("size=").append(size).append('\n')
        val prefix = ranges?.prefix() ?: synced
        prefix?.let { append("synced=").append(it).append('\n') }
        etag?.takeIf { it.isNotBlank() }?.let { append("etag=").append(oneLine(it)).append('\n') }
        lastModified?.takeIf { it.isNotBlank() }?.let { append("lastModified=").append(oneLine(it)).append('\n') }
        ranges?.takeIf { !it.isEmpty }?.let { append("ranges=").append(it.encode()).append('\n') }
    }

    // The ranges known to be written: the persisted map, or [0, synced) from an older meta file
    fun doneRanges(): RangeMap = ranges?.copy() ?: RangeMap().also { m -> synced?.takeIf { it > 0 }?.let { m.add(0, it) } }

    companion object {
        private fun oneLine(text: String) = text.trim().replace('\n', ' ').replace('\r', ' ')

        fun decode(text: String?): RangeMeta? {
            if (text == null) return null
            val values = HashMap<String, String>()
            for (line in text.lines()) {
                val eq = line.indexOf('=')
                if (eq > 0) values.putIfAbsent(line.substring(0, eq).trim(), line.substring(eq + 1).trim())
            }
            val id = values["sha256"]?.takeIf { it.isNotEmpty() } ?: return null
            val size = values["size"]?.toLongOrNull() ?: return null
            val ranges = values["ranges"]?.let { RangeMap.decode(it) }
            return RangeMeta(
                id, size, values["etag"]?.takeIf { it.isNotEmpty() }, values["lastModified"]?.takeIf { it.isNotEmpty() },
                ranges, values["synced"]?.toLongOrNull()?.takeIf { it >= 0 },
            )
        }
    }
}
