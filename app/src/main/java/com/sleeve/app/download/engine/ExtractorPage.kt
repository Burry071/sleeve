package com.sleeve.app.download.engine

import com.sleeve.app.util.isYouTubePlaylistUrl
import com.sleeve.app.util.isYouTubeUrl
import com.sleeve.app.util.youTubeIdFrom
import java.net.URI

private val NON_CONTENT_SEGMENTS =
    setOf(
        "login",
        "signin",
        "sign-in",
        "signup",
        "sign-up",
        "register",
        "search",
        "explore",
        "about",
        "privacy",
        "terms",
        "tos",
        "home",
        "feed",
        "settings",
        "account",
        "accounts",
        "help",
        "support",
        "download",
        "premium",
        "pricing",
        "jobs",
        "careers",
        "discover",
        "trending",
        "charts",
    )

private val STATIC_EXTENSIONS =
    setOf(
        "js",
        "css",
        "png",
        "jpg",
        "jpeg",
        "gif",
        "svg",
        "webp",
        "ico",
        "woff",
        "woff2",
        "map",
        "json",
    )

/**
 * True when [url] is a public http(s) page yt-dlp should download directly.
 * YouTube matches watch, shorts, youtu.be, embed, live, and playlist URLs.
 * Other known extractor sites match a content path. Homepages, search, and
 * any address the SSRF guard rejects do not match.
 */
internal fun isExtractorPageUrl(url: String): Boolean {
    if (!isAllowedBrowserNavigationUrl(url)) return false
    // Offers are download targets, so they keep the DNS-resolving check: a
    // hostname that answers with a private address is not offered.
    if (!isSafeRemoteUrl(url)) return false
    if (youTubeIdFrom(url) != null) return true
    if (isYouTubePlaylistUrl(url)) return true
    if (isYouTubeUrl(url)) return false
    val uri = runCatching { URI(url.trim()) }.getOrNull() ?: return false
    val host = uri.host?.lowercase()?.trimEnd('.') ?: return false
    if (host.isEmpty() || !StreamClassifier.isKnownExtractorHost(host)) return false
    return hasExtractorContentPath(uri)
}

/** In-memory offer for a yt-dlp page. [pageUrl] marks a different iframe URL. */
internal fun extractorPageCapture(
    url: String,
    pageUrl: String = "",
    userAgent: String = "",
    detectedAtMs: Long = System.currentTimeMillis(),
): StreamCapture? {
    if (!isExtractorPageUrl(url)) return null
    val trimmed = url.trim()
    val embedded =
        pageUrl.isNotBlank() &&
            isAllowedBrowserNavigationUrl(pageUrl) &&
            !isSameDocument(trimmed, pageUrl)
    return StreamCapture(
        url = trimmed,
        mediaKind = StreamMediaKind.PAGE,
        referer = if (embedded) pageUrl.trim() else "",
        origin = SessionHeaderVault.normalizeOrigin(trimmed).orEmpty(),
        userAgent = userAgent.replace("\r", "").replace("\n", "").trim(),
        label =
            when {
                !embedded -> "This page"
                isYouTubeUrl(trimmed) -> "Embedded YouTube video"
                else -> "Embedded player"
            },
        detectedAtMs = detectedAtMs,
        embedded = embedded,
    )
}

private fun hasExtractorContentPath(uri: URI): Boolean {
    val segments = uri.path.orEmpty().split('/').map { it.trim() }.filter { it.isNotEmpty() }
    if (segments.isEmpty()) {
        val query = uri.rawQuery.orEmpty()
        return queryHasId(query, "v") || queryHasId(query, "list") || queryHasId(query, "id")
    }
    val last = segments.last().lowercase()
    val ext = if ('.' in last) last.substringAfterLast('.') else ""
    if (ext in STATIC_EXTENSIONS) return false
    return segments.any { it.lowercase() !in NON_CONTENT_SEGMENTS }
}

private fun queryHasId(rawQuery: String, key: String): Boolean {
    val value =
        rawQuery.split('&').firstOrNull { it.startsWith("$key=") }?.substringAfter('=')
            ?: return false
    return value.length >= 2
}
