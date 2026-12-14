package com.sleeve.app.download.engine

import java.net.URI
import java.net.URLDecoder
import kotlin.math.ln

data class RankedStreamBuckets(
    val primary: List<StreamCapture>,
    val other: List<StreamCapture>,
    /** Players embedded in the page, such as a YouTube trailer. Never ranked above [primary]. */
    val embedded: List<StreamCapture> = emptyList(),
) {
    /**
     * Rows the sheet shows when it opens, and the number on the pill. Other files sit behind a
     * toggle, so they only count when nothing else was found.
     */
    val offerCount: Int
        get() = if (primary.isEmpty() && embedded.isEmpty()) other.size else primary.size + embedded.size
}

/**
 * Classifies, deduplicates, partitions, and ranks intercepted network media
 * requests for the in-app stream sniffer.
 */
object StreamCaptureRanker {

    const val TINY_VIDEO_THRESHOLD_BYTES: Long = 250L * 1024L

    private val HLS_MIME_TYPES =
        setOf(
            "application/vnd.apple.mpegurl",
            "application/x-mpegurl",
            "audio/mpegurl",
            "audio/x-mpegurl",
        )

    private const val DASH_MIME_TYPE = "application/dash+xml"

    private val IGNORED_EXTENSIONS =
        setOf(
            "ts",
            "m4s",
            "cmfv",
            "cmfa",
            "vtt",
            "srt",
            "jpg",
            "jpeg",
            "png",
            "webp",
            "gif",
            "svg",
            "js",
            "css",
            "woff",
            "woff2",
            "ico",
            "json",
        )

    private val MP4_VIDEO_EXTENSIONS =
        setOf("mp4", "m4v", "mov", "webm", "mkv")

    private val AUDIO_EXTENSIONS =
        setOf("m4a", "mp3", "opus", "ogg", "aac", "flac", "wav")

    private val AD_OR_PREROLL_TOKEN_REGEX =
        Regex(
            """(?:^|[/?&_=-])(preroll|pre-roll|adbreak|vast|pixel|beacon)(?:$|[/?&_=.-])""",
            RegexOption.IGNORE_CASE,
        )

    private val TRAILER_TOKEN_REGEX =
        Regex("""(?:^|[/_.-])(trailers?|previews?|teasers?)(?:$|[/_.-])""", RegexOption.IGNORE_CASE)

    private val MANIFEST_TOKEN_REGEX =
        Regex(
            """(?:^|[/?&_=.-])(hls|dash|m3u8|mpd|manifest|playlist|master)(?:$|[/?&_=.-])""",
            RegexOption.IGNORE_CASE,
        )

    private val PAGE_EXTENSIONS = setOf("html", "htm", "xml", "txt")

    private val MASTER_PLAYLIST_REGEX =
        Regex(
            """(?:^|[/?&_=-])(master|index|playlist|manifest)(?:$|[/?&_=.-])""",
            RegexOption.IGNORE_CASE,
        )

    private val RES_2160_REGEX =
        Regex("""(?:^|[^0-9a-z])(2160p?|4k|uhd)(?:$|[^0-9a-z])""", RegexOption.IGNORE_CASE)
    private val RES_1440_REGEX =
        Regex("""(?:^|[^0-9a-z])(1440p?|2k)(?:$|[^0-9a-z])""", RegexOption.IGNORE_CASE)
    private val RES_1080_REGEX =
        Regex("""(?:^|[^0-9a-z])(1080p?|fhd)(?:$|[^0-9a-z])""", RegexOption.IGNORE_CASE)
    private val RES_720_REGEX =
        Regex("""(?:^|[^0-9a-z])(720p?)(?:$|[^0-9a-z])""", RegexOption.IGNORE_CASE)
    private val RES_480_REGEX =
        Regex("""(?:^|[^0-9a-z])(480p?)(?:$|[^0-9a-z])""", RegexOption.IGNORE_CASE)
    private val RES_360_REGEX =
        Regex("""(?:^|[^0-9a-z])(360p?)(?:$|[^0-9a-z])""", RegexOption.IGNORE_CASE)
    private val RES_240_REGEX =
        Regex("""(?:^|[^0-9a-z])(240p?)(?:$|[^0-9a-z])""", RegexOption.IGNORE_CASE)

    fun classifyInterceptedStream(
        url: String,
        requestHeaders: Map<String, String> = emptyMap(),
        responseContentType: String? = null,
        contentLengthBytes: Long = -1L,
        pageUrl: String = "",
        userAgent: String = "",
        detectedAtMs: Long = System.currentTimeMillis(),
    ): StreamCapture? {
        val trimmedUrl = url.trim()
        if (!isSafeRemoteUrl(trimmedUrl)) return null
        // YouTube serves MSE fragments from googlevideo. Those URLs expire,
        // split audio from video, and are not a download. The watch page is.
        if (isYouTubeFragmentCdn(trimmedUrl)) return null

        val cleanPath = extractPath(trimmedUrl)
        val lowerFileName = cleanPath.trimEnd('/').substringAfterLast('/').lowercase()
        val ext =
            if ('.' in lowerFileName) {
                lowerFileName.substringAfterLast('.')
            } else {
                ""
            }

        val mime = responseContentType.orEmpty().substringBefore(';').trim().lowercase()
        val isHlsMime = mime in HLS_MIME_TYPES
        val isDashMime = mime == DASH_MIME_TYPE

        if (ext in IGNORED_EXTENSIONS && !isHlsMime && !isDashMime) {
            return null
        }

        val mediaKind =
            when {
                ext == "m3u8" || isHlsMime -> StreamMediaKind.HLS
                ext == "mpd" || isDashMime -> StreamMediaKind.DASH
                ext in MP4_VIDEO_EXTENSIONS || mime.startsWith("video/") -> StreamMediaKind.MP4
                ext in AUDIO_EXTENSIONS || mime.startsWith("audio/") -> StreamMediaKind.AUDIO
                else -> queryMediaKind(trimmedUrl)
            } ?: return null

        val headerReferer = findHeaderIgnoreCase(requestHeaders, "Referer")
        val resolvedReferer =
            sanitizeLine(headerReferer.ifBlank { pageUrl })
        val headerUserAgent = findHeaderIgnoreCase(requestHeaders, "User-Agent")
        val resolvedUserAgent =
            sanitizeLine(headerUserAgent.ifBlank { userAgent })
        val origin = SessionHeaderVault.normalizeOrigin(trimmedUrl).orEmpty()
        val estimatedSize = if (contentLengthBytes > 0L) contentLengthBytes else -1L
        val label = inferLabel(trimmedUrl, cleanPath, mediaKind)

        return StreamCapture(
            url = trimmedUrl,
            mediaKind = mediaKind,
            referer = resolvedReferer,
            origin = origin,
            userAgent = resolvedUserAgent,
            estimatedSizeBytes = estimatedSize,
            label = label,
            detectedAtMs = detectedAtMs,
            refererFromWebView = sanitizeLine(headerReferer).isNotEmpty(),
        )
    }

    /**
     * An extensionless request whose path or query names a manifest, such as
     * `/api/hls/stream?id=9`. Nothing in the URL proves it is media, so the
     * page probes it (capped) before it is ever listed.
     */
    fun manifestCandidate(
        url: String,
        requestHeaders: Map<String, String> = emptyMap(),
        pageUrl: String = "",
        userAgent: String = "",
        detectedAtMs: Long = System.currentTimeMillis(),
    ): StreamCapture? {
        val trimmedUrl = url.trim()
        if (!isSafeRemoteUrl(trimmedUrl) || isYouTubeFragmentCdn(trimmedUrl)) return null
        val leaf = extractPath(trimmedUrl).trimEnd('/').substringAfterLast('/').lowercase()
        val ext = if ('.' in leaf) leaf.substringAfterLast('.') else ""
        if (
            ext in IGNORED_EXTENSIONS || ext in MP4_VIDEO_EXTENSIONS ||
                ext in AUDIO_EXTENSIONS || ext in PAGE_EXTENSIONS || ext == "m3u8" || ext == "mpd"
        ) {
            return null
        }
        if (!MANIFEST_TOKEN_REGEX.containsMatchIn(extractPathAndQuery(trimmedUrl))) return null
        val headerReferer = findHeaderIgnoreCase(requestHeaders, "Referer")
        return StreamCapture(
            url = trimmedUrl,
            mediaKind = StreamMediaKind.OTHER,
            referer = sanitizeLine(headerReferer.ifBlank { pageUrl }),
            origin = SessionHeaderVault.normalizeOrigin(trimmedUrl).orEmpty(),
            userAgent = sanitizeLine(findHeaderIgnoreCase(requestHeaders, "User-Agent").ifBlank { userAgent }),
            detectedAtMs = detectedAtMs,
            refererFromWebView = sanitizeLine(headerReferer).isNotEmpty(),
        )
    }

    fun rankAndPartition(captures: List<StreamCapture>): RankedStreamBuckets {
        if (captures.isEmpty()) {
            return RankedStreamBuckets(primary = emptyList(), other = emptyList())
        }

        val deduped = LinkedHashMap<String, StreamCapture>()
        for (capture in captures) {
            val key = normalizeUrlKey(capture.url)
            val existing = deduped[key]
            deduped[key] =
                if (existing == null) {
                    capture
                } else {
                    mergeCaptureMetadata(existing, capture)
                }
        }

        val pages = foldSamePage(deduped)

        val variantKeys = pages.values.flatMapTo(HashSet()) { it.variantKeys }
        val drmKeys = deduped.filterValues { it.drm }.keys
        val primary = mutableListOf<StreamCapture>()
        val other = mutableListOf<StreamCapture>()
        val embedded = mutableListOf<StreamCapture>()
        for ((key, found) in pages) {
            // A master whose variant turned out to be DRM is DRM too.
            val capture =
                if (!found.drm && found.variantKeys.any { it in drmKeys }) found.copy(drm = true) else found
            when {
                // A variant of a probed master: the master row already covers it.
                key in variantKeys && capture.variantKeys.isEmpty() -> Unit
                capture.embedded && capture.mediaKind == StreamMediaKind.PAGE ->
                    embedded.add(capture)
                capture.drm || isSecondaryCapture(capture) -> other.add(capture)
                else -> primary.add(capture)
            }
        }

        primary.sortWith(PRIMARY_COMPARATOR)
        embedded.sortWith(PRIMARY_COMPARATOR)
        other.sortWith(
            compareByDescending<StreamCapture> { it.detectedAtMs }
                .thenBy { it.url },
        )

        return RankedStreamBuckets(primary = primary, other = other, embedded = embedded)
    }

    /**
     * Page offers that name the same video under different addresses (m.youtube.com, youtube.com
     * and youtu.be for one watch page) become one row. The page's own offer wins over an embedded
     * one; otherwise the first found stays, so the row the user saw first keeps its place.
     */
    private fun foldSamePage(deduped: LinkedHashMap<String, StreamCapture>): LinkedHashMap<String, StreamCapture> {
        val out = LinkedHashMap<String, StreamCapture>()
        val slotByIdentity = HashMap<String, String>()
        for ((key, capture) in deduped) {
            val identity =
                if (capture.mediaKind == StreamMediaKind.PAGE) PageIdentity.keyOf(capture.url) else null
            val slot = identity?.let(slotByIdentity::get)
            if (identity == null || slot == null) {
                out[key] = capture
                if (identity != null) slotByIdentity[identity] = key
                continue
            }
            val kept = out.getValue(slot)
            val winner = if (kept.embedded && !capture.embedded) capture else kept
            out[slot] =
                winner.copy(
                    drm = kept.drm || capture.drm,
                    pageTitle = winner.pageTitle.ifBlank { kept.pageTitle.ifBlank { capture.pageTitle } },
                )
        }
        return out
    }

    private val PRIMARY_COMPARATOR: Comparator<StreamCapture> =
        compareByDescending<StreamCapture> { qualityScore(it) }
            .thenByDescending { it.estimatedSizeBytes }
            .thenByDescending { mediaKindPriority(it.mediaKind) }
            .thenByDescending { it.detectedAtMs }
            .thenBy { it.url }

    private fun isSecondaryCapture(capture: StreamCapture): Boolean {
        if (capture.mediaKind == StreamMediaKind.PAGE) return false
        if (SniffAdBlocker.isBlockedAdOrTrackerUrl(capture.url)) return true
        val pathAndQuery = extractPathAndQuery(capture.url)
        if (AD_OR_PREROLL_TOKEN_REGEX.containsMatchIn(pathAndQuery)) return true
        if (TRAILER_TOKEN_REGEX.containsMatchIn(extractPath(capture.url))) return true
        if (
            capture.mediaKind == StreamMediaKind.MP4 &&
                capture.estimatedSizeBytes in 1L until TINY_VIDEO_THRESHOLD_BYTES
        ) {
            return true
        }
        return false
    }

    private fun qualityScore(capture: StreamCapture): Long {
        val isManifest =
            capture.mediaKind == StreamMediaKind.HLS ||
                capture.mediaKind == StreamMediaKind.DASH
        val isMaster = isManifest && isMasterPlaylist(capture)
        val resolution = detectResolutionHeight(capture.url, capture.label)

        val base =
            when {
                capture.mediaKind == StreamMediaKind.PAGE -> 6_500L
                isMaster -> 6_000L
                capture.mediaKind == StreamMediaKind.HLS -> 3_100L
                capture.mediaKind == StreamMediaKind.DASH -> 3_100L
                capture.mediaKind == StreamMediaKind.MP4 -> 3_000L
                capture.mediaKind == StreamMediaKind.AUDIO -> 1_500L
                else -> 500L
            }

        val sizeBonus =
            if (capture.estimatedSizeBytes > 0L) {
                val mb = capture.estimatedSizeBytes.toDouble() / (1024.0 * 1024.0)
                (ln(1.0 + mb) * 20.0).toLong().coerceIn(0L, 300L)
            } else {
                0L
            }

        return base + resolution + sizeBonus
    }

    private fun mediaKindPriority(kind: StreamMediaKind): Int =
        when (kind) {
            StreamMediaKind.PAGE -> 5
            StreamMediaKind.HLS -> 4
            StreamMediaKind.DASH -> 4
            StreamMediaKind.MP4 -> 3
            StreamMediaKind.AUDIO -> 2
            StreamMediaKind.OTHER -> 1
        }

    private fun isMasterPlaylist(capture: StreamCapture): Boolean {
        val labelLower = capture.label.lowercase()
        if ("master" in labelLower) return true
        val path = extractPath(capture.url)
        return MASTER_PLAYLIST_REGEX.containsMatchIn(path)
    }

    /** "1080p" or "4K" when the URL or label names a resolution, else null. */
    fun resolutionLabel(capture: StreamCapture): String? =
        when (val height = detectResolutionHeight(capture.url, capture.label)) {
            0L -> null
            2160L -> "4K"
            else -> "${height}p"
        }

    private fun detectResolutionHeight(url: String, label: String): Long {
        val combined = "$label ${extractPathAndQuery(url)}"
        return when {
            RES_2160_REGEX.containsMatchIn(combined) -> 2160L
            RES_1440_REGEX.containsMatchIn(combined) -> 1440L
            RES_1080_REGEX.containsMatchIn(combined) -> 1080L
            RES_720_REGEX.containsMatchIn(combined) -> 720L
            RES_480_REGEX.containsMatchIn(combined) -> 480L
            RES_360_REGEX.containsMatchIn(combined) -> 360L
            RES_240_REGEX.containsMatchIn(combined) -> 240L
            else -> 0L
        }
    }

    private fun inferLabel(url: String, cleanPath: String, mediaKind: StreamMediaKind): String {
        val pathAndQuery = extractPathAndQuery(url)
        val resLabel =
            when {
                RES_2160_REGEX.containsMatchIn(pathAndQuery) -> "4K"
                RES_1440_REGEX.containsMatchIn(pathAndQuery) -> "1440p"
                RES_1080_REGEX.containsMatchIn(pathAndQuery) -> "1080p"
                RES_720_REGEX.containsMatchIn(pathAndQuery) -> "720p"
                RES_480_REGEX.containsMatchIn(pathAndQuery) -> "480p"
                RES_360_REGEX.containsMatchIn(pathAndQuery) -> "360p"
                RES_240_REGEX.containsMatchIn(pathAndQuery) -> "240p"
                else -> null
            }

        if (mediaKind == StreamMediaKind.HLS && MASTER_PLAYLIST_REGEX.containsMatchIn(cleanPath)) {
            return resLabel ?: "Master HLS"
        }
        if (mediaKind == StreamMediaKind.DASH && MASTER_PLAYLIST_REGEX.containsMatchIn(cleanPath)) {
            return resLabel ?: "Master DASH"
        }
        if (resLabel != null) return resLabel

        val segment = cleanPath.trimEnd('/').substringAfterLast('/').trim()
        if (segment.isNotBlank()) {
            val decoded =
                runCatching {
                    URLDecoder.decode(segment.replace("+", "%2B"), Charsets.UTF_8.name())
                }.getOrDefault(segment)
            val stem = decoded.substringBeforeLast('.', decoded).trim().ifBlank { decoded.trim() }
            if (stem.isNotBlank()) return sanitizeLine(stem)
        }

        return when (mediaKind) {
            StreamMediaKind.PAGE -> "This page"
            StreamMediaKind.HLS -> "HLS"
            StreamMediaKind.DASH -> "DASH"
            StreamMediaKind.MP4 -> "Video"
            StreamMediaKind.AUDIO -> "Audio"
            StreamMediaKind.OTHER -> ""
        }
    }

    private fun mergeCaptureMetadata(
        existing: StreamCapture,
        incoming: StreamCapture,
    ): StreamCapture {
        val mergedKind =
            if (mediaKindPriority(incoming.mediaKind) > mediaKindPriority(existing.mediaKind)) {
                incoming.mediaKind
            } else {
                existing.mediaKind
            }
        val mergedLabel =
            when {
                existing.label.isBlank() -> incoming.label
                incoming.label.isBlank() -> existing.label
                incoming.label.length > existing.label.length -> incoming.label
                else -> existing.label
            }
        // A Referer the WebView actually sent wins over the page-address
        // fallback, and the provenance flag follows whichever value is kept.
        val refererSource =
            when {
                incoming.refererFromWebView && !existing.refererFromWebView -> incoming
                existing.referer.isNotBlank() -> existing
                else -> incoming
            }
        return existing.copy(
            mediaKind = mergedKind,
            referer = refererSource.referer,
            refererFromWebView = refererSource.refererFromWebView,
            origin = existing.origin.ifBlank { incoming.origin },
            userAgent = existing.userAgent.ifBlank { incoming.userAgent },
            estimatedSizeBytes = maxOf(existing.estimatedSizeBytes, incoming.estimatedSizeBytes),
            label = mergedLabel,
            detectedAtMs = maxOf(existing.detectedAtMs, incoming.detectedAtMs),
            // Seen once as the page itself, it is not just an embed.
            embedded = existing.embedded && incoming.embedded,
            pageTitle = existing.pageTitle.ifBlank { incoming.pageTitle },
            drm = existing.drm || incoming.drm,
            variantKeys = existing.variantKeys + incoming.variantKeys,
        )
    }

    /**
     * Absolute http(s) URLs buried in a request query, such as an iframe
     * `?url=https://cdn.example/master.m3u8`. The caller still has to classify
     * each one, which applies the SSRF check.
     */
    fun nestedMediaUrls(url: String): List<String> {
        val out = LinkedHashSet<String>()
        for ((_, value) in queryPairs(url)) {
            if (out.size >= MAX_NESTED_URLS) break
            val candidate = value.trim()
            if (candidate.length > MAX_NESTED_URL_LENGTH) continue
            if (!candidate.startsWith("http://") && !candidate.startsWith("https://")) continue
            out.add(candidate)
        }
        return out.toList()
    }

    fun normalizeUrlKey(url: String): String {
        val trimmed = url.trim().substringBefore('#')
        val uri = runCatching { URI(trimmed) }.getOrNull() ?: return trimmed
        val scheme = uri.scheme?.lowercase() ?: return trimmed
        val host = uri.host?.lowercase()?.trimEnd('.') ?: return trimmed
        val port =
            when {
                uri.port == -1 -> ""
                scheme == "https" && uri.port == 443 -> ""
                scheme == "http" && uri.port == 80 -> ""
                else -> ":${uri.port}"
            }
        val path = uri.rawPath.orEmpty().ifEmpty { "/" }
        val query = uri.rawQuery?.let { "?$it" }.orEmpty()
        return "$scheme://$host$port$path$query"
    }

    private fun extractPath(url: String): String {
        val stripped = url.substringBefore('#').substringBefore('?').substringBefore('？')
        return runCatching { URI(stripped).path }.getOrNull()
            ?: stripped.substringAfter("://", stripped).substringAfter('/', "")
    }

    private fun extractPathAndQuery(url: String): String {
        val withoutFragment = url.substringBefore('#')
        val schemeEnd = withoutFragment.indexOf("://")
        return if (schemeEnd > 0) {
            val afterScheme = withoutFragment.substring(schemeEnd + 3)
            val slashIdx = afterScheme.indexOf('/')
            if (slashIdx >= 0) afterScheme.substring(slashIdx) else ""
        } else {
            withoutFragment
        }
    }

    private fun findHeaderIgnoreCase(headers: Map<String, String>, name: String): String =
        headers.entries.firstOrNull { it.key.equals(name, ignoreCase = true) }?.value.orEmpty()

    private fun sanitizeLine(raw: String): String = headerValueOrNull(raw).orEmpty()

    private fun isYouTubeFragmentCdn(url: String): Boolean {
        val host = hostOf(url) ?: return false
        return host == "googlevideo.com" || host.endsWith(".googlevideo.com")
    }

    /**
     * Media type carried in the query when the path has no extension:
     * `mime=video/mp4`, `format=m3u8`, `file=master.m3u8`. Absolute URLs are
     * left for [nestedMediaUrls] so a player page is not treated as the file.
     */
    private fun queryMediaKind(url: String): StreamMediaKind? {
        for ((name, value) in queryPairs(url)) {
            if (value.startsWith("http://") || value.startsWith("https://")) continue
            if (name in MIME_QUERY_PARAMS) {
                kindFromMime(value)?.let { return it }
            }
            if (name in FORMAT_QUERY_PARAMS || name == "type") {
                kindFromFormatToken(value)?.let { return it }
            }
            if (name in FILE_QUERY_PARAMS) {
                kindFromFileName(value)?.let { return it }
            }
        }
        return null
    }

    private fun queryPairs(url: String): List<Pair<String, String>> {
        val rawQuery = url.substringBefore('#').substringAfter('?', "")
        if (rawQuery.isEmpty()) return emptyList()
        val limited = if (rawQuery.length > MAX_QUERY_SCAN) rawQuery.substring(0, MAX_QUERY_SCAN) else rawQuery
        val pairs = ArrayList<Pair<String, String>>()
        for (part in limited.split('&')) {
            if (part.isEmpty() || pairs.size >= MAX_QUERY_PAIRS) break
            val name = decodeQuery(part.substringBefore('=')).lowercase()
            val value = if ('=' in part) decodeQuery(part.substringAfter('=')) else ""
            if (name.isEmpty()) continue
            pairs.add(name to value)
        }
        return pairs
    }

    private fun decodeQuery(raw: String): String =
        runCatching { URLDecoder.decode(raw, Charsets.UTF_8.name()) }.getOrDefault(raw).trim()

    private fun kindFromMime(mime: String): StreamMediaKind? {
        val normalized = mime.substringBefore(';').trim().lowercase()
        return when {
            normalized in HLS_MIME_TYPES -> StreamMediaKind.HLS
            normalized == DASH_MIME_TYPE -> StreamMediaKind.DASH
            normalized.startsWith("video/") -> StreamMediaKind.MP4
            normalized.startsWith("audio/") -> StreamMediaKind.AUDIO
            else -> null
        }
    }

    private fun kindFromFormatToken(token: String): StreamMediaKind? {
        val normalized = token.substringBefore(';').trim().lowercase()
        return when (normalized) {
            "m3u8",
            "m3u",
            "hls",
            "mpegurl" -> StreamMediaKind.HLS
            "mpd",
            "dash" -> StreamMediaKind.DASH
            "mp4",
            "m4v",
            "mov",
            "webm",
            "mkv" -> StreamMediaKind.MP4
            "m4a",
            "mp3",
            "opus",
            "ogg",
            "aac",
            "flac",
            "wav" -> StreamMediaKind.AUDIO
            else -> kindFromFileName(normalized)
        }
    }

    private fun kindFromFileName(name: String): StreamMediaKind? {
        val leaf =
            name
                .substringBefore('#')
                .substringBefore('?')
                .trimEnd('/')
                .substringAfterLast('/')
                .lowercase()
        if ('.' !in leaf) return null
        val ext = leaf.substringAfterLast('.')
        return when {
            ext == "m3u8" -> StreamMediaKind.HLS
            ext == "mpd" -> StreamMediaKind.DASH
            ext in MP4_VIDEO_EXTENSIONS -> StreamMediaKind.MP4
            ext in AUDIO_EXTENSIONS -> StreamMediaKind.AUDIO
            else -> null
        }
    }

    private const val MAX_NESTED_URLS = 8
    private const val MAX_NESTED_URL_LENGTH = 2048
    private const val MAX_QUERY_SCAN = 4096
    private const val MAX_QUERY_PAIRS = 32

    private val MIME_QUERY_PARAMS =
        setOf("mime", "content-type", "content_type", "contenttype", "type")
    private val FORMAT_QUERY_PARAMS = setOf("format", "ext", "container")
    private val FILE_QUERY_PARAMS =
        setOf("file", "playlist", "manifest", "stream", "video", "media", "src")
}
