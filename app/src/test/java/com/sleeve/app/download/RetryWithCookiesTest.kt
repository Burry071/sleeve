package com.sleeve.app.download

import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.snapshots.SnapshotStateMap
import com.sleeve.app.util.DownloadUtil.DownloadPreferences
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RetryWithCookiesTest {

    @Test
    fun `withCookiesEnabled enables cookies and keeps id url and batch`() {
        val batch = BatchInfo(id = "batch-1", title = "Playlist", provider = "youtube")
        val task =
            Task(
                url = "https://example.com/watch?v=1",
                preferences = DownloadPreferences.EMPTY.copy(cookies = false),
                batch = batch,
                id = "task-1",
            )

        val retry = withCookiesEnabled(task)

        assertTrue(retry.preferences.cookies)
        assertFalse(task.preferences.cookies)
        assertEquals(task.id, retry.id)
        assertEquals(task.url, retry.url)
        assertEquals(task.batch, retry.batch)
        assertEquals(task.type, retry.type)
        assertEquals(task.origin, retry.origin)
    }

    @Test
    fun `default retryWithCookies calls restart`() {
        val restarted = mutableListOf<Task>()
        val downloader =
            object : DownloaderV2 {
                override fun getTaskStateMap(): SnapshotStateMap<Task, Task.State> =
                    mutableStateMapOf()
                override fun cancel(task: Task): Boolean = false
                override fun restart(task: Task) {
                    restarted.add(task)
                }
                override fun enqueue(task: Task) {}
                override fun enqueue(task: Task, state: Task.State) {}
                override fun remove(task: Task): Boolean = false
            }
        val task = Task(url = "https://example.com", preferences = DownloadPreferences.EMPTY)

        assertTrue(downloader.retryWithCookies(task))
        assertEquals(listOf(task), restarted)
    }
}
