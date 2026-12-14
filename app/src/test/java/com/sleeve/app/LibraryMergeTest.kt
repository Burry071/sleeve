package com.sleeve.app

import com.sleeve.app.database.objects.DownloadedVideoInfo
import com.sleeve.app.download.Task
import com.sleeve.app.ui.page.downloadv2.earlierDownloads
import com.sleeve.app.util.DownloadUtil
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LibraryMergeTest {
    private fun info(id: Int, url: String) =
        DownloadedVideoInfo(id, "t$id", "a", url, "", "/sdcard/Download/t$id.mp4")

    private fun task(url: String) = Task(url = url, preferences = DownloadUtil.DownloadPreferences.EMPTY)

    private val history =
        listOf(
            info(1, "https://x/1"),
            info(2, "https://x/2"),
            info(3, ""),
            info(4, "https://x/4"),
            info(5, "https://x/5"),
        )

    @Test
    fun `every saved download shows in done, as a task card or a history row`() {
        val tasks = listOf(task("https://x/2"), task("https://x/5"))
        val rows = earlierDownloads(history, tasks)
        val shown = rows.map { it.videoUrl }.toSet() + tasks.map { it.url }
        history.forEach { assertTrue(it.videoUrl in shown || it.videoUrl.isBlank()) }
        assertTrue(rows.any { it.id == 3 })
        assertEquals(listOf(4, 3, 1), rows.map { it.id })
    }

    @Test
    fun `with no tasks the whole history is listed, newest first`() {
        assertEquals(listOf(5, 4, 3, 2, 1), earlierDownloads(history, emptyList()).map { it.id })
    }

    @Test
    fun `library is no longer a second destination`() {
        val drawer = File("src/main/java/com/sleeve/app/ui/page/NavigationDrawer.kt").readText()
        assertFalse(drawer.contains("Route.DOWNLOADS"))
        assertFalse(drawer.contains("R.string.nav_library"))
    }

    @Test
    fun `the full history view stays reachable from done`() {
        val entry = File("src/main/java/com/sleeve/app/ui/page/AppEntry.kt").readText()
        assertTrue(entry.contains("animatedComposable(Route.DOWNLOADS)"))
        assertTrue(entry.contains("navController.navigate(Route.DOWNLOADS)"))
        val page = File("src/main/java/com/sleeve/app/ui/page/downloadv2/DownloadPageV2.kt").readText()
        assertTrue(page.contains("historyViewModel.history"))
        val history = File("src/main/java/com/sleeve/app/ui/page/downloadv2/DownloadHistoryViewModel.kt").readText()
        assertTrue(history.contains("DatabaseUtil.getDownloadHistoryFlow()"))
        assertFalse(history.contains("DatabaseUtil.delete"))
        assertFalse(page.contains("deleteDownloadHistory"))
        assertFalse(page.contains("DatabaseUtil.delete"))
    }
}
