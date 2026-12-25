package com.sleeve.app.download.engine

import com.sleeve.app.util.CONVERT_MP3
import com.sleeve.app.util.CONVERT_SRT
import com.sleeve.app.util.DownloadUtil.DownloadPreferences
import com.sleeve.app.util.VideoClip
import com.yausername.youtubedl_android.YoutubeDLRequest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * On a 16 KB page-size device yt-dlp must never start the bundled libffmpeg.so.
 * youtubedl-android appends its own `--ffmpeg-location <nativeLibraryDir>/libffmpeg.so`
 * to the options map, so the override is emitted from the custom command list,
 * which buildCommand puts after the options. FFmpeg-only postprocessors are
 * left out, while 4 KB requests keep every flag they had.
 */
class YtDlp16KbOptionsTest {
    private val url = "https://example.com/watch?v=abc"

    private fun settings(
        preferences: DownloadPreferences,
        preferMp4: Boolean = false,
        mergeOutputMkv: Boolean = false,
    ) =
        DownloadSettingsSnapshot(
            preferences = preferences,
            engineEnabled = false,
            preferMp4 = preferMp4,
            mergeOutputMkv = mergeOutputMkv,
            customUserAgentEnabled = false,
        )

    private fun videoCommand(
        preferences: DownloadPreferences,
        pageSizeBytes: Long? = 4096L,
        preferMp4: Boolean = false,
        mergeOutputMkv: Boolean = false,
    ): List<String> =
        YoutubeDLRequest(url)
            .addOptionsForVideoDownloads(
                settings =
                    settings(
                        preferences = preferences,
                        preferMp4 = preferMp4,
                        mergeOutputMkv = mergeOutputMkv,
                    ),
                pageSizeBytes = pageSizeBytes,
            )
            .buildCommand()

    private fun audioCommand(
        preferences: DownloadPreferences,
        pageSizeBytes: Long? = 4096L,
    ): List<String> =
        YoutubeDLRequest(url)
            .addOptionsForAudioDownloads(
                id = "abc",
                settings = settings(preferences),
                playlistUrl = "",
                pageSizeBytes = pageSizeBytes,
            )
            .buildCommand()

    private val fullVideoPreferences =
        DownloadPreferences.EMPTY.copy(
            embedMetadata = true,
            embedThumbnail = true,
            downloadSubtitle = true,
            embedSubtitle = true,
            keepSubtitle = true,
            convertSubtitle = CONVERT_SRT,
        )

    private val fullAudioPreferences =
        DownloadPreferences.EMPTY.copy(
            convertAudio = true,
            audioConvertFormat = CONVERT_MP3,
            embedMetadata = true,
            embedThumbnail = true,
            createThumbnail = false,
            cropArtwork = false,
            downloadSubtitle = true,
            convertSubtitle = CONVERT_SRT,
        )

    @Test
    fun `ffmpeg disabled args only apply on a 16 KB page device`() {
        assertEquals(
            listOf("--ffmpeg-location", FFMPEG_DISABLED_LOCATION),
            ffmpegDisabledArgs(16_384L),
        )
        assertEquals(listOf("--ffmpeg-location", FFMPEG_DISABLED_LOCATION), ffmpegDisabledArgs(65_536L))
        assertEquals(emptyList<String>(), ffmpegDisabledArgs(4096L))
        assertEquals(emptyList<String>(), ffmpegDisabledArgs(null))
    }

    @Test
    fun `16 KB video request ends with the ffmpeg override and drops every ffmpeg postprocessor`() {
        val command =
            videoCommand(
                preferences = fullVideoPreferences.copy(mergeToMkv = true),
                pageSizeBytes = 16_384L,
                mergeOutputMkv = true,
            )

        // Custom commands come after the options map, so the override is the
        // last --ffmpeg-location yt-dlp sees (argparse keeps the last value).
        assertEquals(command.size - 3, command.lastIndexOf("--ffmpeg-location"))
        assertTrue(command.containsPair("--ffmpeg-location", FFMPEG_DISABLED_LOCATION))
        assertEquals(url, command.last())

        assertFalse(command.contains("--add-metadata"))
        assertFalse(command.contains("--embed-metadata"))
        assertFalse(command.contains("--embed-chapters"))
        assertFalse(command.contains("--embed-thumbnail"))
        assertFalse(command.contains("--convert-thumbnails"))
        assertFalse(command.contains("--remux-video"))
        assertFalse(command.contains("--merge-output-format"))
        assertFalse(command.contains("--audio-format"))
        assertFalse(command.contains("--embed-subs"))
        assertFalse(command.contains("--convert-subs"))
        assertFalse(command.contains("--config"))
        assertFalse(command.contains("--ppa"))

        // Subtitle files still download, just in their original format.
        assertTrue(command.contains("--write-subs"))
        assertTrue(command.contains("--no-embed-info-json"))
    }

    @Test
    fun `16 KB video request keeps prefer mp4 from adding merge flags`() {
        val command =
            videoCommand(
                preferences = fullVideoPreferences,
                pageSizeBytes = 16_384L,
                preferMp4 = true,
            )

        assertFalse(command.contains("--remux-video"))
        assertFalse(command.contains("--merge-output-format"))
        assertTrue(command.containsPair("--ffmpeg-location", FFMPEG_DISABLED_LOCATION))
    }

    @Test
    fun `4 KB video request keeps every ffmpeg postprocessor and has no override`() {
        val command =
            videoCommand(
                preferences = fullVideoPreferences.copy(mergeToMkv = true),
                pageSizeBytes = 4096L,
                mergeOutputMkv = true,
            )

        assertFalse(command.contains("--ffmpeg-location"))
        assertTrue(command.contains("--add-metadata"))
        assertTrue(command.contains("--embed-chapters"))
        assertTrue(command.contains("--embed-thumbnail"))
        assertTrue(command.containsPair("--remux-video", "mkv"))
        assertTrue(command.containsPair("--merge-output-format", "mkv"))
        assertTrue(command.contains("--embed-subs"))
        assertTrue(command.containsPair("--convert-subs", "srt"))
    }

    @Test
    fun `default page size leaves the 4 KB video request unchanged`() {
        val defaultCommand =
            YoutubeDLRequest(url)
                .addOptionsForVideoDownloads(settings = settings(fullVideoPreferences))
                .buildCommand()

        assertEquals(videoCommand(fullVideoPreferences, pageSizeBytes = 4096L), defaultCommand)
    }

    @Test
    fun `16 KB audio request drops ffmpeg postprocessors and still selects audio only`() {
        val command =
            audioCommand(
                preferences = fullAudioPreferences.copy(formatIdString = "", cropArtwork = true),
                pageSizeBytes = 16_384L,
            )

        assertEquals(command.size - 3, command.lastIndexOf("--ffmpeg-location"))
        assertTrue(command.containsPair("--ffmpeg-location", FFMPEG_DISABLED_LOCATION))
        assertEquals(url, command.last())

        assertFalse(command.contains("-x"))
        assertFalse(command.contains("--audio-format"))
        assertFalse(command.contains("--embed-metadata"))
        assertFalse(command.contains("--embed-thumbnail"))
        assertFalse(command.contains("--convert-thumbnails"))
        assertFalse(command.contains("--convert-subs"))
        assertFalse(command.contains("--config"))
        assertFalse(command.contains("--ppa"))

        // Without -x, yt-dlp no longer defaults to bestaudio/best.
        assertTrue(command.containsPair("-f", "bestaudio/best"))
        assertTrue(command.contains("--write-subs"))
        assertTrue(command.contains("--parse-metadata"))
    }

    @Test
    fun `16 KB audio request keeps an explicit format pick`() {
        val command =
            audioCommand(
                preferences = fullAudioPreferences.copy(formatIdString = "251"),
                pageSizeBytes = 16_384L,
            )

        assertTrue(command.containsPair("-f", "251"))
        assertFalse(command.containsPair("-f", "bestaudio/best"))
        assertFalse(command.contains("-x"))
        assertFalse(command.contains("--audio-format"))
        assertTrue(command.containsPair("--ffmpeg-location", FFMPEG_DISABLED_LOCATION))
    }

    @Test
    fun `4 KB audio request keeps conversion metadata and cover flags`() {
        val command =
            audioCommand(
                preferences = fullAudioPreferences.copy(formatIdString = ""),
                pageSizeBytes = 4096L,
            )

        assertFalse(command.contains("--ffmpeg-location"))
        assertTrue(command.contains("-x"))
        assertTrue(command.containsPair("--audio-format", "mp3"))
        assertTrue(command.contains("--embed-metadata"))
        assertTrue(command.contains("--embed-thumbnail"))
        assertTrue(command.containsPair("--convert-thumbnails", "jpg"))
        assertTrue(command.containsPair("--convert-subs", "srt"))
        assertFalse(command.containsPair("-f", "bestaudio/best"))
    }

    @Test
    fun `override comes after a wrapper-supplied ffmpeg location so yt-dlp keeps the last one`() {
        val wrapperLocation = "/data/app/lib/libffmpeg.so"
        val command =
            YoutubeDLRequest(url)
                .addOption("--ffmpeg-location", wrapperLocation)
                .addOptionsForVideoDownloads(
                    settings = settings(fullVideoPreferences),
                    pageSizeBytes = 16_384L,
                )
                .buildCommand()

        val occurrences =
            command.withIndex().filter { it.value == "--ffmpeg-location" }.map { it.index }
        assertEquals(2, occurrences.size)
        assertEquals(wrapperLocation, command[occurrences[0] + 1])
        assertEquals(FFMPEG_DISABLED_LOCATION, command[occurrences[1] + 1])
        assertTrue(occurrences[1] > occurrences[0])
    }

    @Test
    fun `custom command request keeps the override before the end-of-options sentinel`() {
        val command =
            YtDlpExtractor.buildCustomCommandBaseRequest(
                    urlList = listOf(url),
                    preferences = DownloadPreferences.EMPTY,
                    pageSizeBytes = 16_384L,
                )
                .addCommands(listOf("--"))
                .buildCommand()

        assertEquals(
            listOf("--ffmpeg-location", FFMPEG_DISABLED_LOCATION, "--", url),
            command.takeLast(4),
        )
    }

    @Test
    fun `custom command request is unchanged on a 4 KB page device`() {
        val command =
            YtDlpExtractor.buildCustomCommandBaseRequest(
                    urlList = listOf(url),
                    preferences = DownloadPreferences.EMPTY,
                    pageSizeBytes = 4096L,
                )
                .addCommands(listOf("--"))
                .buildCommand()

        assertFalse(command.contains("--ffmpeg-location"))
        assertEquals(listOf("--", url), command.takeLast(2))
    }

    @Test
    fun `info requests carry the override only on a 16 KB page device`() {
        val preferences = DownloadPreferences.EMPTY.copy(extractAudio = false)

        val playlist16 =
            YtDlpExtractor.buildPlaylistOrVideoInfoRequest(
                    playlistURL = url,
                    preferences = preferences,
                    customUserAgentEnabled = false,
                    pageSizeBytes = 16_384L,
                )
                .buildCommand()
        val video16 =
            YtDlpExtractor.buildVideoInfoRequest(
                    url = url,
                    clients = null,
                    playlistIndex = null,
                    preferences = preferences,
                    customUserAgentEnabled = false,
                    pageSizeBytes = 16_384L,
                )
                .buildCommand()
        val video4 =
            YtDlpExtractor.buildVideoInfoRequest(
                    url = url,
                    clients = null,
                    playlistIndex = null,
                    preferences = preferences,
                    customUserAgentEnabled = false,
                    pageSizeBytes = 4096L,
                )
                .buildCommand()

        assertTrue(playlist16.containsPair("--ffmpeg-location", FFMPEG_DISABLED_LOCATION))
        assertTrue(video16.containsPair("--ffmpeg-location", FFMPEG_DISABLED_LOCATION))
        assertFalse(video4.contains("--ffmpeg-location"))
    }

    @Test
    fun `metadata skipped note only fires on 16 KB when embedding was requested`() {
        val metadata = DownloadPreferences.EMPTY.copy(embedMetadata = true, embedThumbnail = false)
        val thumbnail = DownloadPreferences.EMPTY.copy(embedMetadata = false, embedThumbnail = true)
        val none = DownloadPreferences.EMPTY.copy(embedMetadata = false, embedThumbnail = false)

        assertTrue(metadataEmbeddingSkippedOn16Kb(metadata, pageSizeBytes = 16_384L))
        assertTrue(metadataEmbeddingSkippedOn16Kb(thumbnail, pageSizeBytes = 16_384L))
        assertFalse(metadataEmbeddingSkippedOn16Kb(none, pageSizeBytes = 16_384L))
        assertFalse(metadataEmbeddingSkippedOn16Kb(metadata, pageSizeBytes = 4096L))
        assertFalse(metadataEmbeddingSkippedOn16Kb(metadata, pageSizeBytes = null))
    }

    @Test
    fun `16 KB video with blank format id picks a single muxed stream`() {
        val command =
            videoCommand(
                preferences = DownloadPreferences.EMPTY.copy(formatIdString = ""),
                pageSizeBytes = 16_384L,
            )

        assertTrue(command.containsPair("-f", "b[ext=mp4]/b"))
        assertFalse(command.containsPair("-f", "bestaudio/best"))
    }

    @Test
    fun `16 KB video with an explicit format id does not overwrite -f`() {
        val command =
            videoCommand(
                preferences = DownloadPreferences.EMPTY.copy(formatIdString = "137+140"),
                pageSizeBytes = 16_384L,
            )

        assertTrue(command.containsPair("-f", "137+140"))
        assertFalse(command.contains("b[ext=mp4]/b"))
    }

    @Test
    fun `16 KB audio without conversion and blank format id still picks audio only`() {
        val command =
            audioCommand(
                preferences =
                    DownloadPreferences.EMPTY.copy(
                        extractAudio = true,
                        convertAudio = false,
                        formatIdString = "",
                    ),
                pageSizeBytes = 16_384L,
            )

        assertTrue(command.containsPair("-f", "bestaudio/best"))
        assertFalse(command.contains("-x"))
    }

    @Test
    fun `16 KB audio with an explicit format id does not overwrite -f`() {
        val command =
            audioCommand(
                preferences =
                    DownloadPreferences.EMPTY.copy(
                        extractAudio = true,
                        convertAudio = false,
                        formatIdString = "251",
                    ),
                pageSizeBytes = 16_384L,
            )

        assertTrue(command.containsPair("-f", "251"))
        assertFalse(command.contains("bestaudio/best"))
    }

    @Test
    fun `4 KB video and audio with blank format id keep yt-dlp default selection`() {
        val video =
            videoCommand(
                preferences = DownloadPreferences.EMPTY.copy(formatIdString = ""),
                pageSizeBytes = 4096L,
            )
        val audio =
            audioCommand(
                preferences =
                    DownloadPreferences.EMPTY.copy(
                        extractAudio = true,
                        convertAudio = false,
                        formatIdString = "",
                    ),
                pageSizeBytes = 4096L,
            )

        assertFalse(video.contains("b[ext=mp4]/b"))
        assertFalse(audio.contains("bestaudio/best"))
    }

    @Test
    fun `16 KB skips clips and chapter split with warnings`() {
        val warnings = mutableListOf<String>()
        val plan =
            planClipAndSplit(
                videoClips = listOf(VideoClip(10, 20)),
                splitByChapter = true,
                pageSizeBytes = 16_384L,
                logWarn = { warnings.add(it) },
            )

        assertTrue(plan.clips.isEmpty())
        assertFalse(plan.splitByChapter)
        assertEquals(
            listOf(
                "ffmpeg: clips skipped on a 16 KB page-size device",
                "ffmpeg: chapter split skipped on a 16 KB page-size device",
            ),
            warnings,
        )
    }

    @Test
    fun `4 KB keeps clips and chapter split`() {
        val clips = listOf(VideoClip(10, 20))
        val warnings = mutableListOf<String>()
        val plan =
            planClipAndSplit(
                videoClips = clips,
                splitByChapter = true,
                pageSizeBytes = 4096L,
                logWarn = { warnings.add(it) },
            )

        assertEquals(clips, plan.clips)
        assertTrue(plan.splitByChapter)
        assertTrue(warnings.isEmpty())
    }

    private fun List<String>.containsPair(option: String, value: String): Boolean =
        withIndex().any { (index, item) -> item == option && getOrNull(index + 1) == value }
}
