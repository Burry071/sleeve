package com.junkfood.seal.download.engine

import java.net.URI

/**
 * Lightweight, zero-network ad/tracker/telemetry filter for the in-app stream
 * sniffer browser and capture ranker.
 */
object SniffAdBlocker {

    private val BLOCKED_DOMAINS: Set<String> =
        setOf(
            "doubleclick.net",
            "googlesyndication.com",
            "googleadservices.com",
            "googletagmanager.com",
            "google-analytics.com",
            "adservice.google.com",
            "ads.youtube.com",
            "adnxs.com",
            "criteo.com",
            "taboola.com",
            "outbrain.com",
            "pubmatic.com",
            "rubiconproject.com",
            "openx.net",
            "casalemedia.com",
            "amazon-adsystem.com",
            "scorecardresearch.com",
            "quantserve.com",
            "facebook.net",
            "connect.facebook.net",
            "analytics.tiktok.com",
            "ads.twitter.com",
            "adsystem.com",
            "moatads.com",
            "imasdk.googleapis.com",
            "vungle.com",
            "applovin.com",
            "unityads.unity3d.com",
            "adsrvr.org",
            "popads.net",
            "exoclick.com",
            "trafficjunky.net",
            "juicyads.com",
            "propellerads.com",
            "mgid.com",
        )

    private val BLOCKED_URL_PATTERNS: List<String> =
        listOf(
            "/pagead/",
            "/ads/vast",
            "/vpaid/",
            "/pixel.gif",
            "/beacon",
            "/telemetry",
            "/pre-roll",
            "/preroll",
        )

    /** Exact domain or subdomain match, case-insensitive, trailing-dot stripped. */
    fun isBlockedAdOrTrackerHost(host: String): Boolean {
        val normalized = host.trim().lowercase().trimEnd('.')
        if (normalized.isEmpty()) return false
        return BLOCKED_DOMAINS.any { domain ->
            normalized == domain || normalized.endsWith(".$domain")
        }
    }

    /**
     * Checks whether [url] targets a known ad/tracker host or matches obvious
     * ad/beacon/pre-roll URL path patterns.
     */
    fun isBlockedAdOrTrackerUrl(url: String): Boolean {
        val trimmed = url.trim()
        if (trimmed.isEmpty()) return false

        val uri = runCatching { URI(trimmed) }.getOrNull()
        val host =
            uri?.host
                ?: run {
                    val schemeEnd = trimmed.indexOf("://")
                    if (schemeEnd > 0) {
                        val afterScheme = trimmed.substring(schemeEnd + 3)
                        val authEnd =
                            afterScheme.indexOfAny(charArrayOf('/', '?', '#')).let {
                                if (it == -1) afterScheme.length else it
                            }
                        afterScheme
                            .substring(0, authEnd)
                            .substringAfterLast('@')
                            .substringBefore(':')
                    } else {
                        ""
                    }
                }
        if (isBlockedAdOrTrackerHost(host)) return true

        val pathAndQuery =
            if (uri != null) {
                buildString {
                    append(uri.rawPath.orEmpty())
                    val query = uri.rawQuery
                    if (!query.isNullOrEmpty()) {
                        append('?')
                        append(query)
                    }
                }
            } else {
                val schemeEnd = trimmed.indexOf("://")
                if (schemeEnd > 0) {
                    val afterScheme = trimmed.substring(schemeEnd + 3)
                    val slashIdx = afterScheme.indexOf('/')
                    if (slashIdx >= 0) afterScheme.substring(slashIdx) else ""
                } else {
                    trimmed
                }
            }.lowercase()

        return BLOCKED_URL_PATTERNS.any { pattern -> pattern in pathAndQuery }
    }
}
