package com.sleeve.app

import com.sleeve.app.download.BatchGroup
import com.sleeve.app.download.BatchInfo
import com.sleeve.app.download.Task
import com.sleeve.app.ui.page.downloadv2.activePlaylistGroups
import com.sleeve.app.ui.page.downloadv2.playlistCover
import com.sleeve.app.util.DownloadUtil
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PlaylistDetailTest {
    private fun entry(url: String, state: Task.DownloadState, thumb: String? = null) =
        Task(url = url, preferences = DownloadUtil.DownloadPreferences.EMPTY) to
            Task.State(state, null, Task.ViewState(thumbnailUrl = thumb))

    @Test
    fun `the cover is the first song that has a thumbnail`() {
        val entries =
            listOf(
                entry("a", Task.DownloadState.Idle, null),
                entry("b", Task.DownloadState.Idle, " "),
                entry("c", Task.DownloadState.Idle, "https://img/c.jpg"),
            )
        assertEquals("https://img/c.jpg", playlistCover(entries))
        assertNull(playlistCover(emptyList()))
    }

    @Test
    fun `only playlists with songs still to do get a compact card in active`() {
        val running =
            BatchGroup(BatchInfo("b1", "Mix", "spotify"), listOf(entry("a", Task.DownloadState.Idle)))
        val finished =
            BatchGroup(
                BatchInfo("b2", "Old", "spotify"),
                listOf(entry("b", Task.DownloadState.Completed("/x/b.mp3"))),
            )
        assertEquals(listOf("b1"), activePlaylistGroups(listOf(running, finished)).map { it.batch.id })
        val page = downloadsPageSource()
        assertTrue(page.contains("activePlaylistGroups(playlists)"))
        assertTrue(page.contains("PlaylistDetailPage("))
        assertTrue(page.contains("onOpen = { openPlaylistId = group.batch.id }"))
        assertEquals(emptyList<BatchGroup>(), activePlaylistGroups(emptyList()))
    }
}
