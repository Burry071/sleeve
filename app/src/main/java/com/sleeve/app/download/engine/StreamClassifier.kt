package com.sleeve.app.download.engine

import java.io.InputStream
import java.net.HttpURLConnection
import java.net.SocketTimeoutException
import java.net.URI
import java.net.URL

internal const val DRM_UNSUPPORTED_MESSAGE = "DRM-protected streams are not supported"

internal class DrmProtectedStreamException(
    message: String = DRM_UNSUPPORTED_MESSAGE,
) : Exception(message)

internal enum class StreamKind {
    DIRECT_PROGRESSIVE,
    HLS_MANIFEST,
    DASH_MANIFEST,
    DRM_PROTECTED,
    FALLBACK_YTDLP,
}

internal data class StreamClassification(
    val kind: StreamKind,
    val finalUrl: String,
    val contentType: String = "",
    val contentLength: Long = 0L,
    val acceptRanges: Boolean = false,
    val isLive: Boolean = false,
    val blockedBySsrf: Boolean = false,
    val drmMessage: String? = null,
)

/** Stable default so production paths can detect the real SSRF checker by identity. */
private val DEFAULT_STREAM_URL_ALLOW: (String) -> Boolean = ::isSafeRemoteUrl

/**
 * Bounded, SSRF-safe pre-flight stream classifier. Uses a single 1 KB range GET
 * with strict timeouts and redirect validation to identify disguised CDN media,
 * HLS/DASH manifests, live streams, and DRM-protected streams before invoking
 * yt-dlp extraction.
 */
internal object StreamClassifier {

    internal const val MAX_PROBE_BYTES = 1024
    private const val PROBE_USER_AGENT = "Mozilla/5.0 (Linux; Android)"

    private val REDIRECT_STATUS_CODES = setOf(301, 302, 303, 307, 308)

    private val HLS_MIME_TYPES =
        setOf(
            "application/vnd.apple.mpegurl",
            "application/x-mpegurl",
            "audio/mpegurl",
            "audio/x-mpegurl",
        )

    private val DISALLOWED_DIRECT_MIMES =
        setOf(
            "text/html",
            "application/json",
            "text/plain",
        )

    private val SENSITIVE_HEADER_NAMES =
        setOf(
            "cookie",
            "authorization",
            "proxy-authorization",
        )

    private val HLS_KEY_TAG_REGEX =
        Regex("""^\s*#EXT-X-(?:SESSION-)?KEY:(.*)$""", setOf(RegexOption.IGNORE_CASE, RegexOption.MULTILINE))

    private val HLS_METHOD_REGEX =
        Regex("""METHOD\s*=\s*"?([^",\r\n\s]+)"?""", RegexOption.IGNORE_CASE)

    private val HLS_DRM_KEYFORMATS =
        listOf(
            "urn:uuid:edef8ba9",
            "com.apple.streamingkeydelivery",
            "com.microsoft.playready",
        )

    private val HLS_PLAYLIST_TYPE_VOD_REGEX =
        Regex("""#EXT-X-PLAYLIST-TYPE\s*:\s*VOD\b""", RegexOption.IGNORE_CASE)

    private val DASH_MPD_TAG_REGEX =
        Regex("""<mpd(?:[\s>/]|$)""", RegexOption.IGNORE_CASE)

    private val DASH_DYNAMIC_REGEX =
        Regex("""type\s*=\s*["']dynamic["']""", RegexOption.IGNORE_CASE)

    private val CONTENT_RANGE_TOTAL_REGEX =
        Regex("""bytes\s+\d+-\d+/(\d+)""", RegexOption.IGNORE_CASE)

    /**
     * Known page-extractor domains where yt-dlp or gallery-dl should run directly
     * without spending a pre-flight HTTP probe on an HTML page.
     */
    private val SKIP_PREFLIGHT_DOMAINS =
        setOf(
            "youtube.com",
            "youtu.be",
            "youtube-nocookie.com",
            "spotify.com",
            "spoti.fi",
            "instagram.com",
            "instagr.am",
            "tiktok.com",
            "twitter.com",
            "x.com",
            "t.co",
            "reddit.com",
            "redd.it",
            "facebook.com",
            "fb.watch",
            "fb.com",
            "twitch.tv",
            "kick.com",
            "vimeo.com",
            "soundcloud.com",
            "bandcamp.com",
            "bilibili.com",
            "b23.tv",
            "dailymotion.com",
            "dai.ly",
            "pinterest.com",
            "pin.it",
            "pixiv.net",
            "tumblr.com",
            "threads.net",
            "threads.com",
        )

    /**
     * True when [url] should go through [classify] before falling back to yt-dlp.
     * Skips well-known page extractor domains (YouTube, Spotify, Audible,
     * Instagram, TikTok, Twitter/X, Reddit, etc.) so normal page downloads incur
     * zero extra latency.
     */
    fun shouldPreflightUrl(url: String): Boolean {
        val trimmed = url.trim()
        if (trimmed.isEmpty()) return false
        val uri = runCatching { URI(trimmed) }.getOrNull() ?: return false
        val scheme = uri.scheme?.lowercase() ?: return false
        if (scheme != "http" && scheme != "https") return false
        val host = uri.host?.lowercase()?.trimEnd('.') ?: return false
        if (host.isEmpty()) return false
        if (isKnownExtractorHost(host)) return false
        return true
    }

    private fun isKnownExtractorHost(host: String): Boolean {
        if (host == "audible.com" || host.startsWith("audible.") || ".audible." in host) {
            return true
        }
        return SKIP_PREFLIGHT_DOMAINS.any { domain ->
            host == domain || host.endsWith(".$domain")
        }
    }

    /**
     * Strips authentication and session headers so sensitive credentials are
     * never persisted in task backups or MMKV storage.
     */
    fun stripSensitiveHeaders(headers: Map<String, String>): Map<String, String> =
        headers.filterKeys { it.trim().lowercase() !in SENSITIVE_HEADER_NAMES }

    /**
     * Reads strictly at most [maxBytes] from [stream], returning the exact bytes
     * read without ever allocating or buffering more than [maxBytes].
     */
    internal fun readAtMost(stream: InputStream, maxBytes: Int): ByteArray {
        if (maxBytes <= 0) return ByteArray(0)
        val buffer = ByteArray(maxBytes)
        var total = 0
        while (total < maxBytes) {
            val read = stream.read(buffer, total, maxBytes - total)
            if (read <= 0) break
            total += read
        }
        return if (total == maxBytes) buffer else buffer.copyOf(total)
    }

    /**
     * Probes [url] with a bounded 1 KB HTTP GET (`Range: bytes=0-1023`),
     * validating the initial URL and every redirect hop against SSRF rules.
     */
    fun classify(
        url: String,
        isAllowedInitialUrl: (String) -> Boolean = DEFAULT_STREAM_URL_ALLOW,
        connectTimeoutMs: Int = 3_000,
        readTimeoutMs: Int = 3_000,
        maxRedirects: Int = 5,
        isAllowedRedirectUrl: (String) -> Boolean = DEFAULT_STREAM_URL_ALLOW,
    ): StreamClassification {
        // Evaluate SSRF once for the default allowlist — a second DNS lookup
        // must not clear a private hit (rebinding / flaky resolver).
        if (isAllowedInitialUrl === DEFAULT_STREAM_URL_ALLOW) {
            when (evaluateRemoteUrl(url)) {
                RemoteUrlVerdict.UNSAFE ->
                    return StreamClassification(
                        kind = StreamKind.FALLBACK_YTDLP,
                        finalUrl = url,
                        blockedBySsrf = true,
                    )
                RemoteUrlVerdict.UNRESOLVED ->
                    return StreamClassification(
                        kind = StreamKind.FALLBACK_YTDLP,
                        finalUrl = url,
                        blockedBySsrf = false,
                    )
                RemoteUrlVerdict.SAFE -> Unit
            }
        } else if (!isAllowedInitialUrl(url)) {
            return StreamClassification(
                kind = StreamKind.FALLBACK_YTDLP,
                finalUrl = url,
                blockedBySsrf = false,
            )
        }
        val pinConnections =
            isAllowedInitialUrl === DEFAULT_STREAM_URL_ALLOW &&
                isAllowedRedirectUrl === DEFAULT_STREAM_URL_ALLOW
        var currentUrl = url
        var hops = 0
        while (hops <= maxRedirects) {
            if (hops > 0) {
                if (isAllowedRedirectUrl === DEFAULT_STREAM_URL_ALLOW) {
                    when (evaluateRemoteUrl(currentUrl)) {
                        RemoteUrlVerdict.UNSAFE ->
                            return StreamClassification(
                                kind = StreamKind.FALLBACK_YTDLP,
                                finalUrl = currentUrl,
                                blockedBySsrf = true,
                            )
                        RemoteUrlVerdict.UNRESOLVED ->
                            return StreamClassification(
                                kind = StreamKind.FALLBACK_YTDLP,
                                finalUrl = currentUrl,
                                blockedBySsrf = false,
                            )
                        RemoteUrlVerdict.SAFE -> Unit
                    }
                } else if (!isAllowedRedirectUrl(currentUrl)) {
                    return StreamClassification(
                        kind = StreamKind.FALLBACK_YTDLP,
                        finalUrl = currentUrl,
                        blockedBySsrf = false,
                    )
                }
            }
            var conn: HttpURLConnection? = null
            try {
                conn =
                    if (pinConnections) {
                        when (val opened = openSsrfPinnedHttpUrlConnectionResult(currentUrl)) {
                            is SsrfConnectResult.Opened -> opened.connection
                            SsrfConnectResult.Unsafe ->
                                return StreamClassification(
                                    kind = StreamKind.FALLBACK_YTDLP,
                                    finalUrl = currentUrl,
                                    blockedBySsrf = true,
                                )
                            SsrfConnectResult.Unresolved ->
                                return StreamClassification(
                                    kind = StreamKind.FALLBACK_YTDLP,
                                    finalUrl = currentUrl,
                                    blockedBySsrf = false,
                                )
                        }
                    } else {
                        URL(currentUrl).openConnection() as HttpURLConnection
                    }
                conn.requestMethod = "GET"
                conn.connectTimeout = connectTimeoutMs
                conn.readTimeout = readTimeoutMs
                conn.instanceFollowRedirects = false
                conn.setRequestProperty("User-Agent", PROBE_USER_AGENT)
                conn.setRequestProperty("Range", "bytes=0-${MAX_PROBE_BYTES - 1}")
                conn.setRequestProperty("Accept-Encoding", "identity")
                conn.setRequestProperty("Connection", "close")

                val statusCode = conn.responseCode
                if (statusCode in REDIRECT_STATUS_CODES) {
                    val location = conn.getHeaderField("Location")?.trim()
                    runCatching { conn.inputStream?.close() }
                    runCatching { conn.errorStream?.close() }
                    if (hops >= maxRedirects) {
                        return StreamClassification(
                            kind = StreamKind.FALLBACK_YTDLP,
                            finalUrl = currentUrl,
                        )
                    }
                    if (location.isNullOrEmpty()) {
                        return StreamClassification(
                            kind = StreamKind.FALLBACK_YTDLP,
                            finalUrl = currentUrl,
                            blockedBySsrf = true,
                        )
                    }
                    val resolved =
                        resolveHttpRedirect(currentUrl, location)
                            ?: return StreamClassification(
                                kind = StreamKind.FALLBACK_YTDLP,
                                finalUrl = currentUrl,
                                blockedBySsrf = true,
                            )
                    if (isAllowedRedirectUrl === DEFAULT_STREAM_URL_ALLOW) {
                        when (evaluateRemoteUrl(resolved)) {
                            RemoteUrlVerdict.UNSAFE ->
                                return StreamClassification(
                                    kind = StreamKind.FALLBACK_YTDLP,
                                    finalUrl = currentUrl,
                                    blockedBySsrf = true,
                                )
                            RemoteUrlVerdict.UNRESOLVED ->
                                return StreamClassification(
                                    kind = StreamKind.FALLBACK_YTDLP,
                                    finalUrl = currentUrl,
                                    blockedBySsrf = false,
                                )
                            RemoteUrlVerdict.SAFE -> Unit
                        }
                    } else if (!isAllowedRedirectUrl(resolved)) {
                        return StreamClassification(
                            kind = StreamKind.FALLBACK_YTDLP,
                            finalUrl = currentUrl,
                            blockedBySsrf = false,
                        )
                    }
                    currentUrl = resolved
                    hops++
                    continue
                }

                if (statusCode == 403 || statusCode !in 200..299) {
                    runCatching { conn.errorStream?.close() }
                    return StreamClassification(
                        kind = StreamKind.FALLBACK_YTDLP,
                        finalUrl = currentUrl,
                    )
                }

                val contentType = conn.getHeaderField("Content-Type").orEmpty()
                val acceptRangesHeader = conn.getHeaderField("Accept-Ranges")
                val contentRangeHeader = conn.getHeaderField("Content-Range")
                val contentLengthHeader = conn.contentLengthLong
                val bodyPrefixBytes =
                    conn.inputStream?.use { stream ->
                        readAtMost(stream, MAX_PROBE_BYTES)
                    } ?: ByteArray(0)

                return classifyResponse(
                    finalUrl = currentUrl,
                    statusCode = statusCode,
                    contentType = contentType,
                    acceptRangesHeader = acceptRangesHeader,
                    contentRangeHeader = contentRangeHeader,
                    contentLengthHeader = contentLengthHeader,
                    bodyPrefixBytes = bodyPrefixBytes,
                )
            } catch (_: SocketTimeoutException) {
                // Slow hosts (e.g., archive.org) can exceed the 3s pre-flight
                // probe budget; fail open to yt-dlp rather than failing the task.
                return StreamClassification(
                    kind = StreamKind.FALLBACK_YTDLP,
                    finalUrl = currentUrl,
                )
            } catch (_: Exception) {
                return StreamClassification(
                    kind = StreamKind.FALLBACK_YTDLP,
                    finalUrl = currentUrl,
                )
            } finally {
                conn?.disconnect()
            }
        }
        return StreamClassification(
            kind = StreamKind.FALLBACK_YTDLP,
            finalUrl = currentUrl,
        )
    }

    /**
     * Pure response classifier operating solely on HTTP status, headers, and up
     * to 1 KB of response body bytes.
     */
    fun classifyResponse(
        finalUrl: String,
        statusCode: Int,
        contentType: String?,
        acceptRangesHeader: String?,
        contentRangeHeader: String?,
        contentLengthHeader: Long,
        bodyPrefixBytes: ByteArray,
    ): StreamClassification {
        val rawContentType = contentType.orEmpty().trim()
        val mimeType = rawContentType.substringBefore(';').trim().lowercase()

        if (statusCode == 403 || statusCode !in 200..299) {
            return StreamClassification(
                kind = StreamKind.FALLBACK_YTDLP,
                finalUrl = finalUrl,
                contentType = rawContentType,
            )
        }

        val trimmedText = decodePrefixText(bodyPrefixBytes).trimStart()

        // 1. HLS manifest detection (BOM-stripped prefix or HLS content-type).
        val isHls = trimmedText.startsWith("#EXTM3U") || mimeType in HLS_MIME_TYPES
        if (isHls) {
            if (isHlsDrmProtected(trimmedText)) {
                return StreamClassification(
                    kind = StreamKind.DRM_PROTECTED,
                    finalUrl = finalUrl,
                    contentType = rawContentType,
                    drmMessage = DRM_UNSUPPORTED_MESSAGE,
                )
            }
            val hasMediaSegments = trimmedText.contains("#EXTINF", ignoreCase = true)
            val hasEndList = trimmedText.contains("#EXT-X-ENDLIST", ignoreCase = true)
            val isVod = HLS_PLAYLIST_TYPE_VOD_REGEX.containsMatchIn(trimmedText)
            val isLive = hasMediaSegments && !hasEndList && !isVod
            return StreamClassification(
                kind = StreamKind.HLS_MANIFEST,
                finalUrl = finalUrl,
                contentType = rawContentType,
                isLive = isLive,
            )
        }

        // 2. DASH manifest detection (<MPD prefix or application/dash+xml).
        val isDash =
            mimeType == "application/dash+xml" ||
                (mimeType != "text/html" && DASH_MPD_TAG_REGEX.containsMatchIn(trimmedText))
        if (isDash) {
            if (trimmedText.contains("<contentprotection", ignoreCase = true)) {
                return StreamClassification(
                    kind = StreamKind.DRM_PROTECTED,
                    finalUrl = finalUrl,
                    contentType = rawContentType,
                    drmMessage = DRM_UNSUPPORTED_MESSAGE,
                )
            }
            val isLive = DASH_DYNAMIC_REGEX.containsMatchIn(trimmedText)
            return StreamClassification(
                kind = StreamKind.DASH_MANIFEST,
                finalUrl = finalUrl,
                contentType = rawContentType,
                isLive = isLive,
            )
        }

        // 3. Direct progressive media detection (binary magic or media MIME type;
        // generic application/octet-stream must carry known media magic bytes).
        val isDirectMime =
            mimeType.startsWith("video/") ||
                mimeType.startsWith("audio/") ||
                mimeType.startsWith("image/")
        if (mimeType !in DISALLOWED_DIRECT_MIMES && (hasMediaMagic(bodyPrefixBytes) || isDirectMime)) {
            val acceptRanges =
                statusCode == 206 ||
                    acceptRangesHeader?.contains("bytes", ignoreCase = true) == true
            val totalLength =
                parseTotalLength(
                    statusCode = statusCode,
                    contentRangeHeader = contentRangeHeader,
                    contentLengthHeader = contentLengthHeader,
                )
            return StreamClassification(
                kind = StreamKind.DIRECT_PROGRESSIVE,
                finalUrl = finalUrl,
                contentType = rawContentType,
                contentLength = totalLength,
                acceptRanges = acceptRanges,
            )
        }

        return StreamClassification(
            kind = StreamKind.FALLBACK_YTDLP,
            finalUrl = finalUrl,
            contentType = rawContentType,
        )
    }

    private fun decodePrefixText(bytes: ByteArray): String {
        if (bytes.isEmpty()) return ""
        val offset =
            if (
                bytes.size >= 3 &&
                    bytes[0] == 0xEF.toByte() &&
                    bytes[1] == 0xBB.toByte() &&
                    bytes[2] == 0xBF.toByte()
            ) {
                3
            } else {
                0
            }
        return String(bytes, offset, bytes.size - offset, Charsets.UTF_8)
    }

    private fun isHlsDrmProtected(manifestText: String): Boolean {
        val lower = manifestText.lowercase()
        if (HLS_DRM_KEYFORMATS.any { it in lower }) return true

        for (match in HLS_KEY_TAG_REGEX.findAll(manifestText)) {
            val attrs = match.groupValues[1]
            val methodMatch = HLS_METHOD_REGEX.find(attrs) ?: continue
            val method = methodMatch.groupValues[1].trim().uppercase()
            if (method.isNotEmpty() && method != "NONE" && method != "AES-128") {
                return true
            }
        }
        return false
    }

    internal fun hasMediaMagic(bytes: ByteArray): Boolean {
        if (bytes.size < 3) return false
        // JPEG: FF D8 FF
        if (bytes[0] == 0xFF.toByte() && bytes[1] == 0xD8.toByte() && bytes[2] == 0xFF.toByte()) {
            return true
        }
        // ID3 (MP3): "ID3"
        if (bytes[0] == 0x49.toByte() && bytes[1] == 0x44.toByte() && bytes[2] == 0x33.toByte()) {
            return true
        }
        if (bytes.size < 4) return false
        // EBML (MKV/WebM): 1A 45 DF A3
        if (
            bytes[0] == 0x1A.toByte() &&
                bytes[1] == 0x45.toByte() &&
                bytes[2] == 0xDF.toByte() &&
                bytes[3] == 0xA3.toByte()
        ) {
            return true
        }
        // PNG: 89 50 4E 47
        if (
            bytes[0] == 0x89.toByte() &&
                bytes[1] == 0x50.toByte() &&
                bytes[2] == 0x4E.toByte() &&
                bytes[3] == 0x47.toByte()
        ) {
            return true
        }
        // OggS
        if (
            bytes[0] == 0x4F.toByte() &&
                bytes[1] == 0x67.toByte() &&
                bytes[2] == 0x67.toByte() &&
                bytes[3] == 0x53.toByte()
        ) {
            return true
        }
        // fLaC
        if (
            bytes[0] == 0x66.toByte() &&
                bytes[1] == 0x4C.toByte() &&
                bytes[2] == 0x61.toByte() &&
                bytes[3] == 0x43.toByte()
        ) {
            return true
        }
        // RIFF (WAV, AVI, WEBP)
        if (
            bytes[0] == 0x52.toByte() &&
                bytes[1] == 0x49.toByte() &&
                bytes[2] == 0x46.toByte() &&
                bytes[3] == 0x46.toByte()
        ) {
            return true
        }
        // GIF8
        if (
            bytes[0] == 0x47.toByte() &&
                bytes[1] == 0x49.toByte() &&
                bytes[2] == 0x46.toByte() &&
                bytes[3] == 0x38.toByte()
        ) {
            return true
        }
        // ISO BMFF (MP4/MOV/M4A/HEIF/AVIF): "ftyp" at offset 4
        if (
            bytes.size >= 8 &&
                bytes[4] == 0x66.toByte() &&
                bytes[5] == 0x74.toByte() &&
                bytes[6] == 0x79.toByte() &&
                bytes[7] == 0x70.toByte()
        ) {
            return true
        }
        return false
    }

    private fun parseTotalLength(
        statusCode: Int,
        contentRangeHeader: String?,
        contentLengthHeader: Long,
    ): Long {
        if (!contentRangeHeader.isNullOrBlank()) {
            val match = CONTENT_RANGE_TOTAL_REGEX.find(contentRangeHeader)
            val total = match?.groupValues?.getOrNull(1)?.toLongOrNull()
            if (total != null && total > 0L) return total
        }
        if (statusCode == 200 && contentLengthHeader > 0L) {
            return contentLengthHeader
        }
        return 0L
    }
}
