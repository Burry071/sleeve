package com.sleeve.app.download.engine

import com.sleeve.app.download.CompletedNote
import com.sleeve.app.download.model.DownloadPreferencesFactory
import com.sleeve.app.util.M4bExportResult
import com.sleeve.app.util.M4bPlan
import com.sleeve.app.util.M4bTags
import com.sleeve.app.util.VideoInfo
import com.sleeve.app.util.m4bExportPreflight
import java.io.File
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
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

    private val catalogTags =
        CatalogTags(
            title = "Nikes",
            artist = "Frank Ocean",
            album = "Blonde",
            track = 2,
            coverUrl = "https://example.invalid/cover.jpg",
        )

    @Test
    fun `catalogue tags skip on a 16 KB page device before creating side files`() {
        val dir = Files.createTempDirectory("art-16kb").toFile()
        val work = File(dir, "work").apply { mkdirs() }
        val file = File(dir, "song.mp3").apply { writeBytes(byteArrayOf(1, 2, 3)) }
        val warnings = mutableListOf<String>()
        assertFalse(
            CatalogArt.embed(
                ffmpeg = File(dir, "libffmpeg.so").absolutePath,
                environment = emptyMap(),
                file = file,
                tags = catalogTags,
                image = null,
                workDir = work,
                logWarn = { warnings += it },
                pageSizeBytes = 16_384L,
            )
        )
        assertTrue(warnings.any { it.contains("16 KB") })
        assertFalse(warnings.any { it.contains("libffmpeg.so") })
        assertEquals(listOf<Byte>(1, 2, 3), file.readBytes().toList())
        assertEquals(listOf("song.mp3"), dir.list()!!.filter { it != "work" }.sorted())
        assertEquals(emptyList<String>(), work.list()!!.toList())
    }

    @Test
    fun `catalogue tags still reach ffmpeg on a 4 KB page device`() {
        val dir = Files.createTempDirectory("art-4kb").toFile()
        val work = File(dir, "work").apply { mkdirs() }
        val file = File(dir, "song.mp3").apply { writeBytes(byteArrayOf(1, 2, 3)) }
        val warnings = mutableListOf<String>()
        assertFalse(
            CatalogArt.embed(
                ffmpeg = File(dir, "missing-ffmpeg").absolutePath,
                environment = emptyMap(),
                file = file,
                tags = catalogTags,
                image = null,
                workDir = work,
                logWarn = { warnings += it },
                pageSizeBytes = 4096L,
            )
        )
        assertFalse(warnings.any { it.contains("16 KB") })
        assertEquals(listOf<Byte>(1, 2, 3), file.readBytes().toList())
        assertEquals(emptyList<String>(), work.list()!!.toList())
    }

    private fun planFor(source: File) =
        M4bPlan(
            source = source,
            chapters = emptyList(),
            tags = M4bTags(
                title = "Book",
                artist = "Author",
                albumArtist = "",
                album = "",
                track = 1,
            ),
            copyAudio = true,
            ownedDir = false,
        )

    @Test
    fun `m4b export preflight refuses on a 16 KB page device with the existing failure note`() {
        val source = File.createTempFile("book-16kb", ".m4a").apply {
            writeBytes(byteArrayOf(1, 2, 3))
            deleteOnExit()
        }
        val plan = planFor(source)
        val warnings = mutableListOf<String>()
        val result =
            m4bExportPreflight(
                plan = plan,
                isActive = { true },
                logWarn = { warnings += it },
                pageSizeBytes = 16_384L,
            )
        assertEquals(M4bExportResult.Failed, result)
        assertEquals(CompletedNote.M4B_NOT_EXPORTED, result?.noteOnFailure())
        assertTrue(warnings.any { it.contains("16 KB") })
        assertFalse(plan.scratch.exists())
    }

    @Test
    fun `m4b export preflight proceeds on a 4 KB page device`() {
        val source = File.createTempFile("book-4kb", ".m4a").apply {
            writeBytes(byteArrayOf(1, 2, 3))
            deleteOnExit()
        }
        val warnings = mutableListOf<String>()
        assertNull(
            m4bExportPreflight(
                plan = planFor(source),
                isActive = { true },
                logWarn = { warnings += it },
                pageSizeBytes = 4096L,
            )
        )
        assertTrue(warnings.isEmpty())
    }

    @Test
    fun `nm3u8 handoff is skipped on a 16 KB page device and kept on 4 KB`() {
        assertFalse(Nm3u8TransferEngine.canRunOnPageSize(16_384L))
        assertFalse(Nm3u8TransferEngine.canRunOnPageSize(65_536L))
        assertTrue(Nm3u8TransferEngine.canRunOnPageSize(4096L))
        assertTrue(Nm3u8TransferEngine.canRunOnPageSize(null))
        assertTrue(Nm3u8TransferEngine.canRunOnPageSize())
    }
}
