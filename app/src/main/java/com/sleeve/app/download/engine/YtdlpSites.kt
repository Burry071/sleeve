package com.sleeve.app.download.engine

import com.sleeve.app.App

/**
 * Hosts yt-dlp has an extractor for, from assets/ytdlp_sites.txt (made by
 * scripts/gen_ytdlp_sites.py). Read the first time the browser asks, never at startup.
 */
object YtdlpSites {
    private val hosts: Set<String> by lazy {
        runCatching {
                App.context.assets.open("ytdlp_sites.txt").bufferedReader().useLines { parse(it) }
            }
            .getOrDefault(emptySet())
    }

    fun isSupported(host: String): Boolean = matches(hosts, host)

    internal fun parse(lines: Sequence<String>): Set<String> =
        lines.map { it.trim().lowercase() }.filter { it.isNotEmpty() && !it.startsWith("#") }.toHashSet()

    /** The host or any parent domain is in [table]; a bare TLD never matches. */
    internal fun matches(table: Set<String>, host: String): Boolean {
        var h = host.trim().lowercase().trimEnd('.').removePrefix("www.")
        while (h.contains('.')) {
            if (h in table) return true
            h = h.substringAfter('.')
        }
        return false
    }
}
