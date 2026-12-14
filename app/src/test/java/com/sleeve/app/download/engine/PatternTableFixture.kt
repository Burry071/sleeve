package com.sleeve.app.download.engine

import java.io.File

/** Points the browser's URL table at the shipped asset, which a JVM test cannot read through Android. */
internal fun installUrlPatternTable() {
    val file =
        listOf("src/main/assets/ytdlp_patterns.txt", "app/src/main/assets/ytdlp_patterns.txt")
            .map(::File)
            .first { it.isFile }
    YtdlpUrlPatterns.useTable { file.inputStream() }
}
