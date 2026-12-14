package com.sleeve.app.download.engine

import java.io.InputStream
import java.util.regex.Pattern

/**
 * Which video a page URL names, as yt-dlp's own extractor table sees it: the extractor plus the
 * id groups it captures. The same video reached as m.youtube.com/watch?v=X, youtube.com/watch?v=X
 * and youtu.be/X gets one key, so the browser's stream sheet lists it once. Works for every site
 * in the table (vimeo.com/N and player.vimeo.com/video/N, twitter.com and x.com, dai.ly and
 * dailymotion.com), not only YouTube.
 *
 * Groups that echo part of the URL (the host or a path piece) differ between the aliases and are
 * left out; groups that are the id itself are kept.
 */
object PageIdentity {
    internal data class Row(val name: String, val pattern: Pattern)

    private var openTable: () -> InputStream = {
        com.sleeve.app.App.context.assets.open("ytdlp_patterns.txt")
    }

    @Volatile private var loaded: List<Row>? = null

    private fun table(): List<Row> =
        loaded
            ?: runCatching { openTable().bufferedReader().useLines { parse(it) } }
                .getOrDefault(emptyList())
                .also { loaded = it }

    /** Reads the table from [open] instead of the app assets, for tests that run off-device. */
    internal fun useTable(open: () -> InputStream) {
        openTable = open
        loaded = null
    }

    internal fun parse(lines: Sequence<String>): List<Row> =
        lines
            .mapNotNull { line ->
                val tab = line.indexOf('	')
                if (tab <= 0 || tab == line.length - 1) return@mapNotNull null
                runCatching { Row(line.substring(0, tab), Pattern.compile(line.substring(tab + 1))) }
                    .getOrNull()
            }
            .toList()

    private val PLAYLIST_EXTRACTOR = Regex("playlist|album|list$|set$|show|series|tab|channel", RegexOption.IGNORE_CASE)

    /** True when one of yt-dlp's site extractors (not the generic one) accepts [url]. */
    fun hasExtractor(url: String): Boolean = hasExtractor(table(), url)

    internal fun hasExtractor(rows: List<Row>, url: String): Boolean {
        val lowered = lowercaseOrigin(url.trim())
        return rows.any { row ->
            runCatching { row.pattern.matcher(lowered).lookingAt() }.getOrDefault(false)
        }
    }

    /**
     * "extractor:id" for a page one of yt-dlp's single-item extractors accepts, or null when the
     * table is missing, nothing matches, or the match captures no id.
     */
    fun keyOf(url: String): String? = keyOf(table(), url)

    internal fun keyOf(rows: List<Row>, url: String): String? {
        val lowered = lowercaseOrigin(url.trim())
        for (row in rows) {
            if (PLAYLIST_EXTRACTOR.containsMatchIn(row.name)) continue
            val m = runCatching { row.pattern.matcher(lowered) }.getOrNull() ?: continue
            if (!runCatching { m.lookingAt() }.getOrDefault(false)) continue
            val ids =
                (1..m.groupCount()).mapNotNull { g ->
                    val value = m.group(g) ?: return@mapNotNull null
                    if (value.isEmpty()) return@mapNotNull null
                    // A group that is a piece of the address itself (scheme, host, path prefix)
                    // is not the id.
                    if (lowered.contains(value) && (value.contains('/') || value.contains('.'))) {
                        return@mapNotNull null
                    }
                    value
                }
            if (ids.isEmpty()) return null
            return row.name.lowercase() + ":" + ids.joinToString(":")
        }
        return null
    }

    private val ORIGIN = Regex("^([a-zA-Z][a-zA-Z0-9+.-]*://)([^/?#]*)")

    private fun lowercaseOrigin(url: String): String {
        val origin = ORIGIN.find(url) ?: return url
        return origin.value.lowercase() + url.substring(origin.range.last + 1)
    }
}
