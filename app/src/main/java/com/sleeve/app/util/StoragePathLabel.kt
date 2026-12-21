package com.sleeve.app.util

private val SHARED_STORAGE_PREFIX =
    Regex("""^(?:/storage/emulated/\d+|/storage/self/primary|/sdcard)/""")

/**
 * How a folder is shown in settings: `/storage/emulated/0/Download/Sleeve` reads as
 * `Downloads/Sleeve`. Folders outside shared storage (SD card, app-private) keep the full path,
 * because dropping their root would make two different places look the same.
 */
fun displayStoragePath(path: String): String {
    val relative = SHARED_STORAGE_PREFIX.find(path)?.let { path.substring(it.range.last + 1) }
    if (relative.isNullOrBlank()) return path
    val trimmed = relative.trimEnd('/')
    return if (trimmed == "Download" || trimmed.startsWith("Download/")) {
        "Downloads" + trimmed.removePrefix("Download")
    } else {
        trimmed
    }
}
