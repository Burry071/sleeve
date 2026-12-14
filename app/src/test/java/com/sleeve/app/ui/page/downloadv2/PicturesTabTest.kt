package com.sleeve.app.ui.page.downloadv2

import com.sleeve.app.download.BatchInfo
import com.sleeve.app.download.Task
import com.sleeve.app.download.Task.DownloadState.Completed
import com.sleeve.app.ui.page.downloadv2.configure.galleryCandidateUrl
import com.sleeve.app.ui.page.downloadv2.configure.galleryMissFallsBackToVideo
import com.sleeve.app.ui.page.downloadv2.configure.isDirectImageUrl
import com.sleeve.app.ui.page.downloadv2.configure.picturesPasteAction
import com.sleeve.app.util.DownloadUtil
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PicturesTabTest {
    private fun entry(gallery: Boolean, batch: BatchInfo? = null): Pair<Task, Task.State> {
        val task =
            Task(
                url = "https://example.com/" + gallery,
                preferences = DownloadUtil.DownloadPreferences.EMPTY.copy(galleryDirect = gallery),
                batch = batch,
            )
        return task to Task.State(Completed("/tmp/a.jpg"), null, Task.ViewState())
    }

    @Test
    fun `pictures tab lists picture downloads only`() {
        assertTrue(Filter.Pictures.predict(entry(gallery = true)))
        assertFalse(Filter.Pictures.predict(entry(gallery = false)))
        // Everything still shows in All.
        assertTrue(Filter.All.predict(entry(gallery = true)))
    }

    @Test
    fun `empty pictures tab offers the picture paste`() {
        assertEquals(
            EmptyStateKind.PICTURES_EMPTY,
            resolveEmptyState(Filter.Pictures, filteredEmpty = true, hasAnySingleTasks = true, hasPlaylists = false),
        )
        assertNull(
            resolveEmptyState(Filter.Pictures, filteredEmpty = false, hasAnySingleTasks = true, hasPlaylists = false)
        )
    }

    @Test
    fun `paste from pictures sends the clipboard link to the picture resolver`() {
        val action = picturesPasteAction("look at this https://www.pinterest.com/pin/123/ nice")
        assertTrue(action.pictures)
        assertEquals(listOf("https://www.pinterest.com/pin/123/"), action.urlList)
        val nothing = picturesPasteAction("no link here")
        assertFalse(nothing.pictures)
        assertNull(nothing.urlList)
        assertFalse(picturesPasteAction(null).pictures)
    }

    @Test
    fun `direct image links are spotted by the name alone`() {
        assertTrue(isDirectImageUrl("https://i.example.com/a/b/photo.JPG"))
        assertTrue(isDirectImageUrl("https://cdn.example.com/x.webp?w=800#top"))
        assertFalse(isDirectImageUrl("https://www.youtube.com/watch?v=abc"))
        assertFalse(isDirectImageUrl("https://example.com/page?file=a.jpg"))
        assertFalse(isDirectImageUrl("https://example.jpg"))
        assertFalse(isDirectImageUrl("ftp://example.com/a.png"))
    }

    @Test
    fun `video links never touch the picture path`() {
        assertFalse(isDirectImageUrl("https://youtu.be/abc"))
        assertNull(galleryCandidateUrl(listOf("https://www.youtube.com/watch?v=abc")))
        val vm =
            File("src/main/java/com/sleeve/app/ui/page/downloadv2/configure/DownloadDialogViewModel.kt").readText()
        val show = vm.substringAfter("private fun showDialog(").substringBefore("private fun probeGalleryOrConfigure(")
        // The only picture check before the gallery probe is a string check, no engine call.
        val beforeProbe = show.substringBefore("galleryCandidateUrl(urlList)")
        assertFalse(beforeProbe.contains("GhostEngine"))
        assertFalse(beforeProbe.contains("GalleryBridge"))
    }

    @Test
    fun `pictures is the last stop on the tab axis`() {
        assertEquals(FILTER_DISPLAY_ORDER.size, tabAxisIndex(Filter.Pictures))
        assertEquals(0, tabAxisIndex(Filter.All))
    }

    @Test
    fun `a video post with no pictures goes to the video sheet, a login wall does not`() {
        val known = { _: String -> true }
        val unknown = { _: String -> false }
        val post = "https://x.com/someone/status/123"
        assertTrue(galleryMissFallsBackToVideo(post, "no media found on this page", known))
        assertTrue(galleryMissFallsBackToVideo(post, "", known))
        assertFalse(galleryMissFallsBackToVideo(post, "HTTP Error 401: login required", known))
        assertFalse(galleryMissFallsBackToVideo("https://blog.example/post", "no media found on this page", unknown))
    }
}
