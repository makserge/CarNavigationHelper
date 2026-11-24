package com.smsoft.carnavigationhelper.data.database

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class TrackNamesTest {
    private val file = "10 - The Officer - Take Me In Your Heart (Salvatore Battiato Freestyle Radio Mix).mp3"

    @Test
    fun anUntaggedFileIsSplitIntoArtistAndTitle() {
        val s = TrackNames.resolve(file, null, file)
        assertEquals("The Officer", s.artist)
        assertEquals("Take Me In Your Heart (Salvatore Battiato Freestyle Radio Mix)", s.title)
    }

    @Test
    fun trackNumberStyles() {
        assertEquals("Artist", TrackNames.resolve("01. Artist - Song.flac", null, "01. Artist - Song.flac").artist)
        assertEquals("Song", TrackNames.resolve("01. Artist - Song.flac", null, "01. Artist - Song.flac").title)
        assertEquals("Song", TrackNames.resolve("1-05 Artist - Song.mp3", null, "1-05 Artist - Song.mp3").title)
        assertEquals("Artist", TrackNames.resolve("Artist - Song.m4a", "", "Artist - Song.m4a").artist)
    }

    @Test
    fun aNameWithoutSeparatorKeepsOnlyTheTitleWithoutExtension() {
        val s = TrackNames.resolve("Song.mp3", null, "Song.mp3")
        assertNull(s.artist)
        assertEquals("Song", s.title)
        // A number without a separator may belong to the title ("99 Luftballons"): it is kept
        assertEquals("99 Luftballons", TrackNames.resolve("99 Luftballons.mp3", null, "99 Luftballons.mp3").title)
    }

    @Test
    fun aRealArtistTagIsKeptAndATitleThatIsTheFileNameIsCleaned() {
        val s = TrackNames.resolve(file, "Tagged Artist", file)
        assertEquals("Tagged Artist", s.artist)
        assertEquals("The Officer - Take Me In Your Heart (Salvatore Battiato Freestyle Radio Mix)", s.title)
    }

    @Test
    fun realTagsAreNeverRewritten() {
        val s = TrackNames.resolve("Take Me In Your Heart - Radio Mix", null, file)
        assertNull(s.artist)
        assertEquals("Take Me In Your Heart - Radio Mix", s.title)
        val t = TrackNames.resolve("Title", "Artist", file)
        assertEquals("Artist", t.artist)
        assertEquals("Title", t.title)
    }

    @Test
    fun unknownPlaceholderAndEmptyNames() {
        assertNull(TrackNames.resolve("Song", "<unknown>", "Song.mp3").artist)
        assertEquals("Song", TrackNames.resolve(null, null, "Song.mp3").title)
        // Nothing usable in the name: never an empty title
        assertEquals("- .mp3".replace(".mp3", "").trim().ifEmpty { "-" }.isNotEmpty(), TrackNames.resolve("- .mp3", null, "- .mp3").title.isNotEmpty())
    }
}
