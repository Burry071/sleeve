package com.sleeve.app.download.engine

import com.sleeve.app.download.BatchInfo
import com.sleeve.app.download.CompletedNote
import com.sleeve.app.download.Task
import com.sleeve.app.download.Task.DownloadState
import com.sleeve.app.download.Task.DownloadState.Completed
import com.sleeve.app.download.listItem
import com.sleeve.app.download.model.DownloadPreferencesFactory
import com.sleeve.app.download.playlistFolderTitle
import com.sleeve.app.download.playlistTrackIndex
import com.sleeve.app.sourceOf
import com.sleeve.app.util.DownloadUtil
import com.sleeve.app.util.DownloadUtil.OUTPUT_TEMPLATE_ID
import com.sleeve.app.util.Format
import com.sleeve.app.util.OPUS
import com.sleeve.app.util.ULTRA_LOW
import com.sleeve.app.util.VideoInfo
import com.sleeve.app.util.isSdcardSidecar
import com.yausername.youtubedl_android.YoutubeDLRequest
import java.io.File
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class EngineAndPlaylistParityTest {

    private fun webmVideo(id: String = "248") =
        Format(formatId = id, acodec = "mp4a.40.2", vcodec = "vp9", ext = "webm")

    private fun mp4Video(id: String = "18") =
        Format(formatId = id, acodec = "mp4a.40.2", vcodec = "avc1", ext = "mp4")

    private fun webmAudio(id: String = "251") =
        Format(formatId = id, acodec = "opus", vcodec = "none", ext = "webm")

    private fun List<String>.containsPair(option: String, value: String): Boolean =
        withIndex().any { (index, item) -> item == option && getOrNull(index + 1) == value }

    @Test
    fun `Ghost declines non-mp4 video when preferMp4 is active but allows mp4 and audio`() {
        assertFalse(singleFormatHandOffAllowed(webmVideo(), mergeToMkv = false, preferMp4 = true))
        assertTrue(singleFormatHandOffAllowed(webmVideo(), mergeToMkv = false, preferMp4 = false))
        assertTrue(singleFormatHandOffAllowed(mp4Video(), mergeToMkv = false, preferMp4 = true))
        assertTrue(singleFormatHandOffAllowed(webmAudio(), mergeToMkv = false, preferMp4 = true))
    }

    @Test
    fun `Ghost transfer checks preferences mergeToMkv rather than job settings mergeOutputMkv`() {
        val source = sourceOf("download/engine/GhostHttpTransferEngine.kt")
        assertTrue(source.contains("preferences.mergeToMkv"))
        assertFalse(source.contains("job.settings.mergeOutputMkv"))
    }

    @Test
    fun `selectGhostCandidate requires exact formatId match and rejects muxed prefix collisions`() {
        val formats = listOf(webmAudio("140"), mp4Video("18"), mp4Video("18-drc"))

        assertNull(selectGhostCandidate("18+140", formats))
        assertNull(selectGhostCandidate("18-unknown", formats))
        assertEquals("18-drc", selectGhostCandidate("18-drc", formats)?.formatId)
        assertEquals("18", selectGhostCandidate("18", formats)?.formatId)
        assertEquals("140", selectGhostCandidate("", listOf(webmAudio("140")))?.formatId)
        assertNull(selectGhostCandidate("", formats))
    }

    @Test
    fun `cropArtwork without embedThumbnail keeps Ghost and N_m3u8DL-RE eligible`() {
        val base = DownloadPreferencesFactory.EMPTY
        assertTrue(GhostHttpTransferEngine.canUseGhost(base.copy(cropArtwork = true, embedThumbnail = false)))
        assertTrue(Nm3u8TransferEngine.canUseNm3u8(base.copy(cropArtwork = true, embedThumbnail = false)))

        assertFalse(GhostHttpTransferEngine.canUseGhost(base.copy(cropArtwork = true, embedThumbnail = true)))
        assertFalse(Nm3u8TransferEngine.canUseNm3u8(base.copy(cropArtwork = true, embedThumbnail = true)))
    }

    @Test
    fun `directory and template options decline Ghost and N_m3u8DL-RE while default templates stay allowed`() {
        val base = DownloadPreferencesFactory.EMPTY
        assertTrue(GhostHttpTransferEngine.canUseGhost(base.copy(outputTemplate = OUTPUT_TEMPLATE_ID)))
        assertTrue(Nm3u8TransferEngine.canUseNm3u8(base.copy(outputTemplate = OUTPUT_TEMPLATE_ID)))

        val customFlags =
            listOf(
                base.copy(subdirectoryPlaylistTitle = true),
                base.copy(subdirectoryExtractor = true),
                base.copy(restrictFilenames = true),
                base.copy(outputTemplate = "%(uploader)s/%(title)s.%(ext)s"),
            )
        customFlags.forEach { prefs ->
            assertFalse(GhostHttpTransferEngine.canUseGhost(prefs))
            assertFalse(Nm3u8TransferEngine.canUseNm3u8(prefs))
        }
    }

    @Test
    fun `SD card sidecar filter preserves requested thumbnails and subtitles while still skipping metadata`() {
        assertFalse(isSdcardSidecar("cover.jpg", keepImages = true, keepSubtitles = false))
        assertFalse(isSdcardSidecar("cover.PNG", keepImages = true, keepSubtitles = false))
        assertFalse(isSdcardSidecar("cover.webp", keepImages = true, keepSubtitles = false))

        assertFalse(isSdcardSidecar("clip.en.vtt", keepImages = false, keepSubtitles = true))
        assertFalse(isSdcardSidecar("clip.srt", keepImages = false, keepSubtitles = true))
        assertFalse(isSdcardSidecar("clip.ass", keepImages = false, keepSubtitles = true))
        assertFalse(isSdcardSidecar("clip.lrc", keepImages = false, keepSubtitles = true))

        assertTrue(isSdcardSidecar("clip.sleeve.meta.json", keepImages = true, keepSubtitles = true))
        assertTrue(isSdcardSidecar("clip.info.json", keepImages = true, keepSubtitles = true))
        assertTrue(isSdcardSidecar("clip.mp4.ytdl", keepImages = true, keepSubtitles = true))
        assertTrue(isSdcardSidecar("clip.description", keepImages = true, keepSubtitles = true))

        val base = DownloadPreferencesFactory.EMPTY
        assertTrue(shouldKeepSdcardImages(base.copy(createThumbnail = true)))
        assertTrue(shouldKeepSdcardImages(base.copy(galleryDirect = true)))
        assertFalse(shouldKeepSdcardImages(base))

        assertFalse(shouldKeepSdcardSubtitles(base))
        assertTrue(shouldKeepSdcardSubtitles(base.copy(downloadSubtitle = true, embedSubtitle = false)))
        assertFalse(
            shouldKeepSdcardSubtitles(
                base.copy(downloadSubtitle = true, embedSubtitle = true, keepSubtitle = false)
            )
        )
        assertTrue(
            shouldKeepSdcardSubtitles(
                base.copy(downloadSubtitle = true, embedSubtitle = true, keepSubtitle = true)
            )
        )
    }

    @Test
    fun `SleeveDirect preserves thumbnail flags for videos and clears them for images and gallery items`() {
        val prefs =
            DownloadPreferencesFactory.EMPTY.copy(createThumbnail = true, embedThumbnail = true)
        val directVideo =
            VideoInfo(
                id = "vid1",
                title = "Sample clip",
                extractorKey = "SleeveDirect",
                originalUrl = "https://cdn.example/clip.mp4?token=1",
            )
        val directImage =
            VideoInfo(
                id = "img1",
                title = "Sample photo",
                extractorKey = "SleeveDirect",
                originalUrl = "https://cdn.example/pic.webp?w=1080",
            )

        val videoResolved = DownloadUtil.resolveDirectItemThumbnailPreferences(directVideo, prefs)
        assertTrue(videoResolved.createThumbnail)
        assertTrue(videoResolved.embedThumbnail)

        val imageResolved = DownloadUtil.resolveDirectItemThumbnailPreferences(directImage, prefs)
        assertFalse(imageResolved.createThumbnail)
        assertFalse(imageResolved.embedThumbnail)

        val galleryResolved =
            DownloadUtil.resolveDirectItemThumbnailPreferences(
                directVideo,
                prefs.copy(galleryDirect = true),
            )
        assertFalse(galleryResolved.createThumbnail)
        assertFalse(galleryResolved.embedThumbnail)
    }

    @Test
    fun `ownUrl playlist items retain track index, subfolder title, and audio metadata tags`() {
        val task =
            Task(
                url = "https://www.youtube.com/watch?v=abc123",
                type = Task.TypeInfo.Playlist(index = 4, ownUrl = true),
                preferences = DownloadPreferencesFactory.EMPTY.copy(subdirectoryPlaylistTitle = true),
                batch = BatchInfo(id = "b1", title = "100% Live: Mix", provider = "youtube"),
            )
        assertEquals(0, task.listItem)
        assertEquals(4, task.playlistTrackIndex)
        assertEquals("100% Live: Mix", task.playlistFolderTitle)

        assertEquals(
            "100%% Live_ Mix/",
            playlistSubdirectoryPrefix(
                videoInfoPlaylist = null,
                jobPlaylistTitle = task.playlistFolderTitle,
                inPlaylist = task.playlistTrackIndex > 0,
                subdirectoryPlaylistTitle = true,
            ),
        )
        assertEquals(
            DownloadUtil.PLAYLIST_TITLE_SUBDIRECTORY_PREFIX,
            playlistSubdirectoryPrefix(
                videoInfoPlaylist = "Real Playlist",
                jobPlaylistTitle = task.playlistFolderTitle,
                inPlaylist = true,
                subdirectoryPlaylistTitle = true,
            ),
        )

        val settings =
            DownloadSettingsSnapshot(
                preferences = DownloadPreferencesFactory.EMPTY,
                engineEnabled = false,
                preferMp4 = false,
                mergeOutputMkv = false,
                customUserAgentEnabled = false,
            )
        val cmd =
            YoutubeDLRequest(task.url)
                .addOptionsForAudioDownloads(
                    id = "abc123",
                    settings = settings,
                    playlistUrl = "",
                    playlistTrackIndex = task.playlistTrackIndex,
                    playlistTitle = task.playlistFolderTitle,
                )
                .buildCommand()

        assertTrue(cmd.containsPair("--parse-metadata", "%(album,playlist|100%% Live - Mix)s:%(meta_album)s"))
        assertTrue(cmd.containsPair("--parse-metadata", "%(track_number,playlist_index|4)d:%(meta_track)s"))
    }

    @Test
    fun `embedMetadataWithFfmpeg skips direct images, returns false on failure, and METADATA_NOT_EMBEDDED note round-trips`() {
        assertFalse(shouldEmbedMetadataForFile("cover.jpg"))
        assertFalse(shouldEmbedMetadataForFile("photo.webp"))
        assertTrue(shouldEmbedMetadataForFile("track.m4a"))
        assertTrue(shouldEmbedMetadataForFile("video.mp4"))

        val warnings = mutableListOf<String>()
        assertTrue(
            embedMetadataWithFfmpegImpl(
                filePath = "/tmp/nonexistent-image.png",
                videoInfo = VideoInfo(id = "1", title = "photo"),
                preferences = DownloadPreferencesFactory.EMPTY,
                nativeLibDir = null,
                libraryPath = "",
                logWarn = { warnings += it },
            )
        )
        assertTrue(warnings.isEmpty())

        assertFalse(
            embedMetadataWithFfmpegImpl(
                filePath = File.createTempFile("sleeve-meta-test", ".mp4").apply { deleteOnExit() }.absolutePath,
                videoInfo = VideoInfo(id = "2", title = "clip"),
                preferences = DownloadPreferencesFactory.EMPTY,
                nativeLibDir = null,
                libraryPath = "",
                logWarn = { warnings += it },
            )
        )
        assertTrue(warnings.any { it.contains("libffmpeg.so") })

        val state: DownloadState =
            Completed("/tmp/video.mp4", notes = listOf(CompletedNote.METADATA_NOT_EMBEDDED))
        val encoded = Json.encodeToString(DownloadState.serializer(), state)
        val decoded = Json.decodeFromString(DownloadState.serializer(), encoded) as Completed
        assertEquals(listOf(CompletedNote.METADATA_NOT_EMBEDDED), decoded.notes)
    }

    @Test
    fun `audioFormatSorter wires ULTRA_LOW preset to abr~32`() {
        val prefs =
            DownloadPreferencesFactory.EMPTY.copy(
                useCustomAudioPreset = true,
                audioFormat = OPUS,
                audioQuality = ULTRA_LOW,
            )
        assertEquals("acodec:opus,abr~32", audioFormatSorter(prefs))
    }

    @Test
    fun `downloadPlaylist preference controls noPlaylist in preset and queue split paths`() {
        val worker = sourceOf("download/TaskWorker.kt")
        val dialogVm = sourceOf("ui/page/downloadv2/configure/DownloadDialogViewModel.kt")
        assertTrue(worker.contains("noPlaylist = !preferences.downloadPlaylist"))
        assertTrue(dialogVm.contains("noPlaylist = !preferences.downloadPlaylist"))
    }
}
