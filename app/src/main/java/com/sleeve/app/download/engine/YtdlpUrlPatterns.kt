package com.sleeve.app.download.engine

import com.sleeve.app.App
import java.io.InputStream
import java.util.regex.Pattern

/**
 * The URL patterns yt-dlp's extractors accept, from assets/ytdlp_patterns.txt (made by
 * scripts/gen_ytdlp_patterns.py). A page is offered for download only when one of them matches
 * its address, so a site's home, search and sign-in pages never count. Read the first time the
 * browser asks, never at startup.
 */
object YtdlpUrlPatterns {
    private var openTable: () -> InputStream = { App.context.assets.open("ytdlp_patterns.txt") }

    @Volatile private var loaded: List<Pattern>? = null

    private fun table(): List<Pattern> =
        loaded
            ?: runCatching { openTable().bufferedReader().useLines { parse(it) } }
                .getOrDefault(emptyList())
                .also { loaded = it }

    /** Reads the table from [open] instead of the app assets, for tests that run off-device. */
    internal fun useTable(open: () -> InputStream) {
        openTable = open
        loaded = null
    }

    fun matches(url: String): Boolean = matches(table(), url)

    /** One pattern per line, after the extractor name and a tab. A line that does not compile is skipped. */
    internal fun parse(lines: Sequence<String>): List<Pattern> =
        lines
            .mapNotNull { line ->
                line.substringAfter('\t', "").takeIf { it.isNotEmpty() }?.let {
                    runCatching { Pattern.compile(it) }.getOrNull()
                }
            }
            .toList()

    /** Anchored at the start of [url], like yt-dlp's own re.match. */
    internal fun matches(table: List<Pattern>, url: String): Boolean {
        val text = lowercaseOrigin(url.trim())
        return table.any { it.matcher(text).lookingAt() }
    }

    private val ORIGIN = Regex("^([a-zA-Z][a-zA-Z0-9+.-]*://)([^/?#]*)")

    /** Scheme and host are case-insensitive; the patterns are written for lowercase. */
    private fun lowercaseOrigin(url: String): String {
        val origin = ORIGIN.find(url) ?: return url
        return origin.value.lowercase() + url.substring(origin.range.last + 1)
    }
}
