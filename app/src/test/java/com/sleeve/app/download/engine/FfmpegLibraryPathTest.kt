package com.sleeve.app.download.engine

import com.sleeve.app.sourceOf
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The bundled ffmpeg links libc++_shared.so (through librubberband), libcrypto.so.3 and the
 * libandroid-* shims, and only the python package ships them. A path holding the ffmpeg package
 * alone made every ffmpeg run Sleeve starts itself fail with "CANNOT LINK EXECUTABLE".
 */
class FfmpegLibraryPathTest {
    private val noBackup = File("/data/data/com.sleeve.app/no_backup")

    private fun dir(name: String) =
        File(noBackup, "youtubedl-android/packages/$name/usr/lib").absolutePath

    @Test
    fun `the path holds the ffmpeg package first and then the python package`() {
        val entries = ffmpegLibraryPath(noBackup).split(File.pathSeparator)
        assertEquals(listOf(dir("ffmpeg"), dir("python")), entries)
    }

    @Test
    fun `the package that ships libc++_shared so is on the path`() {
        assertTrue(dir("python") in ffmpegLibraryPath(noBackup).split(File.pathSeparator))
    }

    private val launchSites =
        listOf(
            "download/engine/EngineSupport.kt",
            "download/engine/Nm3u8TransferEngine.kt",
            "download/TaskWorker.kt",
            "util/M4bExport.kt",
        )

    @Test
    fun `every place Sleeve starts ffmpeg itself uses the shared path`() {
        for (path in launchSites) {
            val source = sourceOf(path)
            assertTrue(path, source.contains("ffmpegLibraryPath("))
            assertFalse(path, source.contains("packages/ffmpeg/usr/lib"))
        }
    }

    @Test
    fun `no main source builds an ffmpeg-only library path by hand`() {
        val offenders =
            File("src/main/java/com/sleeve/app")
                .walkTopDown()
                .filter { it.isFile && it.extension == "kt" && it.name != "FfmpegLibraryPath.kt" }
                .filter { it.readText().contains("packages/ffmpeg/usr/lib") }
                .map { it.name }
                .toList()
        assertEquals(emptyList<String>(), offenders)
    }
}
