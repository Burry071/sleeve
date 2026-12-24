package com.sleeve.app.download.engine

import com.sleeve.app.download.model.DownloadPreferencesFactory
import com.sleeve.app.util.VideoInfo
import java.io.File
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * On 16 KB page-size devices the bundled FFmpeg crashes in the dynamic linker
 * (its webp libraries are 0x1000-aligned), so metadata embedding skips the
 * spawn and returns false; callers already map that to the user-facing
 * "Metadata could not be embedded; the file was saved" note.
 */
class PageSizeTest {
    @Test
    fun `is16KbPageSize is true only at or above 16384 bytes`() {
        assertFalse(is16KbPageSize(null))
        assertFalse(is16KbPageSize(0L))
        assertFalse(is16KbPageSize(4096L))
        assertFalse(is16KbPageSize(8192L))
        assertFalse(is16KbPageSize(16_383L))
        assertTrue(is16KbPageSize(16_384L))
        assertTrue(is16KbPageSize(65_536L))
    }

    @Test
    fun `default page-size lookup returns false on the JVM instead of throwing`() {
        assertFalse(is16KbPageSize())
    }

    @Test
    fun `metadata embedding skips on a 16 KB page device before touching ffmpeg`() {
        val file = File.createTempFile("sleeve-meta-16kb", ".mp4").apply { deleteOnExit() }
        val warnings = mutableListOf<String>()
        assertFalse(
            embedMetadataWithFfmpegImpl(
                filePath = file.absolutePath,
                videoInfo = VideoInfo(id = "1", title = "clip"),
                preferences = DownloadPreferencesFactory.EMPTY,
                nativeLibDir = null,
                libraryPath = "",
                logWarn = { warnings += it },
                pageSizeBytes = 16_384L,
            )
        )
        assertTrue(warnings.any { it.contains("16 KB") })
        assertFalse(warnings.any { it.contains("libffmpeg.so") })
    }

    @Test
    fun `direct images still succeed without warnings on a 16 KB page device`() {
        val warnings = mutableListOf<String>()
        assertTrue(
            embedMetadataWithFfmpegImpl(
                filePath = "/tmp/photo.webp",
                videoInfo = VideoInfo(id = "2", title = "photo"),
                preferences = DownloadPreferencesFactory.EMPTY,
                nativeLibDir = null,
                libraryPath = "",
                logWarn = { warnings += it },
                pageSizeBytes = 16_384L,
            )
        )
        assertTrue(warnings.isEmpty())
    }

    @Test
    fun `metadata embedding still reaches ffmpeg on a 4 KB page device`() {
        val file = File.createTempFile("sleeve-meta-4kb", ".mp4").apply { deleteOnExit() }
        val warnings = mutableListOf<String>()
        assertFalse(
            embedMetadataWithFfmpegImpl(
                filePath = file.absolutePath,
                videoInfo = VideoInfo(id = "3", title = "clip"),
                preferences = DownloadPreferencesFactory.EMPTY,
                nativeLibDir = null,
                libraryPath = "",
                logWarn = { warnings += it },
                pageSizeBytes = 4096L,
            )
        )
        assertTrue(warnings.any { it.contains("libffmpeg.so") })
    }
}
