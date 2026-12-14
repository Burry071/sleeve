package com.sleeve.app

import com.sleeve.app.download.engine.PlaylistStream
import com.sleeve.app.download.engine.YtDlpExtractor
import com.sleeve.app.download.model.DownloadPreferencesFactory
import com.sleeve.app.ui.page.downloadv2.configure.ResolveTaskKeys
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PlaylistStreamTest {
    private val url = "https://www.youtube.com/playlist?list=PL1"

    private fun row(i: Int) =
        """{"_type":"url","ie_key":"Youtube","id":"v$i","url":"https://www.youtube.com/watch?v=v$i",""" +
            """"title":"Song $i","duration":200,"playlist_index":$i,"playlist_title":"Mix",""" +
            """"playlist_uploader":"Someone","extractor_key":"YoutubeTab"}"""

    @Test
    fun `rows arrive one line at a time`() {
        val stream = PlaylistStream(url)
        assertTrue(stream.accept(row(1)))
        assertEquals(1, stream.snapshot().entries?.size)
        assertTrue(stream.accept(row(2)))
        val snap = stream.snapshot()
        assertEquals(listOf("Song 1", "Song 2"), snap.entries?.map { it.title })
        assertEquals("Mix", snap.title)
        assertEquals("Someone", snap.uploader)
        assertEquals("playlist", snap.type)
        assertEquals(url, snap.webpageUrl)
    }

    @Test
    fun `progress and warning lines are ignored`() {
        val stream = PlaylistStream(url)
        assertFalse(stream.accept("[youtube:tab] Downloading page 2"))
        assertFalse(stream.accept("WARNING: something"))
        assertFalse(stream.accept("{not json"))
        assertFalse(stream.accept(""))
        assertEquals(0, stream.size)
    }

    @Test
    fun `a single video line is kept as a video, not a row`() {
        val stream = PlaylistStream(url)
        assertFalse(stream.accept("""{"id":"v1","title":"One","webpage_url":"https://x/v1","playlist_index":null}"""))
        assertEquals(0, stream.size)
        assertNotNull(stream.video)
        assertEquals("One", stream.video?.title)
    }

    @Test
    fun `earlier snapshots do not change when more rows come in`() {
        val stream = PlaylistStream(url)
        stream.accept(row(1))
        val first = stream.snapshot()
        stream.accept(row(2))
        assertEquals(1, first.entries?.size)
        assertNull(PlaylistStream(url).video)
    }

    @Test
    fun `streaming request prints one json row per entry`() {
        val command =
            YtDlpExtractor.buildPlaylistOrVideoInfoRequest(
                    playlistURL = url,
                    preferences = DownloadPreferencesFactory.EMPTY,
                    customUserAgentEnabled = false,
                    applyCookies = { this },
                    streamRows = true,
                )
                .buildCommand()
        assertTrue(command.contains("-j"))
        assertTrue(command.contains("--flat-playlist"))
        assertFalse(command.contains("--dump-single-json"))
    }

    @Test
    fun `cancel kills the same process the listing runs under`() {
        val key = ResolveTaskKeys.fetchPlaylist(url)
        assertTrue(ResolveTaskKeys.isProcessBacked(key))
        val vm =
            File("src/main/java/com/sleeve/app/ui/page/downloadv2/configure/DownloadDialogViewModel.kt")
                .readText()
        assertTrue(vm.contains("processId = taskKey"))
        assertTrue(vm.contains("val taskKey = ResolveTaskKeys.fetchPlaylist(url)"))
        assertFalse(vm.contains("\"FetchPlaylist_\$"))
    }
}
