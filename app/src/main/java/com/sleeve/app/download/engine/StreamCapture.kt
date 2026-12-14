package com.sleeve.app.download.engine

import com.sleeve.app.download.DownloaderV2
import com.sleeve.app.download.Task
import com.sleeve.app.util.DownloadUtil
import java.net.URI
import java.net.URLDecoder
import java.net.URLEncoder

enum class StreamMediaKind {
    /** Watch page (or embedded player page) downloaded through yt-dlp. */
    PAGE,
    HLS,
    DASH,
    MP4,
    AUDIO,
    OTHER,
}

data class StreamCapture(
    val url: String,
    val mediaKind: StreamMediaKind,
    val referer: String = "",
    val origin: String = "",
    val userAgent: String = "",
    val estimatedSizeBytes: Long = -1L,
    val label: String = "",
    val detectedAtMs: Long = System.currentTimeMillis(),
    /** A yt-dlp page found inside an iframe (often a trailer), not the page itself. */
    val embedded: Boolean = false,
    /** The page's document.title, used for the row and the file name. */
    val pageTitle: String = "",
    /** The manifest names a DRM key system. Listed so the user knows why, never downloaded. */
    val drm: Boolean = false,
    /** Normalized keys of the variant playlists this master lists; those rows fold into it. */
    val variantKeys: Set<String> = emptySet(),
    /**
     * True only when the WebView request itself carried a Referer header. When
     * it did not, [referer] holds the page address as a fallback for a download
     * the user starts, and an automatic probe must not send it: the page may
     * have asked for no Referer at all.
     */
    val refererFromWebView: Boolean = false,
) {
    /** Clean lowercase host stripped of `www.`, using `java.net.URI`, never throwing. */
    fun hostDisplay(): String =
        runCatching {
            val trimmed = url.trim()
            if (trimmed.isEmpty()) return@runCatching ""
            val parsedHost = runCatching { URI(trimmed).host }.getOrNull()
            val rawHost =
                if (!parsedHost.isNullOrBlank()) {
                    parsedHost
                } else {
                    val schemeEnd = trimmed.indexOf("://")
                    if (schemeEnd > 0) {
                        val afterScheme = trimmed.substring(schemeEnd + 3)
                        val authEnd =
                            afterScheme.indexOfAny(charArrayOf('/', '?', '#')).let {
                                if (it == -1) afterScheme.length else it
                            }
                        val authority = afterScheme.substring(0, authEnd).substringAfterLast('@')
                        if (authority.startsWith("[")) {
                            authority.substringBefore(']') + "]"
                        } else {
                            authority.substringBefore(':')
                        }
                    } else {
                        ""
                    }
                }
            val normalized = rawHost.trim().lowercase()
            val withoutTrailingDot =
                if (normalized.startsWith("[") && normalized.endsWith("]")) {
                    normalized
                } else {
                    normalized.trimEnd('.')
                }
            withoutTrailingDot.removePrefix("www.")
        }.getOrDefault("")

    /** Clean human filename/label without query string, blank-safe. */
    fun suggestedTitle(): String {
        if (pageTitle.isNotBlank() && !embedded) return pageTitle
        val cleanLabel =
            label
                .replace("\r", "")
                .replace("\n", "")
                .substringBefore('#')
                .substringBefore('?')
                .substringBefore('？')
                .trim()
        if (cleanLabel.isNotBlank()) return cleanLabel

        val fromUrl =
            runCatching {
                val stripped =
                    url.trim()
                        .substringBefore('#')
                        .substringBefore('?')
                        .substringBefore('？')
                if (stripped.isEmpty()) return@runCatching ""
                val rawPath =
                    runCatching { URI(stripped).path }.getOrNull()
                        ?: stripped.substringAfter("://", stripped).substringAfter('/', "")
                val segment = rawPath.trimEnd('/').substringAfterLast('/').trim()
                if (segment.isBlank()) {
                    ""
                } else {
                    val decoded =
                        runCatching {
                            URLDecoder.decode(
                                segment.replace("+", "%2B"),
                                Charsets.UTF_8.name(),
                            )
                        }.getOrDefault(segment)
                    val stem =
                        decoded
                            .substringBeforeLast('.', decoded)
                            .trim()
                            .ifBlank { decoded.trim() }
                    stem.replace("\r", "").replace("\n", "").trim()
                }
            }.getOrDefault("")
        if (fromUrl.isNotBlank()) return fromUrl

        return hostDisplay().ifBlank { "stream" }
    }
}

private const val MAX_PAGE_TITLE_CHARS = 120
private val WHITESPACE = Regex("\\s+")

private val TITLE_SEPARATOR = Regex("\\s+[-|\u2013\u2014]\\s+")
private val SITE_NOISE_WORDS =
    setOf("watch", "free", "online", "hd", "full", "movie", "movies", "stream", "streaming", "tv")

/**
 * document.title as one short line for the row and the file name. WebView
 * reports the URL when a page has no title, and that is not worth showing, so
 * it comes back blank. A trailing " - YouTube" or " | Watch Free" goes: the
 * last part is dropped when it names the site or is two or more filler words.
 */
internal fun cleanPageTitle(raw: String?, pageUrl: String = ""): String {
    var title = raw.orEmpty().replace(WHITESPACE, " ").trim()
    if ("://" in title || (' ' !in title && '/' in title)) return ""
    val site =
        runCatching { URI(pageUrl.trim()).host }.getOrNull().orEmpty()
            .lowercase().removePrefix("www.").removePrefix("m.").substringBefore('.')
    repeat(2) {
        val cut = TITLE_SEPARATOR.findAll(title).lastOrNull() ?: return@repeat
        val head = title.substring(0, cut.range.first).trim()
        val tail = title.substring(cut.range.last + 1).lowercase()
        val words = tail.split(' ').filter { it.isNotBlank() }
        val namesSite = site.length >= 3 && tail.filter { it.isLetterOrDigit() } == site
        val filler = words.size >= 2 && words.all { it in SITE_NOISE_WORDS }
        if (head.isNotEmpty() && (namesSite || filler)) title = head
    }
    return title.take(MAX_PAGE_TITLE_CHARS).trim()
}

/**
 * A title from onReceivedTitle for the page on screen. An SPA can report the
 * previous video's title again after pushState, so a title equal to the one
 * the last page had is not trusted for the new page.
 */
internal fun freshPageTitle(raw: String?, pageUrl: String, previousPageTitle: String): String =
    cleanPageTitle(raw, pageUrl).takeIf { it != previousPageTitle }.orEmpty()

/**
 * Process-local, in-memory LRU vault for sensitive session headers (`Cookie`,
 * `Authorization`, `Proxy-Authorization`) captured during browser stream
 * sniffing. Never persisted to disk, MMKV, `Task`, or `DownloadPreferences`,
 * and strictly origin-bound so secrets never leak across hosts, schemes, or
 * ports.
 */
object SessionHeaderVault {
    const val MAX_ENTRIES: Int = 64

    private val SENSITIVE_HEADER_CANONICAL =
        mapOf(
            "cookie" to "Cookie",
            "authorization" to "Authorization",
            "proxy-authorization" to "Proxy-Authorization",
        )

    private data class Entry(
        val origin: String,
        val headers: Map<String, String>,
    )

    private val lock = Any()
    private val entries = LinkedHashMap<String, Entry>(MAX_ENTRIES, 0.75f, true)

    /**
     * Returns `"scheme://host:port"` (using default port 80/443, lowercased
     * scheme and host) via pure `java.net.URI` for valid `http`/`https` URLs,
     * else `null`.
     */
    fun normalizeOrigin(url: String): String? {
        val trimmed = url.trim()
        if (trimmed.isEmpty()) return null
        if (trimmed.any { it.code < 0x20 || it.code == 0x7F }) return null

        val uri = parseHttpUri(trimmed) ?: return null
        val scheme = uri.scheme?.lowercase() ?: return null
        if (scheme != "http" && scheme != "https") return null
        val rawHost = uri.host?.lowercase() ?: return null
        val host =
            if (rawHost.startsWith("[") && rawHost.endsWith("]")) {
                rawHost
            } else {
                rawHost.trimEnd('.')
            }
        if (host.isEmpty()) return null
        val port =
            when {
                uri.port == -1 -> if (scheme == "https") 443 else 80
                uri.port in 1..65535 -> uri.port
                else -> return null
            }
        return "$scheme://$host:$port"
    }

    fun sameOrigin(urlA: String, urlB: String): Boolean {
        val originA = normalizeOrigin(urlA) ?: return false
        val originB = normalizeOrigin(urlB) ?: return false
        return originA == originB
    }

    /**
     * Returns a sanitized copy of [headers] when [sourceOrigin] and [targetUrl]
     * share the exact same origin; otherwise strips `Cookie`, `Authorization`,
     * and `Proxy-Authorization` (case-insensitive).
     */
    fun stripSensitiveHeadersForCrossOrigin(
        sourceOrigin: String,
        targetUrl: String,
        headers: Map<String, String>,
    ): Map<String, String> {
        val allowSensitive = sameOrigin(sourceOrigin, targetUrl)
        return buildMap {
            for ((rawKey, rawValue) in headers) {
                val cleanKey = sanitizeHeaderToken(rawKey)
                val cleanValue = sanitizeHeaderToken(rawValue)
                if (cleanKey.isEmpty() || cleanValue.isEmpty()) continue
                if (!allowSensitive && cleanKey.lowercase() in SENSITIVE_HEADER_CANONICAL) {
                    continue
                }
                put(cleanKey, cleanValue)
            }
        }
    }

    /**
     * Stores ONLY sanitized `Cookie`/`Authorization`/`Proxy-Authorization`
     * headers keyed by [taskId] with normalized [origin]. Evicts the least
     * recently used entry past [MAX_ENTRIES]. No-ops if sanitized headers are
     * empty or [origin] is invalid.
     */
    fun put(taskId: String, origin: String, headers: Map<String, String>) {
        if (taskId.isBlank()) return
        val normalizedOrigin = normalizeOrigin(origin) ?: return
        val sanitized =
            buildMap {
                for ((rawKey, rawValue) in headers) {
                    val cleanKey = sanitizeHeaderToken(rawKey)
                    val canonical = SENSITIVE_HEADER_CANONICAL[cleanKey.lowercase()] ?: continue
                    val cleanValue = sanitizeHeaderToken(rawValue)
                    if (cleanValue.isEmpty()) continue
                    put(canonical, cleanValue)
                }
            }
        if (sanitized.isEmpty()) return

        synchronized(lock) {
            entries[taskId] = Entry(origin = normalizedOrigin, headers = sanitized)
            while (entries.size > MAX_ENTRIES) {
                val eldestKey = entries.keys.firstOrNull() ?: break
                entries.remove(eldestKey)
            }
        }
    }

    /**
     * Returns stored sensitive headers ONLY when [targetUrl] passes
     * [isSafeRemoteUrl] AND shares the exact same origin as the stored entry.
     */
    fun headersForTarget(taskId: String, targetUrl: String): Map<String, String> {
        if (taskId.isBlank()) return emptyMap()
        if (!isSafeRemoteUrl(targetUrl)) return emptyMap()
        val entry = synchronized(lock) { entries[taskId] } ?: return emptyMap()
        if (!sameOrigin(entry.origin, targetUrl)) return emptyMap()
        return entry.headers
    }

    fun evict(taskId: String) {
        synchronized(lock) {
            entries.remove(taskId)
        }
    }

    fun contains(taskId: String): Boolean =
        synchronized(lock) {
            entries.containsKey(taskId)
        }

    fun size(): Int =
        synchronized(lock) {
            entries.size
        }

    fun clearForTest() {
        synchronized(lock) {
            entries.clear()
        }
    }

    private fun sanitizeHeaderToken(raw: String): String =
        raw.replace("\r", "").replace("\n", "").trim()

    private fun parseHttpUri(trimmed: String): URI? {
        val direct = runCatching { URI(trimmed) }.getOrNull()
        if (direct != null) {
            val rawAuth = direct.rawAuthority
            if (rawAuth != null && '\\' in rawAuth) return null
            return direct
        }
        val schemeEnd = trimmed.indexOf("://")
        if (schemeEnd <= 0) return null
        val scheme = trimmed.substring(0, schemeEnd).lowercase()
        if (scheme != "http" && scheme != "https") return null
        val afterScheme = trimmed.substring(schemeEnd + 3)
        val authEnd =
            afterScheme.indexOfAny(charArrayOf('/', '?', '#')).let {
                if (it == -1) afterScheme.length else it
            }
        val authority = afterScheme.substring(0, authEnd)
        if (authority.isEmpty() || '\\' in authority || authority.any { it.isWhitespace() }) {
            return null
        }
        val fallback = runCatching { URI("$scheme://$authority") }.getOrNull() ?: return null
        if (fallback.rawAuthority != authority) return null
        return fallback
    }
}

private val BLOCKED_NON_HTTP_SCHEMES =
    listOf(
        "javascript:",
        "file:",
        "content:",
        "intent:",
        "data:",
        "vbscript:",
        "about:",
        "blob:",
        "view-source:",
        "chrome:",
        "mailto:",
        "tel:",
        "sms:",
        "ftp:",
    )

/**
 * Returns `true` ONLY for valid public `http://` or `https://` URLs with a
 * non-blank host, no control characters, and passing the URL-text SSRF checks
 * (blocks `file://`, `content://`, `intent://`, `javascript:`, `data:`, `blob:`,
 * `about:`, and private/loopback IP literals and localhost-style names).
 *
 * These checks run on the main thread (WebViewClient callbacks, address bar), so they do not
 * resolve DNS. Downloads use the DNS-resolving [isSafeRemoteUrl] and [SsrfFilteringDns].
 */
fun isAllowedBrowserNavigationUrl(url: String?, resolveDns: Boolean = true): Boolean {
    if (url.isNullOrBlank()) return false
    if (url.any { it.code < 0x20 || it.code == 0x7F }) return false
    val trimmed = url.trim()
    if (trimmed.isEmpty()) return false
    val safe =
        if (resolveDns) isSafeRemoteUrl(trimmed)
        else checkRemoteUrl(trimmed, resolveDns = false).verdict == RemoteUrlVerdict.SAFE
    if (!safe) return false
    return SessionHeaderVault.normalizeOrigin(trimmed) != null
}

/**
 * Validates WebView subresource requests (`fetch`, XHR, images, MSE blobs,
 * data URIs, and `about:blank` teardown) while blocking private/loopback/
 * link-local SSRF targets and dangerous non-web schemes.
 */
fun isAllowedBrowserSubresourceUrl(url: String?): Boolean {
    if (url.isNullOrBlank()) return false
    if (url.any { it.code < 0x20 || it.code == 0x7F }) return false
    val trimmed = url.trim()
    if (trimmed.isEmpty()) return false
    val lower = trimmed.lowercase()
    return when {
        lower == "about:blank" -> true
        lower.startsWith("blob:") -> true
        lower.startsWith("data:") -> true
        lower.startsWith("http://") || lower.startsWith("https://") ->
            isAllowedBrowserNavigationUrl(trimmed)
        else -> false
    }
}

/**
 * Normalizes raw user address bar input into a safe `http(s)` navigation URL or
 * DuckDuckGo search URL, returning `null` for empty input, control characters,
 * blocked schemes, or private/loopback SSRF targets.
 */
fun normalizeUserAddressInput(rawInput: String, resolveDns: Boolean = true): String? {
    // Trim first so a pasted trailing newline/tab is dropped; embedded control chars still fail.
    val trimmed = rawInput.trim()
    if (trimmed.any { it.code < 0x20 || it.code == 0x7F }) return null
    if (trimmed.isEmpty()) return null

    val lower = trimmed.lowercase()
    if ("://" in trimmed || BLOCKED_NON_HTTP_SCHEMES.any { lower.startsWith(it) }) {
        return trimmed.takeIf { isAllowedBrowserNavigationUrl(it, resolveDns) }
    }

    val hasWhitespace = trimmed.any { it.isWhitespace() }
    if (!hasWhitespace) {
        if (
            lower == "localhost" ||
                lower.startsWith("localhost:") ||
                lower.startsWith("localhost/") ||
                trimmed.startsWith("[")
        ) {
            val candidate = "https://$trimmed"
            return candidate.takeIf { isAllowedBrowserNavigationUrl(it, resolveDns) }
        }
        if ('.' in trimmed) {
            val candidate = "https://$trimmed"
            return candidate.takeIf { isAllowedBrowserNavigationUrl(it, resolveDns) }
        }
    }

    return "https://duckduckgo.com/?q=" + URLEncoder.encode(trimmed, Charsets.UTF_8.name())
}

/**
 * Formats an active page URL as a compact domain host (e.g., `w3schools.com`)
 * for the unfocused mini-browser address pill. Falls back cleanly to [url] if
 * parsing fails.
 */
fun formatBrowserDisplayHost(url: String): String {
    val trimmed = url.trim()
    if (trimmed.isEmpty()) return ""
    val host =
        runCatching { URI(trimmed).host?.lowercase()?.removePrefix("www.") }
            .getOrNull()
            ?.takeIf { it.isNotBlank() }
    return host ?: trimmed
}

internal fun buildCapturePreferences(
    capture: StreamCapture,
    basePreferences: DownloadUtil.DownloadPreferences,
): DownloadUtil.DownloadPreferences {
    val cleanReferer =
        capture.referer
            .replace("\r", "")
            .replace("\n", "")
            .trim()
            .takeIf { isAllowedBrowserNavigationUrl(it, resolveDns = false) }
            .orEmpty()
    val cleanUserAgent =
        capture.userAgent
            .replace("\r", "")
            .replace("\n", "")
            .trim()
    return basePreferences.copy(
        referer = cleanReferer,
        userAgentString = cleanUserAgent,
        newTitle = capture.suggestedTitle(),
        galleryDirect =
            capture.mediaKind == StreamMediaKind.MP4 ||
                capture.mediaKind == StreamMediaKind.AUDIO,
        cookies = false,
    )
}

/**
 * Referer and User-Agent the in-app browser used for a captured stream. Hotlink
 * checks answer 403 without them. Empty for links that were not captured.
 */
internal fun captureRequestHeaders(
    preferences: DownloadUtil.DownloadPreferences,
): Map<String, String> {
    if (preferences.referer.isBlank()) return emptyMap()
    return buildMap {
        put("Referer", preferences.referer)
        if (preferences.userAgentString.isNotBlank()) put("User-Agent", preferences.userAgentString)
    }
}

/**
 * Enqueues a captured stream onto [downloader], keeping any sensitive session
 * headers strictly in-memory in [SessionHeaderVault] and never writing them
 * into [Task] or [DownloadUtil.DownloadPreferences].
 */
fun enqueueCapturedStream(
    downloader: DownloaderV2,
    capture: StreamCapture,
    sessionHeaders: Map<String, String> = emptyMap(),
    basePreferences: DownloadUtil.DownloadPreferences =
        DownloadUtil.DownloadPreferences.createFromPreferences(),
): Task? {
    if (!isSafeRemoteUrl(capture.url) || capture.drm) return null
    if (capture.mediaKind == StreamMediaKind.PAGE) {
        // Same task shape as pasting the URL. Known extractor pages run yt-dlp.
        // galleryDirect stays off so this is never saved as a raw file.
        if (!isExtractorPageUrl(capture.url)) return null
        val task =
            Task(
                url = capture.url,
                preferences = basePreferences.copy(galleryDirect = false),
            )
        downloader.enqueue(task)
        return task
    }
    val prefs = buildCapturePreferences(capture, basePreferences)
    val task = Task(url = capture.url, preferences = prefs)
    if (sessionHeaders.isNotEmpty()) {
        val origin =
            capture.origin.ifBlank {
                SessionHeaderVault.normalizeOrigin(capture.url).orEmpty()
            }
        if (origin.isNotBlank()) {
            SessionHeaderVault.put(
                taskId = task.id,
                origin = origin,
                headers = sessionHeaders,
            )
        }
    }
    downloader.enqueue(task)
    return task
}

/** A header value with CR/LF removed, trimmed, printable ASCII only; null when nothing is left. */
internal fun headerValueOrNull(raw: String?): String? =
    raw?.replace("\r", "")?.replace("\n", "")?.trim()?.takeIf { value ->
        value.isNotEmpty() && value.all { it == '\t' || it.code in 0x20..0x7E }
    }

/**
 * A page or embedded player goes through the configure sheet, like a pasted link. A captured
 * media file keeps the quick path: it needs the Referer and session headers the browser saw,
 * and it has no type or quality to choose.
 */
internal fun opensConfigureSheet(capture: StreamCapture): Boolean =
    capture.mediaKind == StreamMediaKind.PAGE && !capture.drm &&
        isAllowedBrowserNavigationUrl(capture.url, resolveDns = false)
