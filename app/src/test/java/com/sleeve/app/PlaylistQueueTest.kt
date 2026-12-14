package com.sleeve.app

import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.snapshots.SnapshotStateMap
import com.sleeve.app.download.BatchInfo
import com.sleeve.app.download.MatchCandidate
import com.sleeve.app.download.ProgressThrottle
import com.sleeve.app.download.Task
import com.sleeve.app.download.Task.DownloadState.Canceled
import com.sleeve.app.download.Task.DownloadState.Completed
import com.sleeve.app.download.Task.DownloadState.Idle
import com.sleeve.app.download.Task.RestartableAction
import com.sleeve.app.download.TaskFactory
import com.sleeve.app.download.TaskTransitions
import com.sleeve.app.download.DownloaderV2
import com.sleeve.app.download.batchNotificationKey
import com.sleeve.app.download.engine.browserSheetType
import com.sleeve.app.ghostengine.GhostEngine.SpotifyTrack
import com.sleeve.app.ui.page.downloadv2.INLINE_SONG_ROWS
import com.sleeve.app.ui.page.downloadv2.inlineSongWindow
import com.sleeve.app.util.DownloadType
import com.sleeve.app.util.DownloadUtil.DownloadPreferences
import com.sleeve.app.util.MetadataMatch
import com.sleeve.app.util.PlaylistEntry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PlaylistQueueTest {
    private val batch = BatchInfo("b1", "Finding Pakistani Songs", "Spotify")

    private fun song(i: Int) =
        Task(url = "metadata://Spotify/b1/" + i, preferences = DownloadPreferences.EMPTY, batch = batch)

    private fun state(download: Task.DownloadState) = Task.State(download, null, Task.ViewState())

    @Test
    fun `a video page grabbed in the browser opens on Video, a music site on Audio`() {
        assertEquals(DownloadType.Video, browserSheetType("https://m.youtube.com/watch?v=abc"))
        assertEquals(DownloadType.Video, browserSheetType("https://www.youtube.com/watch?v=abc"))
        assertEquals(DownloadType.Video, browserSheetType("https://vimeo.com/76979871"))
        assertEquals(DownloadType.Audio, browserSheetType("https://music.youtube.com/watch?v=abc"))
        assertEquals(DownloadType.Audio, browserSheetType("https://soundcloud.com/artist/song"))
        assertEquals(DownloadType.Audio, browserSheetType("https://artist.bandcamp.com/track/x"))
        assertEquals(DownloadType.Video, browserSheetType("not a url"))
    }

    @Test
    fun `the browser hands its type to the sheet`() {
        val entry = sourceOf("ui/page/AppEntry.kt")
        assertTrue(entry.contains("preferredType = browserSheetType(url)"))
    }

    @Test
    fun `catalogue art replaces the video thumbnail and blank keeps it`() {
        val view = Task.ViewState(thumbnailUrl = "https://i.ytimg.com/vi/x/hq.jpg")
        assertEquals("https://i.scdn.co/image/a", view.withCatalogCover("https://i.scdn.co/image/a").thumbnailUrl)
        assertEquals("https://i.ytimg.com/vi/x/hq.jpg", view.withCatalogCover("").thumbnailUrl)
    }

    @Test
    fun `a new playlist row already carries the album art it was listed with`() {
        val rows =
            TaskFactory.createMetadataTasks(
                provider = "Spotify",
                playlistTitle = "P",
                batchId = "b",
                tracks =
                    listOf(
                        Task.TypeInfo.MetadataTrack(title = "Lamhay", cover = "https://i.scdn.co/image/a"),
                        Task.TypeInfo.MetadataTrack(title = "No art"),
                    ),
                preferences = DownloadPreferences.EMPTY,
            )
        assertEquals("https://i.scdn.co/image/a", rows[0].state.viewState.thumbnailUrl)
        assertEquals(null, rows[1].state.viewState.thumbnailUrl)
    }

    @Test
    fun `progress is written at most every quarter second but the finish always lands`() {
        var now = 0L
        val throttle = ProgressThrottle(intervalMs = 250L, clock = { now })
        assertTrue(throttle.shouldEmit(0.01f))
        now = 100L
        assertFalse(throttle.shouldEmit(0.02f))
        now = 240L
        assertFalse(throttle.shouldEmit(0.03f))
        now = 260L
        assertTrue(throttle.shouldEmit(0.04f))
        now = 261L
        assertTrue(throttle.shouldEmit(1f))
    }

    @Test
    fun `every progress callback in the worker goes through the throttle`() {
        val worker = sourceOf("download/TaskWorker.kt")
        val callbacks = Regex("progressCallback = \\{").findAll(worker).count()
        assertTrue(callbacks >= 2)
        assertEquals(callbacks, Regex("preState is Running && throttle.shouldEmit\\(progress\\)").findAll(worker).count())
    }

    @Test
    fun `the card lists a few songs from the first one not done`() {
        val entries =
            (0 until 100).map { i ->
                song(i) to state(if (i < 40) Completed("/m/" + i + ".m4a") else Idle)
            }
        val window = inlineSongWindow(entries)
        assertEquals(INLINE_SONG_ROWS, window.size)
        assertEquals(entries[40].first, window.first().first)
        val allDone = entries.map { it.first to state(Completed("/x")) }
        assertEquals(allDone.takeLast(INLINE_SONG_ROWS), inlineSongWindow(allDone))
        val short = entries.take(3)
        assertEquals(short, inlineSongWindow(short))
    }

    @Test
    fun `a progress tick does not change what the playlist notification says`() {
        val running = Task.DownloadState.Running(taskId = "t", progress = 0.1f)
        val entries = listOf(song(0) to state(running), song(1) to state(Idle))
        val later = listOf(song(0) to state(running.copy(progress = 0.6f)), song(1) to state(Idle))
        assertEquals(batchNotificationKey(entries), batchNotificationKey(later))
        val finished = listOf(song(0) to state(Completed("/a")), song(1) to state(Idle))
        assertNotEquals(batchNotificationKey(entries), batchNotificationKey(finished))
    }

    @Test
    fun `playlist actions run off the tap's thread`() {
        val impl = sourceOf("download/DownloaderV2.kt")
        listOf("pauseBatch", "resumeBatch", "dismissBatch").forEach { name ->
            assertTrue(name, impl.contains("override fun " + name + "(batchId: String) {\n        scope.launch { super." + name + "(batchId) }"))
        }
    }

    @Test
    fun `a paused song is resumable and says paused, a canceled one does not`() {
        val paused = TaskTransitions.cancelTarget(Idle, paused = true) as Canceled
        assertTrue(paused.paused)
        assertTrue(paused.byUser)
        assertFalse((TaskTransitions.cancelTarget(Idle) as Canceled).paused)
        assertFalse(Canceled(action = RestartableAction.Download).paused)
        assertTrue(TaskTransitions.isLegal(paused, Idle))
    }

    @Test
    fun `pausing a playlist pauses each unfinished song and nothing else`() {
        val map = mutableStateMapOf<Task, Task.State>()
        map[song(0)] = state(Idle)
        map[song(1)] = state(Completed("/a"))
        map[song(2)] = state(Task.DownloadState.ReadyWithInfo)
        val paused = mutableListOf<Task>()
        val canceled = mutableListOf<Task>()
        val downloader =
            object : DownloaderV2 {
                override fun getTaskStateMap(): SnapshotStateMap<Task, Task.State> = map
                override fun cancel(task: Task): Boolean = canceled.add(task)
                override fun pause(task: Task): Boolean = paused.add(task)
                override fun restart(task: Task) {}
                override fun enqueue(task: Task) {}
                override fun enqueue(task: Task, state: Task.State) {}
                override fun remove(task: Task): Boolean = true
                override fun enqueueParts(task: Task, parts: List<MatchCandidate>): Int = 0
            }
        downloader.pauseBatch("b1")
        assertEquals(setOf(song(0), song(2)), paused.toSet())
        assertTrue(canceled.isEmpty())
    }

    @Test
    fun `the row pill and the card button say pause`() {
        val card = sourceOf("ui/page/downloadv2/VideoCardV2.kt")
        assertTrue(card.contains("if (downloadState.paused) R.string.status_paused else R.string.status_canceled"))
        val page = sourceOf("ui/page/downloadv2/DownloadPageV2.kt")
        assertTrue(page.contains("downloader.pauseBatch(batchId)"))
        assertFalse(page.contains("cancelBatch"))
    }

    @Test
    fun `a hyphen in an artist name is not an exclude operator`() {
        val track = SpotifyTrack(title = "Lamhay", artist = "Jal -The Band", album = "", durationMs = 325_000L)
        assertEquals("Jal The Band Lamhay audio", MetadataMatch.buildMetadataQuery(track))
        assertEquals("Jal The Band Lamhay", MetadataMatch.buildMusicQuery(track))
        assertEquals("Song - Live", MetadataMatch.searchTerms("Song - Live"))
        assertEquals("AC/DC +44 Thunder", MetadataMatch.searchTerms("AC/DC", "+44", "Thunder"))
    }

    @Test
    fun `songs search rows carry artist and length, with the page search as fallback`() {
        val json =
            """[{"id":"IN72OkyDohY","url":"https://www.youtube.com/watch?v=IN72OkyDohY","title":"Mera Bichraa Yaar",""" +
                """"uploader":"Strings","channel":"Strings","album":"Dhaani","duration":292}]"""
        var fallbackUsed = false
        val rows =
            MetadataMatch.musicSongEntries("Strings Mera Bichraa Yaar", { json }) {
                fallbackUsed = true
                emptyList()
            }
        assertFalse(fallbackUsed)
        assertEquals("Strings", rows.single().uploader)
        assertEquals(292.0, rows.single().duration)
        val fallback = listOf(PlaylistEntry(id = "x", url = "https://www.youtube.com/watch?v=x", title = "t"))
        assertEquals(fallback, MetadataMatch.musicSongEntries("q", { "[]" }) { fallback })
        assertEquals(fallback, MetadataMatch.musicSongEntries("q", { "not json" }) { fallback })
    }
}
