package com.junkfood.seal.download.engine

import java.net.URI
import java.net.URLDecoder
import kotlin.math.ln

data class RankedStreamBuckets(
    val primary: List<StreamCapture>,
    val other: List<StreamCapture>,
)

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
                else -> return null
            }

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

        val primary = mutableListOf<StreamCapture>()
        val other = mutableListOf<StreamCapture>()
        for (capture in deduped.values) {
            if (isSecondaryCapture(capture)) {
                other.add(capture)
            } else {
                primary.add(capture)
            }
        }

        primary.sortWith(PRIMARY_COMPARATOR)
        other.sortWith(
            compareByDescending<StreamCapture> { it.detectedAtMs }
                .thenBy { it.url },
        )

        return RankedStreamBuckets(primary = primary, other = other)
    }

    private val PRIMARY_COMPARATOR: Comparator<StreamCapture> =
        compareByDescending<StreamCapture> { qualityScore(it) }
            .thenByDescending { it.estimatedSizeBytes }
            .thenByDescending { mediaKindPriority(it.mediaKind) }
            .thenByDescending { it.detectedAtMs }
            .thenBy { it.url }

    private fun isSecondaryCapture(capture: StreamCapture): Boolean {
        if (SniffAdBlocker.isBlockedAdOrTrackerUrl(capture.url)) return true
        val pathAndQuery = extractPathAndQuery(capture.url)
        if (AD_OR_PREROLL_TOKEN_REGEX.containsMatchIn(pathAndQuery)) return true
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
        return existing.copy(
            mediaKind = mergedKind,
            referer = existing.referer.ifBlank { incoming.referer },
            origin = existing.origin.ifBlank { incoming.origin },
            userAgent = existing.userAgent.ifBlank { incoming.userAgent },
            estimatedSizeBytes = maxOf(existing.estimatedSizeBytes, incoming.estimatedSizeBytes),
            label = mergedLabel,
            detectedAtMs = maxOf(existing.detectedAtMs, incoming.detectedAtMs),
        )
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

    private fun sanitizeLine(raw: String): String =
        raw.replace("\r", "").replace("\n", "").trim()
}
