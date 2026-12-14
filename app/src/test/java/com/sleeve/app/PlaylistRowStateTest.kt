package com.sleeve.app

import com.sleeve.app.download.BatchInfo
import com.sleeve.app.download.CatalogCoverFill
import com.sleeve.app.download.MatchPhase
import com.sleeve.app.download.MatchResult
import com.sleeve.app.download.Task
import com.sleeve.app.download.Task.DownloadState.Canceled
import com.sleeve.app.download.Task.DownloadState.Idle
import com.sleeve.app.download.TaskStore
import com.sleeve.app.download.engine.PageIdentity
import com.sleeve.app.download.engine.StreamCapture
import com.sleeve.app.download.engine.StreamCaptureRanker
import com.sleeve.app.download.engine.StreamMediaKind
import com.sleeve.app.download.engine.browserSheetType
import com.sleeve.app.download.engine.installUrlPatternTable
import com.sleeve.app.download.engine.linkSheetType
import com.sleeve.app.download.phase
import com.sleeve.app.ui.page.downloadv2.shouldShowRowCircle
import com.sleeve.app.util.DownloadType
import com.sleeve.app.util.DownloadUtil.DownloadPreferences
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class PlaylistRowStateTest {
    @Before
    fun setUp() {
        installUrlPatternTable()
        val file =
            listOf("src/main/assets/ytdlp_patterns.txt", "app/src/main/assets/ytdlp_patterns.txt")
                .map(::File)
                .first { it.isFile }
        PageIdentity.useTable { file.inputStream() }
    }

    private fun page(url: String, embedded: Boolean = false) =
        StreamCapture(url = url, mediaKind = StreamMediaKind.PAGE, embedded = embedded)

    @Test
    fun sameYouTubeVideoUnderThreeAddressesIsOnePageKey() {
        val keys =
            listOf(
                    "https://m.youtube.com/watch?v=dQw4w9WgXcQ",
                    "https://www.youtube.com/watch?v=dQw4w9WgXcQ",
                    "https://youtu.be/dQw4w9WgXcQ",
                    "https://m.youtube.com/shorts/dQw4w9WgXcQ",
                )
                .map { PageIdentity.keyOf(it) }
        assertTrue(keys.toString(), keys.all { it != null })
        assertEquals(1, keys.toSet().size)
        assertNotEquals(keys[0], PageIdentity.keyOf("https://youtu.be/oHg5SJYRHA0"))
    }

    @Test
    fun otherSitesFoldTheirAliasesTheSameWay() {
        assertEquals(
            PageIdentity.keyOf("https://vimeo.com/123456"),
            PageIdentity.keyOf("https://player.vimeo.com/video/123456"),
        )
        assertEquals(
            PageIdentity.keyOf("https://twitter.com/a/status/111"),
            PageIdentity.keyOf("https://x.com/b/status/111"),
        )
        assertEquals(
            PageIdentity.keyOf("https://www.dailymotion.com/video/x7abcde"),
            PageIdentity.keyOf("https://dai.ly/x7abcde"),
        )
        assertNotEquals(
            PageIdentity.keyOf("https://vimeo.com/123456"),
            PageIdentity.keyOf("https://vimeo.com/123457"),
        )
    }

    @Test
    fun detectedStreamsSheetListsAVideoOnceAndKeepsThePagesOwnOffer() {
        val ranked =
            StreamCaptureRanker.rankAndPartition(
                listOf(
                    page("https://m.youtube.com/watch?v=dQw4w9WgXcQ"),
                    page("https://www.youtube.com/watch?v=dQw4w9WgXcQ", embedded = true),
                    page("https://youtu.be/dQw4w9WgXcQ", embedded = true),
                    page("https://vimeo.com/123456", embedded = true),
                )
            )
        val urls = (ranked.primary + ranked.embedded).map { it.url }
        assertEquals(urls.toString(), 2, urls.size)
        assertTrue(urls.contains("https://m.youtube.com/watch?v=dQw4w9WgXcQ"))
        assertEquals(1, ranked.primary.count { it.url.contains("dQw4w9WgXcQ") })
    }

    @Test
    fun differentVideosOnOnePageStaySeparateRows() {
        val ranked =
            StreamCaptureRanker.rankAndPartition(
                listOf(
                    page("https://m.youtube.com/watch?v=dQw4w9WgXcQ"),
                    page("https://www.youtube.com/watch?v=oHg5SJYRHA0", embedded = true),
                )
            )
        assertEquals(2, ranked.primary.size + ranked.embedded.size)
    }

    // Queued Spotify songs show their album art before they start.
    private val batch = BatchInfo("b1", "Playlist", "Spotify")

    private fun spotifySong(cover: String = "", trackId: String = "abc123") =
        Task(
            url = "metadata://Spotify/b1/0",
            preferences = DownloadPreferences.EMPTY,
            batch = batch,
            type = Task.TypeInfo.MetadataTrack(provider = "Spotify", title = "Song", cover = cover, trackId = trackId),
        )

    private fun blankState() = Task.State(Idle, null, Task.ViewState(title = "Song"))

    @Test
    fun queuedSongWithoutListedArtNeedsACoverLookup() {
        assertTrue(CatalogCoverFill.needsCover(spotifySong(), blankState()))
        assertFalse(CatalogCoverFill.needsCover(spotifySong(cover = "https://i.scdn.co/a"), blankState()))
        assertFalse(CatalogCoverFill.needsCover(spotifySong(trackId = ""), blankState()))
        val withThumb = blankState().let { it.copy(viewState = it.viewState.copy(thumbnailUrl = "https://i.ytimg.com/x")) }
        assertFalse(CatalogCoverFill.needsCover(spotifySong(), withThumb))
    }

    @Test
    fun lookupFillsABlankRowAndLeavesArtAlreadyThereAlone() {
        val store = TaskStore(sendApplyNotifications = {})
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val song = spotifySong()
        store.put(song, blankState())
        CatalogCoverFill(store, scope, lookupDispatcher = Dispatchers.Unconfined, lookup = { "https://i.scdn.co/" + it }).fill(song)
        assertEquals("https://i.scdn.co/abc123", store.stateOf(song).viewState.thumbnailUrl)

        val store2 = TaskStore(sendApplyNotifications = {})
        val matched = spotifySong()
        store2.put(matched, blankState().let { it.copy(viewState = it.viewState.copy(thumbnailUrl = "kept")) })
        CatalogCoverFill(store2, scope, lookupDispatcher = Dispatchers.Unconfined, lookup = { "https://i.scdn.co/new" }).fill(matched)
        assertEquals("kept", store2.stateOf(matched).viewState.thumbnailUrl)
    }

    @Test
    fun pausedSongRowShowsNoResumeCircleCanceledOneKeepsItsOwn() {
        val paused = Canceled(action = Task.RestartableAction.Download, byUser = true, paused = true)
        val canceled = Canceled(action = Task.RestartableAction.Download, byUser = true)
        assertFalse(shouldShowRowCircle(paused, MatchPhase.None))
        assertTrue(shouldShowRowCircle(canceled, MatchPhase.None))
        assertFalse(shouldShowRowCircle(Idle, MatchPhase.None))
    }

    // Whether a link is a list is decided when it resolves, not by the chip (PlaylistModelTest).
    @Test
    fun aPlaylistLinkOpensOnAFormatNotOnPlaylist() {
        val ytm = listOf("https://music.youtube.com/playlist?list=PLQW1wwKy-bnFxiu-NbwQJrfcmZMmASDPX&drli=1")
        assertEquals(DownloadType.Audio, linkSheetType(ytm, preferred = null, stored = DownloadType.Video))
        val yt = listOf("https://www.youtube.com/playlist?list=PLQW1wwKy-bnFxiu-NbwQJrfcmZMmASDPX")
        assertEquals(DownloadType.Audio, linkSheetType(yt, preferred = null, stored = DownloadType.Audio))
        assertEquals(DownloadType.Video, linkSheetType(yt, preferred = null, stored = DownloadType.Video))
        assertEquals(
            DownloadType.Video,
            linkSheetType(yt, preferred = browserSheetType(yt.single()), stored = null),
        )
    }

    @Test
    fun singleLinksKeepBrowserChoiceMusicSitesOpenOnAudioOthersOnLastType() {
        val video = listOf("https://m.youtube.com/watch?v=dQw4w9WgXcQ")
        assertEquals(DownloadType.Video, linkSheetType(video, preferred = null, stored = DownloadType.Video))
        assertEquals(DownloadType.Audio, linkSheetType(video, preferred = null, stored = DownloadType.Audio))
        assertEquals(DownloadType.Video, linkSheetType(video, preferred = DownloadType.Video, stored = DownloadType.Audio))
        val music = listOf("https://soundcloud.com/artist/track")
        assertEquals(DownloadType.Audio, linkSheetType(music, preferred = null, stored = DownloadType.Video))
        assertEquals(DownloadType.Video, linkSheetType(null, preferred = null, stored = DownloadType.Video))
        assertEquals(DownloadType.Playlist, linkSheetType(null, preferred = DownloadType.Playlist, stored = DownloadType.Video))
    }

    // A skipped song is held, which hides Resume in its sheet.
    @Test
    fun skippedSongIsAHeldMatch() {
        val skipped = MatchResult(held = true, skipped = true)
        assertEquals(MatchPhase.Held, skipped.phase)
    }
}
