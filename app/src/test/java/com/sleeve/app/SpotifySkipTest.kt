package com.sleeve.app

import com.sleeve.app.download.MatchPhase
import com.sleeve.app.download.MatchResult
import com.sleeve.app.download.Task
import com.sleeve.app.download.phase
import com.sleeve.app.ghostengine.GhostEngine
import com.sleeve.app.ui.page.downloadv2.matchBadgeRes
import com.sleeve.app.util.DownloadUtil
import com.sleeve.app.util.MetadataMatch
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SpotifySkipTest {
    private val song =
        Task.TypeInfo.MetadataTrack(
            provider = "spotify",
            title = "Song",
            artist = "Artist",
            durationMs = 200_000,
            isrc = "USRC17607839",
        )

    @Test
    fun `an unmatched song is skipped, held and never downloaded`() {
        val resolution = MetadataMatch.noSourceResolution(song, "no exact match", skipped = true)
        assertTrue(resolution.match.skipped)
        assertTrue(resolution.match.held)
        assertEquals(MatchPhase.Held, resolution.match.phase)
    }

    @Test
    fun `a skipped song says why in amber badge text`() {
        assertEquals(R.string.match_skipped_badge, matchBadgeRes(MatchPhase.Held, skipped = true))
        assertEquals(R.string.match_held_badge, matchBadgeRes(MatchPhase.Held, skipped = false))
        assertEquals(R.string.match_pending, matchBadgeRes(MatchPhase.SwapPending, skipped = false))
    }

    @Test
    fun `the skipped label reads exactly as designed`() {
        val strings = File("src/main/res/values/strings.xml").readText()
        assertTrue(strings.contains("<string name=\"match_skipped_badge\">Skipped · no exact match</string>"))
    }

    @Test
    fun `isrc is identity data and never becomes a search term`() {
        val track =
            GhostEngine.SpotifyTrack(
                title = song.title,
                artist = song.artist,
                album = song.album,
                durationMs = song.durationMs,
                isrc = song.isrc,
            )
        assertFalse(MetadataMatch.buildMusicQuery(track).contains(song.isrc))
        assertFalse(MetadataMatch.buildMetadataQuery(track, song.provider).contains(song.isrc))
    }

    @Test
    fun `songs search uses the youtube music songs section`() {
        val url = MetadataMatch.musicSongsUrl("a & b")
        assertTrue(url.startsWith("https://music.youtube.com/search?q=a%20%26%20b"))
        assertTrue(url.endsWith("#songs"))
    }

    @Test
    fun `saved matches and tasks from older versions still decode`() {
        val match = DownloadUtil.jsonFormat.decodeFromString<MatchResult>("""{"held":true}""")
        assertFalse(match.skipped)
        val track =
            DownloadUtil.jsonFormat.decodeFromString<Task.TypeInfo.MetadataTrack>(
                """{"title":"Old","artist":"A"}"""
            )
        assertEquals("", track.isrc)
    }

    @Test
    fun `the catalogue isrc reaches the task`() {
        val vm =
            File("src/main/java/com/sleeve/app/ui/page/downloadv2/configure/DownloadDialogViewModel.kt")
                .readText()
        assertTrue(vm.contains("isrc = track.isrc"))
    }
}
