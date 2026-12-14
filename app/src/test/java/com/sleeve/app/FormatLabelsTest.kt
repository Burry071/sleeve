package com.sleeve.app

import com.sleeve.app.ui.page.downloadv2.configure.FormatPickerState
import com.sleeve.app.util.Format
import com.sleeve.app.util.FormatLabels
import com.sleeve.app.util.FormatSelectionPolicy
import com.sleeve.app.util.VideoInfo
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class FormatLabelsTest {
    private val video1080 =
        Format(
            formatId = "299",
            formatNote = "1080p60",
            ext = "mp4",
            vcodec = "avc1.64002a",
            acodec = "none",
            width = 1920.0,
            height = 1080.0,
            fps = 60.0,
            tbr = 5295.0,
            fileSize = 876.0 * 1024 * 1024,
        )
    private val video720 =
        video1080.copy(formatId = "298", formatNote = "720p60", height = 720.0, width = 1280.0, fps = 30.0)
    private val audioM4a =
        Format(
            formatId = "140",
            formatNote = "medium",
            ext = "m4a",
            vcodec = "none",
            acodec = "mp4a.40.2",
            abr = 129.5,
            tbr = 129.5,
        )
    private val audioOpus =
        Format(
            formatId = "251",
            formatNote = "medium",
            ext = "webm",
            vcodec = "none",
            acodec = "opus",
            abr = 135.0,
            tbr = 135.0,
        )

    @Test
    fun `video quality reads like a person would say it`() {
        assertEquals("1080p60", FormatLabels.quality(video1080))
        assertEquals("720p", FormatLabels.quality(video720))
        assertEquals("MP4", FormatLabels.container(video1080))
        assertEquals("1080p60 · MP4 · 876 MB", FormatLabels.title(video1080, "876 MB"))
    }

    @Test
    fun `audio shows a bitrate and a container, never a format id`() {
        assertEquals("130 kbps", FormatLabels.quality(audioM4a))
        assertEquals("130 kbps · M4A · 3.4 MB", FormatLabels.title(audioM4a, "3.4 MB"))
        listOf(video1080, video720, audioM4a, audioOpus).forEach {
            val label = FormatLabels.title(it, "10 MB")
            assertFalse(label, label.contains(it.formatId!!))
            assertFalse(label, label.contains("avc1", ignoreCase = true))
            assertFalse(label, label.contains("mp4a", ignoreCase = true))
            assertFalse(label, label.contains("Mbps"))
            assertFalse(label, label.contains("audio only"))
        }
    }

    @Test
    fun `an unknown size leaves the label shorter instead of printing Unknown`() {
        assertEquals("1080p60 · MP4", FormatLabels.title(video1080, ""))
        assertEquals(null, FormatLabels.sizeBytes(Format(), 100.0))
        assertEquals(1000.0 * 100 * 125, FormatLabels.sizeBytes(Format(tbr = 1000.0), 100.0)!!, 0.01)
    }

    @Test
    fun `kinds tell video with sound from video only from audio`() {
        assertEquals(FormatLabels.Kind.VideoOnly, FormatLabels.kind(video1080))
        assertEquals(FormatLabels.Kind.AudioOnly, FormatLabels.kind(audioM4a))
        assertEquals(
            FormatLabels.Kind.VideoWithSound,
            FormatLabels.kind(video1080.copy(acodec = "mp4a.40.2")),
        )
    }

    @Test
    fun `the suggested pair is named by its video and the container the merge makes`() {
        assertEquals(
            "1080p60 · MP4 · 880 MB",
            FormatLabels.suggestedTitle(listOf(video1080, audioM4a), "880 MB"),
        )
        assertEquals("MKV", FormatLabels.mergedContainer(listOf(video1080, audioOpus)))
        assertEquals("WEBM", FormatLabels.mergedContainer(listOf(video1080.copy(ext = "webm"), audioOpus)))
    }

    @Test
    fun `a silent video is paired with AAC audio when the result is an MP4`() {
        val audio = listOf(audioOpus, audioM4a)
        // Opus has the higher bitrate, so a plain pick would choose it.
        assertEquals(0, FormatSelectionPolicy.audioPairIndex(emptyList(), audio))
        assertEquals(1, FormatSelectionPolicy.audioPairIndex(emptyList(), audio, video1080))
        assertEquals(
            1,
            FormatSelectionPolicy.audioPairIndex(emptyList(), audio, video1080.copy(ext = "webm"), mp4Output = true),
        )
        assertEquals(
            0,
            FormatSelectionPolicy.audioPairIndex(emptyList(), audio, video1080.copy(ext = "webm")),
        )
        // Nothing AAC to prefer: fall back to the best track.
        assertEquals(0, FormatSelectionPolicy.audioPairIndex(emptyList(), listOf(audioOpus), video1080))
        // The user's own audio choice always wins.
        assertEquals(0, FormatSelectionPolicy.audioPairIndex(listOf(0), audio, video1080))
    }

    @Test
    fun `picking a video only format adds the matching audio in the picker`() {
        val info = VideoInfo(formats = listOf(video1080, video720, audioOpus, audioM4a), duration = 100.0)
        val state = FormatPickerState.create(info, mp4Output = true)
        val index = state.videoOnlyFormats.indexOf(video1080)
        val picked = state.toggleVideoOnly(index)
        assertTrue(picked.isMergingVideoAndAudio)
        val audio = picked.selectedAudioOnlyFormats.map { picked.audioOnlyFormats[it].formatId }
        assertEquals(listOf("140"), audio)
    }
}
