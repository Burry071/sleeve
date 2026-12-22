package com.sleeve.app

import com.sleeve.app.download.engine.DownloadSettingsSnapshot
import com.sleeve.app.download.engine.addOptionsForAudioDownloads
import com.sleeve.app.download.engine.addOptionsForVideoDownloads
import com.sleeve.app.util.CONVERT_MP3
import com.sleeve.app.util.DownloadUtil.DownloadPreferences
import com.yausername.youtubedl_android.YoutubeDLRequest
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AudioFormatOptionTest {

    private fun command(preferences: DownloadPreferences): List<String> =
        YoutubeDLRequest("https://example.com/watch?v=abc")
            .addOptionsForAudioDownloads(
                id = "abc",
                settings =
                    DownloadSettingsSnapshot(
                        preferences = preferences,
                        engineEnabled = false,
                        preferMp4 = false,
                        mergeOutputMkv = false,
                        customUserAgentEnabled = false,
                    ),
                playlistUrl = "",
            )
            .buildCommand()

    private fun videoCommand(preferences: DownloadPreferences): List<String> =
        YoutubeDLRequest("https://example.com/watch?v=abc")
            .addOptionsForVideoDownloads(
                settings =
                    DownloadSettingsSnapshot(
                        preferences = preferences,
                        engineEnabled = false,
                        preferMp4 = false,
                        mergeOutputMkv = false,
                        customUserAgentEnabled = false,
                    )
            )
            .buildCommand()

    @Test
    fun `an explicit audio pick still converts to mp3 when asked`() {
        val command =
            command(
                DownloadPreferences.EMPTY.copy(
                    formatIdString = "251",
                    convertAudio = true,
                    audioConvertFormat = CONVERT_MP3,
                )
            )

        // -x picks the audio stream; -f names the exact stream the user
        // tapped; --audio-format is a postprocessor and must survive both.
        assertTrue("missing -f 251 in $command", command.containsPair("-f", "251"))
        assertTrue(
            "missing --audio-format mp3 in $command",
            command.containsPair("--audio-format", "mp3"),
        )
    }

    @Test
    fun `audio embed-thumbnail gates on embedThumbnail independently of embedMetadata`() {
        val metadataOnly =
            command(
                DownloadPreferences.EMPTY.copy(
                    embedMetadata = true,
                    embedThumbnail = false,
                )
            )
        assertTrue(metadataOnly.contains("--embed-metadata"))
        assertFalse(metadataOnly.contains("--embed-thumbnail"))

        val coverOnly =
            command(
                DownloadPreferences.EMPTY.copy(
                    embedMetadata = false,
                    embedThumbnail = true,
                    createThumbnail = false,
                )
            )
        assertFalse(coverOnly.contains("--embed-metadata"))
        assertTrue(coverOnly.contains("--embed-thumbnail"))
        assertTrue(coverOnly.containsPair("--convert-thumbnails", "jpg"))

        val withSavedThumbnail =
            command(
                DownloadPreferences.EMPTY.copy(
                    embedMetadata = false,
                    embedThumbnail = true,
                    createThumbnail = true,
                )
            )
        assertTrue(withSavedThumbnail.contains("--embed-thumbnail"))
        assertFalse(withSavedThumbnail.contains("--convert-thumbnails"))
    }

    @Test
    fun `video metadata and chapter embedding gate on embedMetadata`() {
        val noMetadata = videoCommand(DownloadPreferences.EMPTY.copy(embedMetadata = false))
        assertFalse(noMetadata.contains("--add-metadata"))
        assertFalse(noMetadata.contains("--embed-chapters"))

        val withMetadata = videoCommand(DownloadPreferences.EMPTY.copy(embedMetadata = true))
        assertTrue(withMetadata.contains("--add-metadata"))
        assertTrue(withMetadata.contains("--embed-chapters"))
    }

    private fun List<String>.containsPair(option: String, value: String): Boolean =
        withIndex().any { (index, item) -> item == option && getOrNull(index + 1) == value }
}
