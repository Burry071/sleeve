package com.sleeve.app.download.engine

import android.system.Os
import android.system.OsConstants

internal const val PAGE_SIZE_16_KB = 16 * 1024L

/**
 * The kernel page size in bytes, or null when the platform cannot report it
 * (JVM unit tests, or a failed sysconf call).
 */
internal fun systemPageSizeBytes(): Long? =
    runCatching { Os.sysconf(OsConstants._SC_PAGESIZE) }
        .getOrNull()
        ?.takeIf { it > 0L }

/**
 * True on a 16 KB page-size device. The bundled FFmpeg links the webp libraries
 * (`libwebp`, `libsharpyuv`, ...), which are still aligned to 0x1000; on a 16 KB
 * page device the dynamic linker kills the process with SIGSEGV (SEGV_ACCERR)
 * before ffmpeg reads its arguments, so callers skip starting it.
 */
internal fun is16KbPageSize(pageSizeBytes: Long? = systemPageSizeBytes()): Boolean =
    pageSizeBytes != null && pageSizeBytes >= PAGE_SIZE_16_KB
