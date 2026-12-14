package com.sleeve.app

import com.sleeve.app.download.BatchInfo
import com.sleeve.app.download.Task
import com.sleeve.app.download.Task.DownloadState.Completed
import com.sleeve.app.download.Task.DownloadState.Idle
import com.sleeve.app.download.TaskKind
import com.sleeve.app.download.engine.DirectMedia
import com.sleeve.app.ghostengine.GhostEngine.GalleryItem
import com.sleeve.app.ui.page.downloadv2.GALLERY_BATCH_PROVIDER
import com.sleeve.app.ui.page.downloadv2.contentCounts
import com.sleeve.app.ui.page.downloadv2.galleryGroups
import com.sleeve.app.ui.page.downloadv2.mediaPlaceholderIcon
import com.sleeve.app.ui.page.downloadv2.meteredParkedIds
import com.sleeve.app.util.DownloadUtil
import com.sleeve.app.util.DownloadUtil.DownloadPreferences
import com.sleeve.app.util.SleeveQuickDownload
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.AudioFile
import androidx.compose.material.icons.rounded.Image
import androidx.compose.material.icons.rounded.Movie
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class GalleryAlbumTest {
    private fun task(url: String, audio: Boolean = false, batch: BatchInfo? = null) =
        Task(url = url, preferences = DownloadPreferences.EMPTY.copy(extractAudio = audio), batch = batch)

    private fun done(path: String) =
        Task.State(Completed(path), null, Task.ViewState(title = "x"))

    private fun idle() = Task.State(Idle, null, Task.ViewState())

    @Test
    fun `an album of several pictures becomes one group`() {
        val batch = SleeveQuickDownload.albumBatch("gallery:imgur", 30, "id-1")!!
        assertEquals("Imgur album", batch.title)
        assertEquals(GALLERY_BATCH_PROVIDER, batch.provider)
        assertEquals("id-1", batch.id)
    }

    @Test
    fun `a single picture or a page sniff stays a plain task`() {
        assertNull(SleeveQuickDownload.albumBatch("gallery:imgur", 1, "id"))
        assertNull(SleeveQuickDownload.albumBatch("sniff", 12, "id"))
        assertNull(SleeveQuickDownload.albumBatch("instagram-embed", 4, "id"))
    }

    @Test
    fun `the pictures tab lists albums and leaves playlists to their own tab`() {
        val album = BatchInfo("a", "Imgur album", GALLERY_BATCH_PROVIDER)
        val playlist = BatchInfo("p", "Mix", "Spotify")
        val groups =
            listOf(album, playlist).map {
                com.sleeve.app.download.BatchGroup(it, listOf(task("https://x/"+it.id+".jpg", batch = it) to idle()))
            }
        assertEquals(listOf("a"), galleryGroups(groups).map { it.batch.id })
    }

    @Test
    fun `the header counts images as images, videos as videos`() {
        val entries =
            linkedMapOf(
                task("https://i.imgur.com/a.jpg") to idle(),
                task("https://i.imgur.com/b.png") to idle(),
                task("https://i.imgur.com/c.mp4") to idle(),
                task("https://i.imgur.com/d.gifv") to idle(),
                task("https://x/e", audio = true) to idle(),
            )
        val counts = contentCounts(entries)
        assertEquals(2, counts.image)
        assertEquals(2, counts.video)
        assertEquals(1, counts.audio)
    }

    @Test
    fun `an imgur mp4 or gifv is a video and a jpg is an image`() {
        assertTrue(TaskKind.isImage(task("https://i.imgur.com/a.jpg"), idle()))
        assertTrue(!TaskKind.isImage(task("https://i.imgur.com/a.mp4"), idle()))
        assertTrue(!TaskKind.isImage(task("https://i.imgur.com/a.gifv"), idle()))
    }

    @Test
    fun `the placeholder icon follows the kind`() {
        assertSame(Icons.Rounded.Image, mediaPlaceholderIcon(isAudio = false, isImage = true))
        assertSame(Icons.Rounded.Movie, mediaPlaceholderIcon(isAudio = false, isImage = false))
        assertSame(Icons.Rounded.AudioFile, mediaPlaceholderIcon(isAudio = true, isImage = true))
    }

    @Test
    fun `a finished picture is its own thumbnail`() {
        val t = task("https://i.imgur.com/a.jpg")
        assertEquals("/sdcard/Pictures/a.jpg", TaskKind.cardViewState(t, done("/sdcard/Pictures/a.jpg")).thumbnailUrl)
        assertNull(TaskKind.cardViewState(t, idle()).thumbnailUrl)
        val video = task("https://i.imgur.com/a.mp4")
        assertNull(TaskKind.cardViewState(video, done("/sdcard/Movies/a.mp4")).thumbnailUrl)
    }

    @Test
    fun `waiting items are found once for the single banner`() {
        val a = task("https://x/a.jpg")
        val b = task("https://x/b.jpg")
        val c = task("https://x/c.jpg")
        val ids = meteredParkedIds(linkedMapOf(a to idle(), b to idle(), c to done("/x/c.jpg"))) { t, s ->
            s.downloadState is Idle
        }
        assertEquals(setOf(a.id, b.id), ids)
        assertTrue(meteredParkedIds(emptyMap()) { _, _ -> true }.isEmpty())
    }

    @Test
    fun `gallery items skip the size probe and keep their file name`() {
        val gallery = DownloadPreferences.EMPTY.copy(galleryDirect = true)
        assertEquals(0L, DownloadUtil.directLengthProbe(gallery))
        assertNull(DownloadUtil.directLengthProbe(DownloadPreferences.EMPTY))
        val item = GalleryItem("https://i.imgur.com/AbC123.jpg", "AbC123.jpg", "https://imgur.com/", "imgur")
        val prefs = SleeveQuickDownload.applyDirectPreferences(DownloadPreferences.EMPTY, item)
        assertEquals("https://imgur.com/", prefs.referer)
        assertTrue(prefs.galleryDirect)
        val result =
            DirectMedia.resolveDirectVideoInfo(
                url = item.url,
                title = prefs.newTitle,
                contentLength = DownloadUtil.directLengthProbe(prefs),
                isAllowedInitialUrl = { true },
            )
        val info = (result as DirectMedia.DirectInfoResult.Ready).info
        assertEquals("AbC123.jpg", info.filename)
        assertNotNull(info.requestedFormats)
    }

    @Test
    fun `rows no longer carry their own Download anyway and the list has one banner`() {
        val rows = sourceOf("ui/page/downloadv2/DownloadPageTaskUi.kt")
        assertTrue(!rows.contains("R.string.download_anyway"))
        assertTrue(!rows.contains("UiAction.AllowMetered("))
        val page = downloadsPageSource()
        assertTrue(page.contains("MeteredBanner("))
        assertEquals(1, Regex("MeteredBanner\\(").findAll(page).count())
    }

    @Test
    fun `every metered check goes through the vpn aware one`() {
        val root = java.io.File("src/main/java/com/sleeve/app")
        val offenders =
            root.walkTopDown()
                .filter { it.isFile && it.extension == "kt" && it.name != "NetworkPolicy.kt" }
                .filter { it.readText().contains("isActiveNetworkMetered") }
                .map { it.name }
                .toList()
        assertEquals(emptyList<String>(), offenders)
    }

    @Test
    fun `the speed chip keeps its name`() {
        val chip = sourceOf("ui/page/downloadv2/LiveTransferTelemetry.kt")
        assertTrue(chip.contains("Ghost"))
    }
}
