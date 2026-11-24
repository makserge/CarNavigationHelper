package com.smsoft.carnavigationhelper.data.database

/**
 * Artist and title for a song whose file has no tags (pure, unit-tested). Such a song is stored with its file name as
 * the title and no artist, e.g. "10 - The Officer - Take Me In Your Heart (Radio Mix).mp3". The name is read as
 * "[track number] - Artist - Title[.extension]".
 */
object TrackNames {
    data class Shown(val artist: String?, val title: String)

    private val EXTENSION = Regex("""\.(mp3|flac|m4a|aac|ogg|opus|wav|wma|aiff?|ape|mp2|mka)$""", RegexOption.IGNORE_CASE)
    private val TRACK_NUMBER = Regex("""^\s*(?:\d{1,3}\s*[-._)]\s*)+""")
    private const val SEPARATOR = " - "

    /**
     * The artist and title to show. Real tags win: an artist tag is kept as it is, a title tag is kept unless it is
     * only the file name. Without an artist the file name is split at the first " - " (after a leading track number).
     */
    fun resolve(title: String?, artist: String?, fileName: String): Shown {
        val tagArtist = artist?.trim()?.takeIf { it.isNotEmpty() && !it.equals("<unknown>", ignoreCase = true) }
        val rawTitle = title?.trim().orEmpty()
        val titleIsFileName = rawTitle.isEmpty() || rawTitle == fileName.trim() || EXTENSION.containsMatchIn(rawTitle)
        if (!titleIsFileName) return Shown(tagArtist, rawTitle)
        val base = clean(rawTitle.ifEmpty { fileName })
        if (tagArtist != null) return Shown(tagArtist, base)
        val cut = base.indexOf(SEPARATOR)
        if (cut <= 0 || cut + SEPARATOR.length >= base.length) return Shown(null, base)
        val a = base.substring(0, cut).trim()
        val t = base.substring(cut + SEPARATOR.length).trim()
        return if (a.isEmpty() || t.isEmpty()) Shown(null, base) else Shown(a, t)
    }

    // The file name without extension and without a leading track number; never empty
    private fun clean(name: String): String {
        val noExt = name.trim().replace(EXTENSION, "")
        val noNumber = noExt.replace(TRACK_NUMBER, "").trim()
        return noNumber.ifEmpty { noExt.ifEmpty { name.trim() } }
    }
}
