package com.sleeve.app

import com.sleeve.app.download.engine.PlaylistUrlException
import com.sleeve.app.download.engine.decodeVideoInfo
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PlaylistResultDownloadTest {
    private val twoEntries =
        """{"_type":"playlist","id":"post1","title":"Two clips","webpage_url":"https://x.com/a/status/1",
           "entries":[{"id":"v1","title":"one","url":"https://video/1.mp4"},
                      {"id":"v2","title":"two","url":"https://video/2.mp4"}]}"""

    @Test
    fun `a two-entry result decodes on the download path`() {
        // TaskWorker, share and quick download call without rejectPlaylist, as on main.
        val info = decodeVideoInfo(twoEntries, rejectPlaylist = false)
        assertEquals("post1", info.id)
        assertEquals("Two clips", info.title)
    }

    @Test
    fun `only the configure sheet turns a playlist into the picker`() {
        val thrown = runCatching { decodeVideoInfo(twoEntries, rejectPlaylist = true) }.exceptionOrNull()
        assertTrue(thrown is PlaylistUrlException)
    }

    @Test
    fun `a single video decodes either way`() {
        val one = """{"id":"v1","title":"one","url":"https://video/1.mp4"}"""
        assertEquals("v1", decodeVideoInfo(one, rejectPlaylist = true).id)
    }
}
