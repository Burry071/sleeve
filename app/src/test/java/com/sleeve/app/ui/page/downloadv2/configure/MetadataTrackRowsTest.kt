package com.sleeve.app.ui.page.downloadv2.configure

import com.sleeve.app.ghostengine.GhostEngine.SpotifyTrack
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MetadataTrackRowsTest {
    private fun track(
        title: String = "Song",
        artist: String = "Artist",
        durationMs: Long = 180_000L,
        authors: String = "",
    ) = SpotifyTrack(title = title, artist = artist, album = "Album", durationMs = durationMs, authors = authors)

    @Test
    fun `a blank row with no duration is unresolvable`() {
        assertTrue(track(title = "", artist = "", durationMs = 0).isUnresolvable())
        assertTrue(track(title = "  ", artist = "Artist", durationMs = 0).isUnresolvable())
        assertTrue(track(title = "Song", artist = "", durationMs = 0).isUnresolvable())
    }

    @Test
    fun `a row that names the song stays selectable`() {
        assertFalse(track().isUnresolvable())
        // A known length rescues a sparse row; an unknown length alone does not condemn a named one.
        assertFalse(track(title = "", artist = "", durationMs = 1_000).isUnresolvable())
        assertFalse(track(durationMs = 0).isUnresolvable())
        // Audiobooks carry the narrator in `authors`, not `artist`.
        assertFalse(track(artist = "", authors = "Narrator", durationMs = 0).isUnresolvable())
    }

    @Test
    fun `partition drops unresolvable rows and reports how many`() {
        val good = track(title = "A")
        val alsoGood = track(title = "B")
        val (usable, skipped) =
            partitionSelectableTracks(
                listOf(good, track(title = "", artist = "", durationMs = 0), alsoGood, track(title = "", durationMs = 0))
            )

        assertEquals(listOf(good, alsoGood), usable)
        assertEquals(2, skipped)
    }

    @Test
    fun `a clean list passes through untouched`() {
        val tracks = listOf(track(title = "A"), track(title = "B"))
        assertEquals(tracks to 0, partitionSelectableTracks(tracks))
    }

    @Test
    fun `duplicated artist tokens collapse to each name once`() {
        assertEquals(
            "Atif Aslam, Pritam",
            displayArtists("Atif Aslam & Pritam, Atif Aslam, Pritam"),
        )
        assertEquals("A, B", displayArtists("A, B, a, b"))
    }

    @Test
    fun `an ampersand inside one act's name is left alone`() {
        assertEquals("Simon & Garfunkel", displayArtists("Simon & Garfunkel"))
        assertEquals("Earth, Wind & Fire", displayArtists("Earth, Wind & Fire"))
        assertEquals("Single Artist", displayArtists("  Single Artist "))
        assertEquals("", displayArtists(""))
    }

    @Test
    fun `track count header shows the catalogue total and the capped range`() {
        assertEquals("150 tracks", metadataTrackCountLabel(150, 150, false))
        assertEquals("150 tracks", metadataTrackCountLabel(1, 150, false))
        assertEquals("Showing 100 of 150", metadataTrackCountLabel(100, 150, true))
        assertEquals("1 track", metadataTrackCountLabel(1, 1, false))
    }
}
