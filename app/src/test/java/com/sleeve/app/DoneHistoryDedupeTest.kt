package com.sleeve.app

import com.sleeve.app.database.objects.DownloadedVideoInfo
import com.sleeve.app.download.BatchInfo
import com.sleeve.app.download.Task
import com.sleeve.app.ui.page.downloadv2.earlierDownloads
import com.sleeve.app.util.DownloadUtil
import org.junit.Assert.assertEquals
import org.junit.Test

class DoneHistoryDedupeTest {
    private fun state(s: Task.DownloadState) = Task.State(s, null, Task.ViewState())

    @Test
    fun `a share link and the saved watch link are the same download`() {
        val shared = Task(url = "https://youtu.be/abc?si=x", preferences = DownloadUtil.DownloadPreferences.EMPTY)
        val row = DownloadedVideoInfo(9, "t", "a", "https://www.youtube.com/watch?v=abc", "", "/sdcard/Download/t1.mp4")
        val queue = mapOf(shared to state(Task.DownloadState.Completed("/sdcard/Download/t1.mp4")))
        assertEquals(emptyList<DownloadedVideoInfo>(), earlierDownloads(listOf(row), queue, queue.keys))
    }

    @Test
    fun `playlist songs stay under their playlist`() {
        val song =
            Task(
                url = "https://www.youtube.com/watch?v=song",
                preferences = DownloadUtil.DownloadPreferences.EMPTY,
                batch = BatchInfo(id = "b1", title = "Mix", provider = "spotify"),
            )
        val row = DownloadedVideoInfo(7, "song", "a", "https://music.youtube.com/watch?v=song", "", "/music/Mix/01 song.m4a")
        val other = DownloadedVideoInfo(8, "other", "a", "https://x/8", "", "/sdcard/Download/other.mp4")
        val queue = mapOf(song to state(Task.DownloadState.Completed("/music/Mix/01 song.m4a")))
        // Batch songs never get a Done card, yet their history row is hidden too.
        assertEquals(listOf(8), earlierDownloads(listOf(row, other), queue, emptyList()).map { it.id })
    }

    @Test
    fun `a finished task with a different file keeps the older row`() {
        val task = Task(url = "https://x/1", preferences = DownloadUtil.DownloadPreferences.EMPTY)
        val older = DownloadedVideoInfo(3, "t", "a", "https://y/old", "", "/sdcard/Download/old.mp4")
        val queue = mapOf(task to state(Task.DownloadState.Completed("/sdcard/Download/new.mp4")))
        assertEquals(listOf(3), earlierDownloads(listOf(older), queue, queue.keys).map { it.id })
    }
}
