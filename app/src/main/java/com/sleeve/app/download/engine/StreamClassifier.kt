package com.sleeve.app.download.engine

import java.io.InputStream
import java.net.URI
import java.util.concurrent.TimeUnit
import okhttp3.Request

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
    /**
     * Set when a hop's host could not be resolved. Terminal like
     * [blockedBySsrf] (no yt-dlp fallback: it would re-resolve unpinned), but a
     * retryable network error, not a security block.
     */
    val unresolvedHost: String? = null,
    val drmMessage: String? = null,
    /** The manifest text that was read, for HLS, DASH and DRM results. */
    val manifestText: String = "",
)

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
     * Known page-extractor domains where pre-flight probing is skipped so
     * yt-dlp or gallery-dl runs without spending an HTTP probe on an HTML
     * page. Preflight only: proxy routing ([shouldRouteThroughGuard]) does
     * not consult this list.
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

    /**
     * Real Audible storefront domains. Exact match or a subdomain of one of
     * these only: a substring check would trust `audible.attacker.example`
     * and `evil.audible.com.attacker.org` as known extractors.
     */
    private val AUDIBLE_DOMAINS =
        setOf(
            "audible.com",
            "audible.co.uk",
            "audible.de",
            "audible.fr",
            "audible.it",
            "audible.es",
            "audible.ca",
            "audible.com.au",
            "audible.co.jp",
            "audible.in",
            "audible.com.br",
        )

    internal fun isKnownExtractorHost(host: String): Boolean =
        (AUDIBLE_DOMAINS + SKIP_PREFLIGHT_DOMAINS).any { domain ->
            host == domain || host.endsWith(".$domain")
        }

    private fun isHttpUrl(trimmed: String): Boolean =
        trimmed.startsWith("http://", ignoreCase = true) ||
            trimmed.startsWith("https://", ignoreCase = true)

    /**
     * True when a yt-dlp run for [url] must go through GuardProxy. Unlike
     * [shouldPreflightUrl] there is no domain skip list: known extractor
     * hosts (YouTube, playlist, cookie-carrying runs) are routed too, and
     * GuardProxy validates every host yt-dlp discovers mid-run.
     *
     * Fail closed on malformed input: any string that starts with
     * `http://`/`https://` routes through the guard even when [URI] cannot
     * parse it (signed URLs with a raw `|`, spaces, unescaped query
     * characters). Returning false there would let yt-dlp resolve the host
     * itself, unpinned. yt-dlp also rewrites a protocol-relative `//host/path`
     * to `http://host/path`, prefixes a scheme onto input that has none, and
     * fixes the typo `httpss://` to `https://`, so all three route too: any
     * scheme that starts with `http` counts. yt-dlp search pseudo-URLs
     * (`ytsearch:`, `ytsearch30:`, `ytmsearch:`) hit YouTube, so they route
     * as well.
     *
     * [guardKnownExtractorHosts] is the rollback flag (default on). Off
     * restores the pre-guard routing for known extractor hosts, but
     * unparseable http(s) URLs still route: the fail-open hole stays shut.
     */
    fun shouldRouteThroughGuard(
        url: String,
        guardKnownExtractorHosts: Boolean = true,
    ): Boolean {
        val trimmed = url.trim()
        if (trimmed.isEmpty()) return false
        if (SEARCH_URL_REGEX.matches(trimmed)) return guardKnownExtractorHosts
        // yt-dlp's sanitize_url and generic extractor make these http(s).
        // They are never a known-host exemption, flag or not.
        if (trimmed.startsWith("//") || !SCHEME_PREFIX_REGEX.containsMatchIn(trimmed)) return true
        if (!isHttpUrl(trimmed)) return trimmed.startsWith("http", ignoreCase = true)
        if (guardKnownExtractorHosts) return true
        if (shouldPreflightUrl(trimmed)) return true
        // Known extractor host with the flag off: unguarded, as before.
        // Anything else here failed to parse to a host: fail closed.
        val host = hostOf(trimmed)
        return host.isNullOrEmpty() || !isKnownExtractorHost(host)
    }

    /**
     * True for a yt-dlp search pseudo-URL (`ytsearch5:...`, `ytmsearchall:...`).
     * Internal flows build these; the entry boundary admits them only where a
     * task's own URL is replayed (retry), never from an outside intent.
     */
    fun isSearchPseudoUrl(url: String): Boolean = SEARCH_URL_REGEX.matches(url.trim())

    private val SCHEME_PREFIX_REGEX = Regex("""^[A-Za-z][A-Za-z0-9+.\-]*:""")

    private val SEARCH_URL_REGEX =
        Regex("""^(?:ytsearchdate|ytsearch|ytmsearch)(?:\d*|all):.*""", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))

    /**
     * Drops Cookie, Authorization, and Proxy-Authorization from [headers].
     * Not on a production path: session headers live in SessionHeaderVault,
     * which binds them to one origin, and the Python engine strips them on
     * redirects, so none ever reaches a task backup.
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
     *
     * Production passes no URL overrides and `enforceSsrfDnsOnConnect = true`:
     * every hop gets one [evaluateRemoteUrl] verdict, and the socket goes
     * through [SsrfFilteringDns], so a rebind between check and connect is
     * caught as a typed [SsrfBlockedException] and fails closed
     * (`blockedBySsrf`). An unresolvable host (pre-check, a redirect hop, or a
     * connect-time DNS miss) sets `unresolvedHost`: a retryable network error
     * that stops here. It never falls back to yt-dlp, which would resolve the
     * name again with no address pin, and it is never reported as SSRF.
     *
     * [isAllowedInitialUrl] / [isAllowedRedirectUrl] are test hooks (e.g. to
     * let a loopback MiniHttpServer through); a `false` from them is treated
     * as [RemoteUrlVerdict.UNSAFE].
     */
    fun classify(
        url: String,
        isAllowedInitialUrl: ((String) -> Boolean)? = null,
        connectTimeoutMs: Int = 3_000,
        readTimeoutMs: Int = 3_000,
        maxRedirects: Int = 5,
        isAllowedRedirectUrl: ((String) -> Boolean)? = null,
        enforceSsrfDnsOnConnect: Boolean = true,
        requestHeaders: Map<String, String> = emptyMap(),
        maxBodyBytes: Int = MAX_PROBE_BYTES,
    ): StreamClassification {
        when (verdictOf(url, isAllowedInitialUrl)) {
            RemoteUrlVerdict.UNSAFE -> return blocked(url)
            RemoteUrlVerdict.UNRESOLVED -> return unresolved(url)
            RemoteUrlVerdict.SAFE -> Unit
        }
        val client =
            probeHttpClient(enforceSsrfDnsOnConnect)
                .newBuilder()
                .connectTimeout(connectTimeoutMs.toLong(), TimeUnit.MILLISECONDS)
                .readTimeout(readTimeoutMs.toLong(), TimeUnit.MILLISECONDS)
                .callTimeout((connectTimeoutMs + readTimeoutMs).toLong(), TimeUnit.MILLISECONDS)
                .build()
        // Referer and User-Agent only, never session headers. A value OkHttp
        // would refuse is dropped so it cannot turn the probe into a fallback.
        // The Referer is cut down by refererForRequest before the first hop
        // and dropped on a cross-origin redirect, so a page address with a
        // query token never reaches a third party.
        fun probeHeader(name: String): String? =
            requestHeaders.entries
                .firstOrNull { it.key.trim().equals(name, ignoreCase = true) }
                ?.value
                .let(::headerValueOrNull)
        var referer = probeHeader("Referer")?.let { refererForRequest(it, url) }
        val userAgent = probeHeader("User-Agent") ?: PROBE_USER_AGENT
        var currentUrl = url
        var hops = 0
        while (hops <= maxRedirects) {
            try {
                val request =
                    Request.Builder()
                        .url(currentUrl)
                        .get()
                        .apply { if (referer != null) header("Referer", referer) }
                        .header("User-Agent", userAgent)
                        .header("Range", "bytes=0-${maxBodyBytes - 1}")
                        .header("Accept-Encoding", "identity")
                        .header("Connection", "close")
                        .build()
                client.newCall(request).execute().use { response ->
                    val statusCode = response.code
                    if (statusCode in REDIRECT_STATUS_CODES) {
                        val location = response.header("Location")?.trim()
                        if (hops >= maxRedirects) return fallback(currentUrl)
                        if (location.isNullOrEmpty()) return blocked(currentUrl)
                        val resolved =
                            resolveHttpRedirect(currentUrl, location)
                                ?: return blocked(currentUrl)
                        // One verdict per hop: a second lookup must never be
                        // able to clear an UNSAFE answer.
                        when (verdictOf(resolved, isAllowedRedirectUrl)) {
                            RemoteUrlVerdict.UNSAFE -> return blocked(resolved)
                            RemoteUrlVerdict.UNRESOLVED -> return unresolved(resolved)
                            RemoteUrlVerdict.SAFE -> Unit
                        }
                        referer = refererAfterRedirect(referer, currentUrl, resolved)
                        currentUrl = resolved
                        hops++
                        return@use
                    }

                    if (statusCode == 403 || statusCode !in 200..299) {
                        return fallback(currentUrl)
                    }

                    val contentType = response.header("Content-Type").orEmpty()
                    val acceptRangesHeader = response.header("Accept-Ranges")
                    val contentRangeHeader = response.header("Content-Range")
                    val contentLengthHeader =
                        response.header("Content-Length")?.toLongOrNull() ?: -1L
                    val bodyPrefixBytes =
                        response.body?.byteStream()?.use { stream ->
                            readAtMost(stream, maxBodyBytes)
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
                }
                continue
            } catch (e: Exception) {
                // Connect-time DNS filter saw a private answer (rebind).
                // Matched by type through OkHttp's wrapping; fail closed.
                if (isSsrfBlockedException(e)) return blocked(currentUrl)
                // A DNS miss on the pinned client is a failed check, not a
                // slow host: stop instead of letting yt-dlp resolve it again.
                if (isDnsFailureException(e)) return unresolved(currentUrl)
                // Slow hosts (e.g., archive.org) can exceed the 3s pre-flight
                // probe budget. yt-dlp takes over, dialing only through
                // [GuardProxy], so its own lookup cannot be rebound.
                return fallback(currentUrl)
            }
        }
        return fallback(currentUrl)
    }

    private fun verdictOf(url: String, override: ((String) -> Boolean)?): RemoteUrlVerdict =
        when {
            override == null -> evaluateRemoteUrl(url)
            override(url) -> RemoteUrlVerdict.SAFE
            else -> RemoteUrlVerdict.UNSAFE
        }

    private fun blocked(url: String) =
        StreamClassification(kind = StreamKind.FALLBACK_YTDLP, finalUrl = url, blockedBySsrf = true)

    private fun unresolved(url: String) =
        StreamClassification(
            kind = StreamKind.FALLBACK_YTDLP,
            finalUrl = url,
            unresolvedHost = hostOfUrl(url),
        )

    private fun fallback(url: String) =
        StreamClassification(kind = StreamKind.FALLBACK_YTDLP, finalUrl = url)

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
                    manifestText = trimmedText,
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
                manifestText = trimmedText,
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
                    manifestText = trimmedText,
                )
            }
            val isLive = DASH_DYNAMIC_REGEX.containsMatchIn(trimmedText)
            return StreamClassification(
                kind = StreamKind.DASH_MANIFEST,
                finalUrl = finalUrl,
                contentType = rawContentType,
                isLive = isLive,
                manifestText = trimmedText,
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
