package com.sleeve.app.download.engine

import java.io.File

/**
 * Package folders, under youtubedl-android's extracted packages, whose `usr/lib` the bundled
 * ffmpeg needs. The ffmpeg package does not carry everything it links: libc++_shared.so
 * (for librubberband), libcrypto.so.3, libexpat.so.1 and the libandroid-* shims ship only in the
 * python package. ffmpeg comes first so its own copies of the few libraries both carry win.
 */
internal val FFMPEG_LIBRARY_PACKAGES = listOf("ffmpeg", "python")

/**
 * `LD_LIBRARY_PATH` for running the bundled ffmpeg outside yt-dlp. With the ffmpeg package
 * alone the linker stops at "CANNOT LINK EXECUTABLE ... libc++_shared.so not found", and the
 * caller sees only a non-zero exit.
 */
internal fun ffmpegLibraryPath(noBackupDir: File): String =
    FFMPEG_LIBRARY_PACKAGES.joinToString(File.pathSeparator) { name ->
        File(noBackupDir, "youtubedl-android/packages/$name/usr/lib").absolutePath
    }
