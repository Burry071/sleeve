package com.sleeve.app.download.engine

import com.sleeve.app.util.DownloadType
import com.sleeve.app.util.isYouTubePlaylistUrl
import com.sleeve.app.util.isYouTubeUrl
import com.sleeve.app.util.youTubeIdFrom
import java.net.URI

/** Spotify links go to the app's own resolver, not to yt-dlp, so they have no extractor pattern. */
private val SPOTIFY_CONTENT =
    Regex("^https?://open\\.spotify\\.com/(?:intl-[a-z]+/)?(?:track|album|playlist|episode|show)/[A-Za-z0-9]+")

/** Path parts that name a sign-in or consent step, never a video. */
private val AUTH_SEGMENTS =
    setOf("login", "signin", "sign-in", "signup", "sign-up", "register", "auth", "oauth", "oauth2", "consent", "sso", "logout")

/**
 * True when [url] is a public http(s) page yt-dlp should download directly.
 * YouTube matches watch, shorts, youtu.be, embed, live, and playlist URLs.
 * Any other site needs a yt-dlp extractor pattern ([YtdlpUrlPatterns]) to match the address,
 * so homepages, search, sign-in and consent pages, and any address the SSRF guard rejects,
 * do not match.
 */
internal fun isExtractorPageUrl(url: String): Boolean {
    if (!isAllowedBrowserNavigationUrl(url, resolveDns = false)) return false
    // Offers are download targets, so they keep the DNS-resolving check: a
    // hostname that answers with a private address is not offered.
    if (!isSafeRemoteUrl(url)) return false
    if (youTubeIdFrom(url) != null) return true
    if (isYouTubePlaylistUrl(url)) return true
    if (isYouTubeUrl(url)) return false
    if (SPOTIFY_CONTENT.containsMatchIn(url.trim())) return true
    val host = hostOf(url) ?: return false
    // The short list answers without touching the table; the table covers every other
    // site yt-dlp has an extractor for.
    if (!StreamClassifier.isKnownExtractorHost(host) && !YtdlpSites.isSupported(host)) return false
    if (hasAuthSegment(url)) return false
    return YtdlpUrlPatterns.matches(url)
}

internal fun hasAuthSegment(url: String): Boolean =
    runCatching { URI(url.trim()).path }
        .getOrNull()
        .orEmpty()
        .split('/')
        .any { it.lowercase() in AUTH_SEGMENTS }

/** An offer for a yt-dlp page. [pageUrl] is the page that embeds [url], when they differ. */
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
            isAllowedBrowserNavigationUrl(pageUrl, resolveDns = false) &&
            !isSameDocument(trimmed, pageUrl)
    return StreamCapture(
        url = trimmed,
        mediaKind = StreamMediaKind.PAGE,
        referer = if (embedded) pageUrl.trim() else "",
        origin = SessionHeaderVault.normalizeOrigin(trimmed).orEmpty(),
        userAgent = headerValueOrNull(userAgent).orEmpty(),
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

/** Sites whose pages are songs or podcasts first; a browser grab there starts on Audio. */
private val AUDIO_FIRST_HOSTS =
    setOf("music.youtube.com", "soundcloud.com", "bandcamp.com", "mixcloud.com", "audiomack.com")

/**
 * The type the configure sheet opens on for a page grabbed in the browser: a video page
 * offers video, whatever the last paste used.
 */
internal fun browserSheetType(url: String): DownloadType {
    val host =
        runCatching { URI(url.trim()).host }.getOrNull()?.lowercase()?.removePrefix("www.").orEmpty()
    val audioFirst = AUDIO_FIRST_HOSTS.any { host == it || host.endsWith(".$it") }
    return if (audioFirst) DownloadType.Audio else DownloadType.Video
}

private fun isAudioFirstHost(url: String): Boolean {
    val host =
        runCatching { URI(url.trim()).host }.getOrNull()?.lowercase()?.removePrefix("www.").orEmpty()
    return AUDIO_FIRST_HOSTS.any { host == it || host.endsWith(".$it") }
}

/**
 * The format the configure sheet opens on for links that arrived by paste, share or the
 * browser. The caller's [preferred] type stays; with none a music site opens on Audio and any
 * other link on [stored], the last type used. Whether the link is a list is not decided here:
 * yt-dlp answers that when the link is resolved.
 */
internal fun linkSheetType(
    urls: List<String>?,
    preferred: DownloadType?,
    stored: DownloadType?,
): DownloadType? {
    val links = urls.orEmpty().filter { it.isNotBlank() }
    if (preferred != null) return preferred
    if (links.size == 1 && isAudioFirstHost(links.single())) return DownloadType.Audio
    return stored
}
