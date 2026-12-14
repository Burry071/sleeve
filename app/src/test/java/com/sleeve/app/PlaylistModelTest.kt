package com.sleeve.app

import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.snapshots.SnapshotStateMap
import com.sleeve.app.download.DownloaderV2
import com.sleeve.app.download.ListSplitter
import com.sleeve.app.download.Task
import com.sleeve.app.download.TaskFactory
import com.sleeve.app.download.TaskStore
import com.sleeve.app.download.engine.PageIdentity
import com.sleeve.app.download.engine.YtDlpExtractor
import com.sleeve.app.download.listItem
import com.sleeve.app.ui.page.downloadv2.configure.DownloadDialogViewModel
import com.sleeve.app.ui.page.downloadv2.configure.DownloadDialogViewModel.Action
import com.sleeve.app.ui.page.downloadv2.configure.DownloadDialogViewModel.SelectionState
import com.sleeve.app.ui.page.downloadv2.configure.playlistActionFor
import com.sleeve.app.ui.page.downloadv2.configure.resolvesBeforeQueue
import com.sleeve.app.util.DownloadUtil.DownloadPreferences
import com.sleeve.app.util.PlaylistEntry
import com.sleeve.app.util.PlaylistResult
import com.sleeve.app.util.VideoInfo
import com.sleeve.app.util.YoutubeDLInfo
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * Whether a link is one item or a list is yt-dlp's answer; Audio and Video only pick the
 * format. Drives the real ViewModel through the sheet's actions.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class PlaylistModelTest {

    private class RecordingDownloader : DownloaderV2 {
        val queued = CopyOnWriteArrayList<Pair<Task, Task.State?>>()

        override fun getTaskStateMap(): SnapshotStateMap<Task, Task.State> = mutableStateMapOf()

        override fun cancel(task: Task): Boolean = false

        override fun restart(task: Task) {}

        override fun enqueue(task: Task) {
            queued.add(task to null)
        }

        override fun enqueue(task: Task, state: Task.State) {
            queued.add(task to state)
        }

        override fun remove(task: Task): Boolean = false
    }

    private data class ListCall(val url: String, val noPlaylist: Boolean)

    private val ytmList = "https://music.youtube.com/playlist?list=PLQW1wwKy-bnFxiu-NbwQJrfcmZMmASDPX"
    private val watchInList = "https://www.youtube.com/watch?v=ZXtsN7G28Xw&list=PLQW1wwKy-bnFxiu-NbwQJrfcmZMmASDPX"
    private val audio = DownloadPreferences.EMPTY.copy(extractAudio = true)
    private val video = DownloadPreferences.EMPTY.copy(extractAudio = false)

    private fun entries(n: Int, host: String = "music.youtube.com") =
        (1..n).map { i ->
            PlaylistEntry(type = "url", id = "id$i", url = "https://$host/watch?v=id$i", title = "Song $i")
        }

    private fun list(n: Int, url: String = ytmList) =
        PlaylistResult(
            title = "coke studio",
            type = "playlist",
            entries = entries(n),
            webpageUrl = url,
            originalUrl = url,
            extractorKey = "YoutubeTab",
        )

    private val single = VideoInfo(id = "ZXtsN7G28Xw", title = "Faasle")

    private val calls = CopyOnWriteArrayList<ListCall>()

    private fun viewModel(
        downloader: DownloaderV2,
        answer: (String, Boolean) -> Result<YoutubeDLInfo>,
    ) =
        DownloadDialogViewModel(downloader) { url, _, _, onRows, noPlaylist ->
            calls.add(ListCall(url, noPlaylist))
            val result = answer(url, noPlaylist)
            (result.getOrNull() as? PlaylistResult)?.let(onRows)
            result
        }

    private fun waitUntil(what: String, condition: () -> Boolean) {
        val end = System.currentTimeMillis() + 5_000
        while (!condition()) {
            check(System.currentTimeMillis() < end) { "timed out waiting for $what" }
            Thread.sleep(5)
        }
    }

    @Before
    fun setUp() {
        Dispatchers.setMain(UnconfinedTestDispatcher())
        App.enginesReady.complete(Unit)
        val table = File("src/main/assets/ytdlp_patterns.txt")
        PageIdentity.useTable { table.inputStream() }
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    // A playlist link with Audio opens the picker in Audio.
    @Test
    fun audioOnAPlaylistLinkOpensThePickerInAudioAndQueuesNothingYet() {
        val downloader = RecordingDownloader()
        val vm = viewModel(downloader) { _, _ -> Result.success(list(20)) }
        vm.postAction(Action.DownloadWithPreset(listOf(ytmList), audio))
        waitUntil("the picker") { vm.selectionStateFlow.value is SelectionState.PlaylistSelection }
        val picker = vm.selectionStateFlow.value as SelectionState.PlaylistSelection
        assertEquals(20, picker.result.entries!!.size)
        assertTrue(picker.formatChosen)
        assertTrue(picker.preferences.extractAudio)
        assertEquals(listOf(ListCall(ytmList, noPlaylist = true)), calls.distinct())
        assertTrue(downloader.queued.isEmpty())
    }

    // What the picker's Download does with the format already chosen: one Audio job per picked
    // entry, each on the entry's own page, grouped as one batch. Same calls as the page makes.
    @Test
    fun pickingEntriesQueuesOneJobPerEntryInTheChosenFormatAsOneBatch() {
        val result = list(20)
        val picked =
            TaskFactory.createWithPlaylistResult(
                playlistUrl = result.originalUrl!!,
                indexList = (1..20).toList(),
                playlistResult = result,
                preferences = DownloadPreferences.EMPTY,
            )
        val jobs =
            TaskFactory.stampBatch(picked, audio, TaskFactory.listBatch(result), numbering = false)
        assertEquals(20, jobs.size)
        assertEquals(20, jobs.map { it.task.url }.toSet().size)
        assertTrue(jobs.all { it.task.preferences.extractAudio })
        assertEquals(1, jobs.map { it.task.batch!!.id }.toSet().size)
        assertEquals("coke studio", jobs.first().task.batch!!.title)
        assertEquals("https://music.youtube.com/watch?v=id3", jobs[2].task.url)
        assertTrue(jobs.none { it.task.url == ytmList })
        assertEquals(TaskFactory.createListJobs(ytmList, (1..20).toList(), result, audio, false).map { it.task.url }, jobs.map { it.task.url })
    }

    @Test
    fun videoOnAWatchLinkInsideAListQueuesThatOneVideo() {
        val downloader = RecordingDownloader()
        val vm = viewModel(downloader) { _, noPlaylist ->
            Result.success(if (noPlaylist) single else list(20, watchInList))
        }
        vm.postAction(Action.DownloadWithPreset(listOf(watchInList), video))
        waitUntil("one job") { downloader.queued.isNotEmpty() }
        assertEquals(1, downloader.queued.size)
        val task = downloader.queued.single().first
        assertEquals(watchInList, task.url)
        assertEquals(Task.TypeInfo.URL, task.type)
        assertFalse(task.preferences.extractAudio)
        assertTrue(calls.all { it.noPlaylist })
        assertEquals(SelectionState.Idle, vm.selectionStateFlow.value)
    }

    @Test
    fun aListWithOneEntryQueuesOneJobWithoutAPicker() {
        val downloader = RecordingDownloader()
        val vm = viewModel(downloader) { _, _ -> Result.success(list(1)) }
        vm.postAction(Action.DownloadWithPreset(listOf(ytmList), audio))
        waitUntil("one job") { downloader.queued.isNotEmpty() }
        Thread.sleep(50)
        assertEquals(1, downloader.queued.size)
        assertEquals("https://music.youtube.com/watch?v=id1", downloader.queued.single().first.url)
        assertTrue(downloader.queued.single().first.preferences.extractAudio)
        assertEquals(SelectionState.Idle, vm.selectionStateFlow.value)
    }

    // The queue has client rotation, cookies and direct-link probing the flat listing lacks, so
    // a link the listing cannot read still becomes one job and the queue owns any error.
    @Test
    fun aLinkTheListingCannotReadStillQueuesOneJob() {
        val downloader = RecordingDownloader()
        val vm = viewModel(downloader) { _, _ -> Result.failure(IllegalStateException("Sign in to confirm")) }
        vm.postAction(Action.DownloadWithPreset(listOf(ytmList), audio))
        waitUntil("one job") { downloader.queued.isNotEmpty() }
        assertEquals(listOf(ytmList), downloader.queued.map { it.first.url })
        assertEquals(SelectionState.Idle, vm.selectionStateFlow.value)
    }

    @Test
    fun aSiteYtDlpHasNoExtractorForGoesStraightToTheQueue() {
        val downloader = RecordingDownloader()
        val vm = viewModel(downloader) { _, _ -> error("must not list") }
        vm.postAction(Action.DownloadWithPreset(listOf("https://example.com/watch/123"), video))
        assertEquals(listOf("https://example.com/watch/123"), downloader.queued.map { it.first.url })
        assertTrue(calls.isEmpty())
    }

    // Several links at once are one job each; the queue splits any that is a list.
    @Test
    fun severalLinksAreOneJobEach() {
        val downloader = RecordingDownloader()
        val vm = viewModel(downloader) { _, _ -> error("must not list") }
        val links = listOf(ytmList, "https://soundcloud.com/forss/flickermood")
        vm.postAction(Action.DownloadWithPreset(links, audio))
        assertEquals(links, downloader.queued.map { it.first.url })
        assertTrue(calls.isEmpty())
    }

    // Playlist on a watch?v=X&list=Y link reads the list without --no-playlist.
    @Test
    fun playlistChipListsTheWholeListEvenFromAWatchLink() {
        val downloader = RecordingDownloader()
        val vm = viewModel(downloader) { _, noPlaylist ->
            Result.success(if (noPlaylist) single else list(20, watchInList))
        }
        vm.postAction(Action.FetchPlaylist(watchInList, video))
        waitUntil("the picker") { vm.selectionStateFlow.value is SelectionState.PlaylistSelection }
        val picker = vm.selectionStateFlow.value as SelectionState.PlaylistSelection
        assertFalse(picker.formatChosen)
        assertEquals(20, picker.result.entries!!.size)
        assertTrue(calls.none { it.noPlaylist })
        val jobs =
            TaskFactory.createWithPlaylistResult(watchInList, listOf(1, 2, 3), picker.result, video)
        assertEquals(
            listOf("id1", "id2", "id3").map { "https://music.youtube.com/watch?v=$it" },
            jobs.map { it.task.url },
        )
    }

    @Test
    fun formatSelectionOnAListGoesToThePickerInThatFormat() {
        val action = playlistActionFor(Action.FetchFormats(ytmList, audioOnly = true, preferences = video))
        assertTrue(action.formatChosen)
        assertTrue(action.noPlaylist)
        assertTrue(action.preferences.extractAudio)
    }

    @Test
    fun entriesAreQueuedByTheirOwnPagesAndOnlyPageLessOnesByIndex() {
        val post = "https://x.com/a/status/1395079556562706435"
        val result =
            PlaylistResult(
                entries =
                    listOf(
                        PlaylistEntry(type = "video", id = "1", url = null),
                        PlaylistEntry(type = "url", id = "2", url = "https://player.vimeo.com/video/551578322"),
                        PlaylistEntry(type = "url", id = "3", url = post),
                        PlaylistEntry(type = "url", id = "4", url = "id4"),
                        // An Instagram carousel lists its media files in place, signed CDN urls.
                        PlaylistEntry(type = "video", id = "5", url = "https://scontent.cdninstagram.com/v/a.mp4"),
                        PlaylistEntry(type = "url_transparent", id = "6", url = "https://soundcloud.com/forss/city-ports"),
                    )
            )
        val jobs = TaskFactory.createWithPlaylistResult(post, (1..6).toList(), result, video)
        assertEquals(
            listOf(post, "https://player.vimeo.com/video/551578322", post, post, post, "https://soundcloud.com/forss/city-ports"),
            jobs.map { it.task.url },
        )
        assertEquals(
            listOf(
                Task.TypeInfo.Playlist(1),
                Task.TypeInfo.Playlist(2, ownUrl = true),
                Task.TypeInfo.Playlist(3),
                Task.TypeInfo.Playlist(4),
                Task.TypeInfo.Playlist(5),
                Task.TypeInfo.Playlist(6, ownUrl = true),
            ),
            jobs.map { it.task.type },
        )
        assertEquals(listOf(1, 0, 3, 4, 5, 0), jobs.map { it.task.listItem })
        assertEquals(0, Task(url = post, preferences = video).listItem)
    }

    @Test
    fun anItemPickedByIndexIsReadFromItsListNotAsTheTopVideo() {
        val command =
            YtDlpExtractor.buildVideoInfoRequest(
                    url = watchInList,
                    clients = null,
                    playlistIndex = 3,
                    preferences = video,
                    customUserAgentEnabled = false,
                    applyCookies = { this },
                )
                .buildCommand()
        assertTrue(command.containsPair("--playlist-items", "3"))
        assertFalse(command.contains("--no-playlist"))
    }

    @Test
    fun aSingleFetchStaysOnTheOneVideo() {
        val command =
            YtDlpExtractor.buildVideoInfoRequest(
                    url = watchInList,
                    clients = null,
                    playlistIndex = null,
                    preferences = video,
                    customUserAgentEnabled = false,
                    applyCookies = { this },
                    flatList = true,
                )
                .buildCommand()
        assertTrue(command.contains("--no-playlist"))
        assertTrue(command.contains("--flat-playlist"))
    }

    @Test
    fun theResolveListingHonoursNoPlaylist() {
        fun listing(noPlaylist: Boolean) =
            YtDlpExtractor.buildPlaylistOrVideoInfoRequest(
                    watchInList,
                    video,
                    customUserAgentEnabled = false,
                    applyCookies = { this },
                    streamRows = true,
                    noPlaylist = noPlaylist,
                )
                .buildCommand()
        assertTrue(listing(true).contains("--no-playlist"))
        assertFalse(listing(false).contains("--no-playlist"))
        assertTrue(listing(true).contains("--flat-playlist"))
    }

    // The download step used --playlist-items only with the "download playlist" setting on, so
    // an index item downloaded its list's url with --no-playlist.
    @Test
    fun anIndexItemDownloadsItsItemWhateverTheSetting() {
        val engine = File("src/main/java/com/sleeve/app/download/engine/YtDlpTransferEngine.kt").readText()
        assertTrue(engine.contains("if (job.playlistItem != 0) {"))
        val worker = File("src/main/java/com/sleeve/app/download/TaskWorker.kt").readText()
        assertEquals(2, Regex("playlistItem = task\\.listItem,").findAll(worker).count())
        assertEquals(2, Regex("playlistUrl = if \\(task\\.listItem != 0\\) task\\.url else \"\",").findAll(worker).count())
    }

    @Test
    fun linksOnSitesYtDlpKnowsAreResolvedFirst() {
        val resolved =
            listOf(
                ytmList,
                watchInList,
                "https://www.youtube.com/@cokestudio/videos",
                "https://soundcloud.com/forss/sets/soulhack",
                "https://blazo.bandcamp.com/album/jazz-format-mixtape-vol-1",
                "https://vimeo.com/showcase/3253534",
                "https://www.dailymotion.com/playlist/xv4bw",
                "https://x.com/a/status/1395079556562706435",
                "https://www.instagram.com/p/C1Fk3Gnv9Wq/",
                "https://www.reddit.com/r/videos/comments/abc/title/",
                "https://www.mixcloud.com/someone/playlists/best/",
                "https://audiomack.com/artist/album/name",
            )
        resolved.forEach { assertTrue(it, resolvesBeforeQueue(it)) }
        val queued =
            listOf(
                "https://example.com/watch/123",
                "https://cdn.example.com/a/video.mp4",
                "https://www.youtube.com/file.mp4",
                "ftp://example.com/x",
                "",
            )
        queued.forEach { assertFalse(it, resolvesBeforeQueue(it)) }
    }

    // A plain row that turns out to be a list in the queue (several links pasted, a row
    // restored after a kill, an X post with two clips) splits into one job per entry.
    @Test
    fun aQueuedListSplitsIntoOneJobPerEntryInItsFormat() {
        val store = TaskStore()
        val original = Task(url = ytmList, preferences = audio)
        store.put(original, Task.State(Task.DownloadState.Idle, null, Task.ViewState()))
        val queued = mutableListOf<TaskFactory.TaskWithState>()
        val removed = mutableListOf<Task>()
        val splitter =
            ListSplitter(
                store = store,
                listLink = { url, _, _ ->
                    assertEquals(ytmList, url)
                    Result.success(list(20))
                },
                numbering = { false },
                enqueueJob = { queued += it },
                removeTask = { removed += it; true },
            )
        assertEquals(20, splitter.split(original, "p1") { true }.getOrThrow())
        assertEquals(20, queued.size)
        assertTrue(queued.all { it.task.preferences.extractAudio })
        assertEquals(1, queued.map { it.task.batch?.id }.toSet().size)
        assertTrue(queued.none { it.task.url == ytmList })
        assertEquals(listOf(original), removed)
    }

    @Test
    fun aQueuedListOfOneIsOneJobWithoutABatch() {
        val store = TaskStore()
        val original = Task(url = "https://x.com/a/status/1", preferences = video)
        store.put(original, Task.State(Task.DownloadState.Idle, null, Task.ViewState()))
        val queued = mutableListOf<TaskFactory.TaskWithState>()
        val onePost = PlaylistResult(entries = listOf(PlaylistEntry(id = "1", url = null)))
        ListSplitter(store, { _, _, _ -> Result.success(onePost) }, { false }, { queued += it }, { true })
            .split(original, "p1") { true }
            .getOrThrow()
        assertEquals(1, queued.size)
        assertNull(queued.single().task.batch)
        assertEquals(1, queued.single().task.listItem)
    }

    @Test
    fun aListThatCannotBeReadKeepsTheRowAndReportsWhy() {
        val store = TaskStore()
        val original = Task(url = ytmList, preferences = audio)
        store.put(original, Task.State(Task.DownloadState.Idle, null, Task.ViewState()))
        val queued = mutableListOf<TaskFactory.TaskWithState>()
        val removed = mutableListOf<Task>()
        val failure =
            ListSplitter(store, { _, _, _ -> Result.failure(IllegalStateException("login required")) }, { false }, { queued += it }, { removed += it; true })
                .split(original, "p1") { true }
        assertEquals("login required", failure.exceptionOrNull()?.message)
        assertTrue(queued.isEmpty())
        assertTrue(removed.isEmpty())
    }

    @Test
    fun aCanceledSplitChangesNothing() {
        val store = TaskStore()
        val original = Task(url = ytmList, preferences = audio)
        store.put(original, Task.State(Task.DownloadState.Idle, null, Task.ViewState()))
        val queued = mutableListOf<TaskFactory.TaskWithState>()
        val removed = mutableListOf<Task>()
        ListSplitter(store, { _, _, _ -> Result.success(list(5)) }, { false }, { queued += it }, { removed += it; true })
            .split(original, "p1") { false }
        assertTrue(queued.isEmpty())
        assertTrue(removed.isEmpty())
    }

    private fun List<String>.containsPair(option: String, value: String): Boolean =
        withIndex().any { (index, item) -> item == option && getOrNull(index + 1) == value }
}
