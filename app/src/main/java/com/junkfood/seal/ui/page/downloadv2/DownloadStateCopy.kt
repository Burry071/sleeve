package com.junkfood.seal.ui.page.downloadv2

import androidx.annotation.StringRes
import androidx.compose.runtime.Composable
import androidx.compose.ui.res.stringResource
import com.junkfood.seal.R
import com.junkfood.seal.download.CompletedNote
import com.junkfood.seal.download.ErrorReason
import com.junkfood.seal.download.PostProcessing
import com.junkfood.seal.download.Task.DownloadState
import com.junkfood.seal.download.Task.DownloadState.Completed
import com.junkfood.seal.download.Task.DownloadState.Error
import com.junkfood.seal.download.engine.DrmProtectedStreamException
import com.junkfood.seal.util.ContainerLabel
import com.junkfood.seal.util.CookieFileStatus
import com.junkfood.seal.util.DownloadErrorMessages
import com.junkfood.seal.util.DownloadUtil.DownloadPreferences
import java.net.URI
import java.net.URLDecoder
import java.util.Locale

/**
 * One mapping for both surfaces that show why a task failed. Reads the
 * persisted [Error.reason], never the throwable: the throwable is
 * `@Transient`, so a restored error has a blank one.
 */
@StringRes
fun statusLine(state: DownloadState): Int? {
    val error = state as? Error ?: return null
    return when (error.reason) {
        ErrorReason.PLAYLIST_SHIFTED -> R.string.status_playlist_shifted
        ErrorReason.ALREADY_DOWNLOADED -> R.string.status_already_downloaded
        ErrorReason.LOGIN_REQUIRED -> R.string.status_login_required
        ErrorReason.STREAM_ENDED -> R.string.error_stream_just_ended
        ErrorReason.STREAM_UPCOMING -> R.string.error_stream_upcoming
        null -> null
    }
}

/**
 * The stored sentence the row shows when no short reason line applies — the
 * move-failure count or the mapped site message. Gated on the transient
 * throwable still carrying its own text: after a restore the throwable is a
 * bare [Throwable] with no message, so only the persisted [statusLine] reason
 * survives; the full sentence stays in the sheet and the copied report.
 */
fun statusText(state: DownloadState): String? {
    val error = state as? Error ?: return null
    if (error.reason != null) return null
    if (error.throwable.message == null) return null
    return error.message.lineSequence().firstOrNull()?.takeIf { it.isNotBlank() }
}

/**
 * What the finished card names about the file itself: the audio target when conversion
 * replaced the source stream, otherwise the container the merge produced. Both are read
 * from the finished name, so a private-mode null path and a SAF `content://` URI show
 * nothing.
 */
@Composable
fun completedFormatLine(state: DownloadState, preferences: DownloadPreferences): String? {
    val completed = state as? Completed ?: return null
    val container = ContainerLabel.of(completed.filePath) ?: return null
    return if (preferences.extractAudio) {
        if (!preferences.convertAudio) return null
        val target = if (preferences.audioConvertFormat == 0) "MP3" else "M4A"
        stringResource(R.string.converted_to, target)
    } else {
        stringResource(R.string.container_format, container)
    }
}

/**
 * What a finished card says about a secondary miss: the download succeeded, but
 * one thing about it did not. Separate from [statusText] so a note never
 * outranks a real warning.
 */
@Composable
fun completedNoteLine(state: DownloadState): String? {
    val completed = state as? Completed ?: return null
    return when {
        CompletedNote.M4B_NOT_EXPORTED in completed.notes ->
            stringResource(R.string.m4b_not_exported)
        else -> null
    }
}

/**
 * Whether the cookie recovery action applies. Shared by the sheet and the
 * card footer so the two conditions cannot drift: the persisted reason keeps
 * the action reachable after a restore, where the throwable is blank.
 */
fun hasCookieAction(state: DownloadState): Boolean =
    state is Error &&
        (state.reason == ErrorReason.LOGIN_REQUIRED ||
            state.throwable is DownloadErrorMessages.LoginRequiredError)

/**
 * Which line the cookies row shows. The entry count is passed through
 * unconditionally by the caller: the no-arg resources simply ignore it.
 */
@StringRes
fun cookieRowRes(status: CookieFileStatus): Int =
    when {
        !status.exists || status.entryCount <= 0 -> R.string.cookies_row_missing
        !status.parseable -> R.string.cookies_row_unparseable
        else -> R.string.cookies_row_entries
    }

private val YT_DLP_PROGRESS_REGEX =
    Regex(
        """\[download]\s+(?:\d+(?:\.\d+)?%\s+of\s+~?\s*)?([0-9.]+\s*[KMGTP]?i?B)(?:\s+in\s+\S+)?(?:\s+at\s+([0-9.]+\s*[KMGTP]?i?B/s|Unknown\s+B/s))?(?:\s+ETA\s+(\S+))?""",
        RegexOption.IGNORE_CASE,
    )

private val ARIA2_PROGRESS_REGEX =
    Regex(
        """\[#[0-9a-f]+\s+([0-9.]+\s*[KMGTP]?i?B/[0-9.]+\s*[KMGTP]?i?B)\([^)]*\).*?DL:([0-9.]+\s*[KMGTP]?i?B)(?:\s+ETA:([^\]]+))?]""",
        RegexOption.IGNORE_CASE,
    )

private val NM3U8_STATS_REGEX =
    Regex(
        """([0-9.]+\s*[KMGTP]?i?B\s*/\s*[0-9.]+\s*[KMGTP]?i?B)(?:\s+([0-9.]+\s*[KMGTP]?i?B/s))?(?:\s+(\d{1,2}:\d{2}(?::\d{2})?))?""",
        RegexOption.IGNORE_CASE,
    )

/**
 * Crisp single-line transfer summary (engine, bytes, speed, ETA) extracted from
 * [DownloadState.Running.progressText]. Returns null for blank text,
 * post-processing log lines, or non-transfer chatter such as file paths.
 */
fun runningTransferLine(progressText: String): String? {
    val line = progressText.lineSequence().lastOrNull { it.isNotBlank() }?.trim() ?: return null
    if (PostProcessing.inProgress(line)) return null

    if (line.startsWith("Ghost:", ignoreCase = true)) {
        return line.replace(" • ", " · ")
    }

    if (line.startsWith("N_m3u8DL-RE:", ignoreCase = true)) {
        val body = line.substringAfter(':').trim()
        val match = NM3U8_STATS_REGEX.find(body)
        if (match != null) {
            val bytes = match.groupValues[1].replace(Regex("\\s+"), "")
            val speed = match.groupValues[2].trim().takeIf { it.isNotEmpty() }
            val eta = match.groupValues[3].trim().takeIf { it.isNotEmpty() }
            return buildList {
                    add("N_m3u8DL-RE")
                    add(bytes)
                    if (speed != null) add(speed)
                    if (eta != null) add("ETA $eta")
                }
                .joinToString(" · ")
        }
        return if (body.isNotEmpty()) "N_m3u8DL-RE · $body" else null
    }

    ARIA2_PROGRESS_REGEX.find(line)?.let { match ->
        val bytes = match.groupValues[1].trim()
        val speed = "${match.groupValues[2].trim()}/s"
        val eta = match.groupValues[3].trim().takeIf { it.isNotEmpty() }
        return buildList {
                add("aria2c")
                add(bytes)
                add(speed)
                if (eta != null) add("ETA $eta")
            }
            .joinToString(" · ")
    }

    YT_DLP_PROGRESS_REGEX.find(line)?.let { match ->
        val size = match.groupValues[1].replace(Regex("\\s+"), "")
        val speed =
            match.groupValues[2]
                .replace(Regex("\\s+"), "")
                .takeIf { it.isNotEmpty() && !it.startsWith("Unknown", ignoreCase = true) }
        val eta =
            match.groupValues[3]
                .trim()
                .takeIf { it.isNotEmpty() && !it.equals("Unknown", ignoreCase = true) }
        return buildList {
                add("yt-dlp")
                add(size)
                if (speed != null) add(speed)
                if (eta != null) add("ETA $eta")
            }
            .joinToString(" · ")
    }

    return null
}

internal data class DisplayTitle(val title: String, val subtitle: String?)

private const val FALLBACK_MEDIA_TITLE = "Media download"

private val DIRECT_MEDIA_EXTENSIONS =
    setOf(
        ".mp4",
        ".mkv",
        ".webm",
        ".mov",
        ".m4v",
        ".avi",
        ".mp3",
        ".m4a",
        ".m4b",
        ".flac",
        ".opus",
        ".ogg",
        ".wav",
        ".aac",
        ".m3u8",
        ".mpd",
        ".ts",
    )

private fun looksLikeRawUrl(text: String): Boolean {
    val trimmed = text.trim()
    if (trimmed.isEmpty() || trimmed.any(Char::isWhitespace)) return false
    val lower = trimmed.lowercase(Locale.ROOT)
    if (lower.startsWith("http://") || lower.startsWith("https://") || lower.startsWith("www.")) {
        return true
    }
    val uri = runCatching { URI(trimmed) }.getOrNull() ?: return false
    val scheme = uri.scheme?.lowercase(Locale.ROOT)
    return (scheme == "http" || scheme == "https") && !uri.host.isNullOrBlank()
}

private fun normalizeHost(rawHost: String): String {
    var host = rawHost.lowercase(Locale.ROOT).trimEnd('.')
    while (true) {
        host =
            when {
                host.startsWith("www.") -> host.removePrefix("www.")
                host.startsWith("m.") -> host.removePrefix("m.")
                host.startsWith("mobile.") -> host.removePrefix("mobile.")
                else -> return host
            }
    }
}

private fun queryParam(uri: URI, key: String): String? {
    val rawQuery = uri.rawQuery ?: return null
    for (pair in rawQuery.split('&')) {
        val idx = pair.indexOf('=')
        val k = if (idx >= 0) pair.substring(0, idx) else pair
        if (k == key) {
            val rawValue = if (idx >= 0) pair.substring(idx + 1) else ""
            val decoded = runCatching { URLDecoder.decode(rawValue, "UTF-8") }.getOrDefault(rawValue).trim()
            if (decoded.isNotEmpty()) return decoded
        }
    }
    return null
}

private fun pathSegments(uri: URI): List<String> =
    uri.rawPath.orEmpty().split('/').filter { it.isNotEmpty() }

private fun decodeSegment(segment: String): String =
    runCatching { URLDecoder.decode(segment, "UTF-8") }.getOrDefault(segment).trim()

/**
 * Formats a clean human-readable title and optional subtitle for download cards.
 * Raw URLs and blank placeholders are translated into concise platform labels
 * or direct filenames without leaking raw `https://...` strings onto the card.
 */
internal fun formatDisplayTitle(
    rawTitle: String,
    rawUploader: String,
    fallbackUrl: String = "",
): DisplayTitle {
    val cleanUploader = rawUploader.trim().takeIf { it.isNotEmpty() && !looksLikeRawUrl(it) }
    val trimmedTitle = rawTitle.trim()

    if (trimmedTitle.isNotEmpty() && !looksLikeRawUrl(trimmedTitle)) {
        return DisplayTitle(title = trimmedTitle, subtitle = cleanUploader)
    }

    val targetUrl = trimmedTitle.takeIf(::looksLikeRawUrl) ?: fallbackUrl.trim()
    if (targetUrl.isEmpty()) {
        return DisplayTitle(title = FALLBACK_MEDIA_TITLE, subtitle = cleanUploader)
    }

    val parseCandidate =
        if (targetUrl.lowercase(Locale.ROOT).startsWith("www.")) "https://$targetUrl" else targetUrl
    val uri = runCatching { URI(parseCandidate) }.getOrNull()
    val rawHost = uri?.host?.takeIf { it.isNotBlank() }
    if (uri == null || rawHost == null) {
        return DisplayTitle(title = FALLBACK_MEDIA_TITLE, subtitle = cleanUploader)
    }

    val host = normalizeHost(rawHost)
    val segments = pathSegments(uri)
    val lowerPath = uri.rawPath.orEmpty().lowercase(Locale.ROOT)

    val (baseTitle, baseSubtitle) =
        when {
            host == "youtube.com" || host == "youtu.be" || host == "music.youtube.com" -> {
                val first = segments.firstOrNull()?.lowercase(Locale.ROOT)
                when {
                    first == "shorts" && segments.size >= 2 -> {
                        val id = decodeSegment(segments[1]).takeIf { it.isNotEmpty() }
                        "YouTube Short" to if (id != null) "youtube.com · $id" else "youtube.com"
                    }
                    host == "youtu.be" && segments.isNotEmpty() -> {
                        val id = decodeSegment(segments[0]).takeIf { it.isNotEmpty() }
                        "YouTube video" to if (id != null) "youtube.com · $id" else "youtube.com"
                    }
                    first == "watch" -> {
                        val id = queryParam(uri, "v")
                        "YouTube video" to if (id != null) "youtube.com · $id" else "youtube.com"
                    }
                    (first == "live" || first == "embed") && segments.size >= 2 -> {
                        val id = decodeSegment(segments[1]).takeIf { it.isNotEmpty() }
                        "YouTube video" to if (id != null) "youtube.com · $id" else "youtube.com"
                    }
                    first == "playlist" -> {
                        val id = queryParam(uri, "list")
                        "YouTube playlist" to if (id != null) "youtube.com · $id" else "youtube.com"
                    }
                    else -> "YouTube video" to "youtube.com"
                }
            }
            host == "instagram.com" -> {
                val reelIdx =
                    segments.indexOfFirst {
                        it.equals("reel", ignoreCase = true) || it.equals("reels", ignoreCase = true)
                    }
                when {
                    reelIdx >= 0 -> {
                        val id =
                            segments.getOrNull(reelIdx + 1)
                                ?.let(::decodeSegment)
                                ?.takeIf { it.isNotEmpty() && it.length <= 20 }
                        "Instagram reel" to
                            if (id != null) "instagram.com · $id" else "instagram.com"
                    }
                    segments.any { it.equals("stories", ignoreCase = true) } ->
                        "Instagram story" to "instagram.com"
                    else -> "Instagram post" to "instagram.com"
                }
            }
            host == "tiktok.com" || host == "vm.tiktok.com" || host == "vt.tiktok.com" ->
                "TikTok video" to "tiktok.com"
            host == "x.com" || host == "twitter.com" -> "X post" to "x.com"
            host == "soundcloud.com" -> "SoundCloud track" to "soundcloud.com"
            host == "open.spotify.com" || host == "spotify.com" -> {
                val spotifyTitle =
                    when {
                        "/playlist/" in lowerPath || lowerPath.endsWith("/playlist") ->
                            "Spotify playlist"
                        "/album/" in lowerPath || lowerPath.endsWith("/album") ->
                            "Spotify album"
                        "/episode/" in lowerPath ||
                            "/show/" in lowerPath ||
                            lowerPath.endsWith("/episode") ||
                            lowerPath.endsWith("/show") -> "Spotify podcast"
                        else -> "Spotify track"
                    }
                spotifyTitle to "spotify.com"
            }
            host == "audible.com" || host.startsWith("audible.") ->
                "Audible audiobook" to host
            host == "twitch.tv" -> "Twitch stream" to "twitch.tv"
            host == "vimeo.com" -> "Vimeo video" to "vimeo.com"
            else -> {
                val decodedLast = segments.lastOrNull()?.let(::decodeSegment)
                val isDirectMedia =
                    decodedLast != null &&
                        DIRECT_MEDIA_EXTENSIONS.any { ext ->
                            decodedLast.lowercase(Locale.ROOT).endsWith(ext) &&
                                decodedLast.length > ext.length
                        }
                when {
                    isDirectMedia -> decodedLast!! to host
                    host.isNotEmpty() -> host to null
                    else -> FALLBACK_MEDIA_TITLE to null
                }
            }
        }

    val combinedSubtitle =
        when {
            cleanUploader == null -> baseSubtitle
            baseSubtitle == null -> cleanUploader
            baseSubtitle.contains(cleanUploader, ignoreCase = true) -> baseSubtitle
            else -> "$cleanUploader · $baseSubtitle"
        }
    val finalTitle = baseTitle.trim().ifEmpty { FALLBACK_MEDIA_TITLE }
    return DisplayTitle(title = finalTitle, subtitle = combinedSubtitle)
}

internal enum class CardErrorCategory {
    DRM_UNSUPPORTED,
    AUTH_REQUIRED,
    NETWORK,
    RATE_LIMITED,
    LOW_STORAGE,
    GENERIC,
}

private val DRM_MARKER_REGEX =
    Regex(
        """drm[- ]protected|this video is drm|\bdrm\b|\bwidevine\b|\bplayready\b|\bfairplay\b|sample-aes|\bcenc\b""",
        RegexOption.IGNORE_CASE,
    )

private val LOW_STORAGE_MARKERS =
    listOf(
        "enospc",
        "no space left",
        "not enough storage",
        "not enough free",
        "not enough space",
        "insufficient storage",
        "insufficient free",
        "disk full",
        "low storage",
        "below 500 mb",
        "less than 500 mb",
    )

private val RATE_LIMITED_MARKER_REGEX =
    Regex(
        """\b429\b|rate[- ]?limit|too many requests|confirm you'?re not a bot|not a bot|\bcaptcha\b""",
        RegexOption.IGNORE_CASE,
    )

private val AUTH_REQUIRED_MARKERS =
    listOf(
        "http error 401",
        "http error 403",
        "login required",
        "sign in",
        "cookies required",
        "authentication required",
    )

private val NETWORK_MARKERS =
    listOf(
        "unknownhostexception",
        "unable to resolve host",
        "no address associated",
        "network is unreachable",
        "connection reset",
        "connection refused",
        "connection lost",
        "connectexception",
        "socketexception",
        "sockettimeoutexception",
        "timed out",
        "timeout",
        "econnreset",
        "econnrefused",
        "enetunreach",
        "failed to resolve",
        "temporary failure in name resolution",
    )

private val OFFLINE_WORD_REGEX = Regex("""\boffline\b""", RegexOption.IGNORE_CASE)

private val GENERIC_THROWABLE_NAMES =
    setOf("Throwable", "Exception", "RuntimeException", "IllegalStateException")

internal fun classifyCardError(state: DownloadState): CardErrorCategory? {
    val error = state as? Error ?: return null
    if (error.throwable is DrmProtectedStreamException || error.throwable.cause is DrmProtectedStreamException) {
        return CardErrorCategory.DRM_UNSUPPORTED
    }

    val combined =
        listOfNotNull(
                error.throwable::class.java.simpleName.takeIf { it !in GENERIC_THROWABLE_NAMES },
                error.throwable.message,
                error.throwable.cause?.let { cause ->
                    cause::class.java.simpleName.takeIf { it !in GENERIC_THROWABLE_NAMES }
                },
                error.throwable.cause?.message,
                error.message,
            )
            .filter { it.isNotBlank() }
            .joinToString("\n")
    val lower = combined.lowercase(Locale.ROOT)

    if (DRM_MARKER_REGEX.containsMatchIn(lower)) {
        return CardErrorCategory.DRM_UNSUPPORTED
    }
    if (LOW_STORAGE_MARKERS.any { it in lower }) {
        return CardErrorCategory.LOW_STORAGE
    }

    val family = DownloadErrorMessages.classify(combined)
    if (
        family == DownloadErrorMessages.ErrorFamily.RATE_LIMITED ||
            family == DownloadErrorMessages.ErrorFamily.BOT_CHECK ||
            RATE_LIMITED_MARKER_REGEX.containsMatchIn(lower)
    ) {
        return CardErrorCategory.RATE_LIMITED
    }
    if (
        error.reason == ErrorReason.LOGIN_REQUIRED ||
            error.throwable is DownloadErrorMessages.LoginRequiredError ||
            family == DownloadErrorMessages.ErrorFamily.LOGIN_REQUIRED ||
            family == DownloadErrorMessages.ErrorFamily.ACCESS_DENIED ||
            AUTH_REQUIRED_MARKERS.any { it in lower }
    ) {
        return CardErrorCategory.AUTH_REQUIRED
    }
    if (
        family == DownloadErrorMessages.ErrorFamily.TIMEOUT ||
            NETWORK_MARKERS.any { it in lower } ||
            OFFLINE_WORD_REGEX.containsMatchIn(lower)
    ) {
        return CardErrorCategory.NETWORK
    }

    return CardErrorCategory.GENERIC
}

@StringRes
internal fun cardErrorStringRes(category: CardErrorCategory): Int? =
    when (category) {
        CardErrorCategory.DRM_UNSUPPORTED -> R.string.card_error_drm_unsupported
        CardErrorCategory.AUTH_REQUIRED -> R.string.card_error_auth_required
        CardErrorCategory.NETWORK -> R.string.card_error_network
        CardErrorCategory.RATE_LIMITED -> R.string.card_error_rate_limited
        CardErrorCategory.LOW_STORAGE -> R.string.card_error_low_storage
        CardErrorCategory.GENERIC -> null
    }

private val PYTHON_TRACEBACK_HEADER =
    Regex("""^Traceback \(most recent call last\):$""", RegexOption.IGNORE_CASE)

private val PYTHON_FRAME_LINE = Regex("""^\s*File\s+".+",\s+line\s+\d+.*$""")

private val JAVA_STACK_FRAME_LINE = Regex("""^\s*at\s+[\w.$<>]+\(.*\)\s*$""")

private val JAVA_MORE_FRAMES_LINE = Regex("""^\s*\.\.\.\s+\d+\s+more\s*$""")

private val HTTP_HEADER_DUMP_LINE =
    Regex(
        """^(?:(?:send|reply|header):\s.*|[<>]\s+(?:GET|POST|HEAD|PUT|DELETE|PATCH|OPTIONS|HTTP/)\b.*|(?:User-Agent|Accept|Accept-Encoding|Accept-Language|Authorization|Cache-Control|Connection|Content-Length|Content-Type|Cookie|Set-Cookie|Date|ETag|Expires|Host|Location|Origin|Pragma|Referer|Server|Strict-Transport-Security|Transfer-Encoding|Vary|Via|X-[A-Za-z0-9-]+|Sec-[A-Za-z0-9-]+):\s.*)$""",
        RegexOption.IGNORE_CASE,
    )

private val CAUSED_BY_PREFIX = Regex("""^Caused by:\s*""", RegexOption.IGNORE_CASE)

private val LOG_LEVEL_PREFIX = Regex("""^(?:ERROR|WARNING|INFO|DEBUG):\s*""", RegexOption.IGNORE_CASE)

private val EXTRACTOR_TAG_ID_LOG_PREFIX =
    Regex(
        """^\[[A-Za-z0-9_+.:-]{1,32}\]\s+[A-Za-z0-9_-]{1,48}:\s+(?=(?:ERROR|WARNING|INFO|DEBUG):)""",
        RegexOption.IGNORE_CASE,
    )

private val EXTRACTOR_TAG_PREFIX = Regex("""^\[[A-Za-z0-9_+.:-]{1,32}\]\s*""")

private val QUALIFIED_EXCEPTION_PREFIX =
    Regex("""^(?:(?:[a-z_][\w]*\.)+)?[A-Z][A-Za-z0-9_$]*(?:Error|Exception|Throwable):\s*(?=\S)""")

private val STANDALONE_YTDLP_ID_PREFIX = Regex("""^([A-Za-z0-9_-]{6,48}):\s+(?=\S)""")

private val PLAIN_ENGLISH_WORD = Regex("""^[A-Z]?[a-z]+$""")

private val WHITESPACE_RUN = Regex("""\s+""")

private const val MAX_FALLBACK_ERROR_LENGTH = 120

private fun stripNoisyPrefixes(text: String): String {
    var current = text.trim()
    while (current.isNotEmpty()) {
        val next =
            when {
                CAUSED_BY_PREFIX.containsMatchIn(current) ->
                    current.replaceFirst(CAUSED_BY_PREFIX, "")
                LOG_LEVEL_PREFIX.containsMatchIn(current) ->
                    current.replaceFirst(LOG_LEVEL_PREFIX, "")
                EXTRACTOR_TAG_ID_LOG_PREFIX.containsMatchIn(current) ->
                    current.replaceFirst(EXTRACTOR_TAG_ID_LOG_PREFIX, "")
                EXTRACTOR_TAG_PREFIX.containsMatchIn(current) ->
                    current.replaceFirst(EXTRACTOR_TAG_PREFIX, "")
                QUALIFIED_EXCEPTION_PREFIX.containsMatchIn(current) ->
                    current.replaceFirst(QUALIFIED_EXCEPTION_PREFIX, "")
                else -> {
                    val idMatch = STANDALONE_YTDLP_ID_PREFIX.find(current)
                    if (idMatch != null && !PLAIN_ENGLISH_WORD.matches(idMatch.groupValues[1])) {
                        current.substring(idMatch.range.last + 1)
                    } else {
                        current
                    }
                }
            }.trim()
        if (next == current) break
        current = next
    }
    return current
}

private val EXPLICIT_ERROR_LINE =
    Regex(
        """^(?:ERROR:\s*|\[[A-Za-z0-9_+.:-]{1,32}\]\s*(?:[A-Za-z0-9_-]{3,48}:\s+)?ERROR:\s*|(?:(?:[a-z_][\w]*\.)+)?[A-Z][A-Za-z0-9_$]*Error:\s*(?=\S))""",
        RegexOption.IGNORE_CASE,
    )

internal fun sanitizeCardErrorFallback(raw: String): String? {
    if (raw.isBlank()) return null

    val keptLines = mutableListOf<String>()
    val explicitErrorLines = mutableListOf<String>()
    var inPythonTraceback = false

    for (rawLine in raw.lineSequence()) {
        val trimmed = rawLine.trim()
        if (PYTHON_TRACEBACK_HEADER.matches(trimmed)) {
            inPythonTraceback = true
            continue
        }
        if (inPythonTraceback) {
            if (trimmed.isEmpty() || PYTHON_FRAME_LINE.matches(rawLine) || rawLine.first().isWhitespace()) {
                continue
            }
            inPythonTraceback = false
        }
        if (trimmed.isEmpty()) continue
        if (PYTHON_FRAME_LINE.matches(rawLine)) continue
        if (JAVA_STACK_FRAME_LINE.matches(rawLine) || JAVA_MORE_FRAMES_LINE.matches(rawLine)) {
            continue
        }
        if (HTTP_HEADER_DUMP_LINE.matches(trimmed)) continue

        val isExplicitError = EXPLICIT_ERROR_LINE.containsMatchIn(trimmed)
        val cleanedLine = stripNoisyPrefixes(trimmed)
        if (cleanedLine.isNotEmpty()) {
            keptLines.add(cleanedLine)
            if (isExplicitError) {
                explicitErrorLines.add(cleanedLine)
            }
        }
    }

    if (keptLines.isEmpty()) return null

    val selected =
        if (explicitErrorLines.isNotEmpty()) {
            explicitErrorLines.last()
        } else {
            keptLines.joinToString(" ")
        }
    val collapsed = stripNoisyPrefixes(selected.replace(WHITESPACE_RUN, " ").trim())
    if (collapsed.isEmpty()) return null

    if (collapsed.length <= MAX_FALLBACK_ERROR_LENGTH) return collapsed

    val cutLimit = MAX_FALLBACK_ERROR_LENGTH - 1
    val candidate = collapsed.substring(0, cutLimit)
    val lastSpace = candidate.lastIndexOf(' ')
    val truncated =
        if (lastSpace >= cutLimit - 24) candidate.substring(0, lastSpace) else candidate
    return truncated.trimEnd(' ', ',', ';', ':', '-') + "…"
}

internal sealed interface CardErrorDisplay {
    data class Resource(@StringRes val resId: Int) : CardErrorDisplay

    data class Text(val message: String) : CardErrorDisplay
}

internal fun resolveCardErrorDisplay(state: DownloadState): CardErrorDisplay? {
    val error = state as? Error ?: return null
    if (error.throwable is DownloadErrorMessages.StorageMoveError) {
        return statusText(error)?.let(CardErrorDisplay::Text)
    }
    classifyCardError(error)?.let(::cardErrorStringRes)?.let { resId ->
        return CardErrorDisplay.Resource(resId)
    }
    statusLine(error)?.let { resId ->
        return CardErrorDisplay.Resource(resId)
    }
    when (val throwable = error.throwable) {
        is DownloadErrorMessages.NotReadyError ->
            return CardErrorDisplay.Resource(throwable.reasonRes)
        is DownloadErrorMessages.PlaylistShiftedError ->
            return CardErrorDisplay.Resource(R.string.status_playlist_shifted)
        is DownloadErrorMessages.AlreadyDownloadedError ->
            return CardErrorDisplay.Resource(R.string.status_already_downloaded)
    }
    val fallback =
        error.message.takeIf { it.isNotBlank() }?.let(::sanitizeCardErrorFallback)
            ?: error.throwable.message?.let(::sanitizeCardErrorFallback)
    return fallback?.let(CardErrorDisplay::Text)
}

internal fun shouldShowErrorRetry(state: DownloadState): Boolean =
    classifyCardError(state) != CardErrorCategory.DRM_UNSUPPORTED

internal fun hasCardCookieAction(state: DownloadState): Boolean =
    hasCookieAction(state) || classifyCardError(state) == CardErrorCategory.AUTH_REQUIRED
