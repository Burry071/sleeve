package com.sleeve.app

import java.io.File

/**
 * Reads main sources by their path under com/sleeve/app, joined in the given order. Line endings
 * are normalized to \n so text matches behave the same on a Windows checkout (autocrlf).
 */
internal fun sourceOf(vararg paths: String): String =
    paths.joinToString("\n") {
        File("src/main/java/com/sleeve/app/" + it).readText().replace("\r\n", "\n")
    }

/** The downloads screen and the files split out of it. */
internal fun downloadsPageSource(): String =
    sourceOf(
        "ui/page/downloadv2/DownloadPageV2.kt",
        "ui/page/downloadv2/DownloadTabRow.kt",
        "ui/page/downloadv2/DownloadsEmptyState.kt",
        "ui/page/downloadv2/PlaylistTransition.kt",
    )
