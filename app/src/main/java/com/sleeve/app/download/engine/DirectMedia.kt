package com.sleeve.app.download.engine

import com.sleeve.app.util.AUDIO_FILE_EXTENSIONS
import com.sleeve.app.util.Format
import com.sleeve.app.util.VideoInfo
import com.sleeve.app.util.sanitizeSegment
import java.net.HttpURLConnection
import java.net.URI
import java.net.URL

private val DIRECT_AUDIO_EXTS = AUDIO_FILE_EXTENSIONS
private const val MAX_HEAD_REDIRECTS = 5

/** Stable default so production paths can detect the real SSRF checker by identity. */
private val DEFAULT_URL_ALLOW: (String) -> Boolean = ::isSafeRemoteUrl

/** The direct-media lane: a raw URL is the artifact, so no extraction runs. */
internal object DirectMedia {

    /**
     * Sentinel returned by [fetchContentLength] when the URL or any redirect
     * target is rejected by [isSafeRemoteUrl]. Distinct from `-1L`, which
     * callers/tests pass for an unknown server Content-Length.
     */
    internal const val BLOCKED_REDIRECT_LENGTH = Long.MIN_VALUE

    /**
     * Best-effort content length for a direct media URL via a bounded HEAD
     * request; 0 means unknown, [BLOCKED_REDIRECT_LENGTH] means the URL (or a
     * redirect target) was rejected by [isSafeRemoteUrl]. Callers run on
     * background dispatchers (DownloaderV2.prepare launches on
     * Dispatchers.Default). No fallback guess is made when the server
     * withholds Content-Length.
     */
    fun fetchContentLength(
        url: String,
        isAllowedInitialUrl: (String) -> Boolean = DEFAULT_URL_ALLOW,
    ): Long {
        if (!isAllowedInitialUrl(url)) return BLOCKED_REDIRECT_LENGTH
        val pinConnections = isAllowedInitialUrl === DEFAULT_URL_ALLOW
        var currentUrl = url
        var hops = 0
        while (hops <= MAX_HEAD_REDIRECTS) {
            if (hops > 0) {
                when (evaluateRemoteUrl(currentUrl)) {
                    RemoteUrlVerdict.UNSAFE -> return BLOCKED_REDIRECT_LENGTH
                    RemoteUrlVerdict.UNRESOLVED -> return 0L
                    RemoteUrlVerdict.SAFE -> Unit
                }
            }
            var conn: HttpURLConnection? = null
            try {
                conn =
                    if (pinConnections || hops > 0) {
                        when (val opened = openSsrfPinnedHttpUrlConnectionResult(currentUrl)) {
                            is SsrfConnectResult.Opened -> opened.connection
                            SsrfConnectResult.Unsafe -> return BLOCKED_REDIRECT_LENGTH
                            // DNS blip: unknown length, not an SSRF hard-block.
                            SsrfConnectResult.Unresolved -> return 0L
                        }
                    } else {
                        URL(currentUrl).openConnection() as HttpURLConnection
                    }
                conn.requestMethod = "HEAD"
                conn.connectTimeout = 8000
                conn.readTimeout = 8000
                conn.instanceFollowRedirects = false
                conn.setRequestProperty("User-Agent", "Mozilla/5.0 (Linux; Android)")
                val code = conn.responseCode
                if (code in 300..399) {
                    val location = conn.getHeaderField("Location")
                    runCatching { conn.inputStream?.close() }
                    if (location.isNullOrBlank() || hops >= MAX_HEAD_REDIRECTS) return 0L
                    val resolved =
                        runCatching { URI(currentUrl).resolve(location).toString() }.getOrNull()
                            ?: return BLOCKED_REDIRECT_LENGTH
                    when (evaluateRemoteUrl(resolved)) {
                        RemoteUrlVerdict.UNSAFE -> return BLOCKED_REDIRECT_LENGTH
                        RemoteUrlVerdict.UNRESOLVED -> return 0L
                        RemoteUrlVerdict.SAFE -> Unit
                    }
                    currentUrl = resolved
                    hops++
                    continue
                }
                val len = if (code in 200..299) conn.contentLengthLong else -1L
                if (code in 200..299) {
                    runCatching { conn.inputStream?.close() }
                } else {
                    runCatching { conn.errorStream?.close() }
                }
                return if (len > 0) len else 0L
            } catch (_: Throwable) {
                return 0L
            } finally {
                conn?.disconnect()
            }
        }
        return 0L
    }

    /**
     * Minimal VideoInfo for a raw media URL (gallery-dl item, sniffed page
     * asset): one synthetic "direct" format so the Ghost handoff transfers the
     * bytes without yt-dlp extraction. [contentLength] is injectable for
     * tests; production resolves it with a bounded HEAD only after
     * [isSafeRemoteUrl] passes, so the queue card shows the real size instead
     * of a defaulting "0.00 MB".
     */
    fun buildDirectVideoInfo(
        url: String,
        title: String,
        contentLength: Long? = null,
        isAllowedInitialUrl: (String) -> Boolean = DEFAULT_URL_ALLOW,
        fallbackExt: String? = null,
    ): VideoInfo? {
        if (!isAllowedInitialUrl(url)) return null
        val resolvedLength = contentLength ?: fetchContentLength(url, isAllowedInitialUrl)
        if (resolvedLength == BLOCKED_REDIRECT_LENGTH) return null
        val cleanUrl = url.substringBefore('#').substringBefore('?').substringBefore('？')
        val path = cleanUrl.substringBefore('?').substringAfterLast('/')
        val ext =
            path.substringAfterLast('.', "").lowercase().takeIf { it.length in 1..5 }
                ?: fallbackExt?.lowercase()?.takeIf { it.length in 1..5 }
        // Format.isAudioOnly() treats a null vcodec as audio-only, which would
        // file every direct image/video under the audio dir; classify by the
        // file extension instead.
        val directVcodec = if (ext in DIRECT_AUDIO_EXTS) "none" else "h264"
        val baseName =
            title.ifBlank { path }.ifBlank { cleanUrl }.let { sanitizeSegment(it) }
        val fullName = if (ext != null && !baseName.endsWith(".$ext")) "$baseName.$ext" else baseName
        // requestedFormats = the chosen file: ViewState.videoFormats and the
        // ghost-handoff candidate read requestedFormats first, and an empty
        // list would label the task "audio" in the queue header. Set a non-absent
        // acodec so Format.isVideoOnly() does not misclassify direct progressive
        // files as silent video strands and skip Ghost handoff.
        val directFormat =
            Format(
                formatId = "direct",
                ext = ext,
                url = url,
                vcodec = directVcodec,
                acodec = "aac",
            )
        return VideoInfo(
            id = Integer.toHexString(url.hashCode()),
            title = baseName,
            webpageUrl = url,
            originalUrl = url,
            extractor = "sleeve-direct",
            extractorKey = "SleeveDirect",
            ext = ext ?: "bin",
            filename = fullName,
            formats = listOf(directFormat),
            requestedFormats = listOf(directFormat),
            // Content-Length from the HEAD probe; 0 stays 0 (unknown) — the
            // size is never invented.
            fileSizeApprox = if (resolvedLength > 0) resolvedLength.toDouble() else .0,
        )
    }

    /**
     * Synthesizes a [VideoInfo] from a pre-flight [StreamClassification] so
     * HLS/DASH manifests hand off to N_m3u8DL-RE and direct progressive media
     * hands off to Ghost without running yt-dlp extraction first.
     *
     * @throws DrmProtectedStreamException when the stream is DRM-protected.
     */
    fun buildVideoInfoFromClassification(
        classification: StreamClassification,
        title: String,
    ): VideoInfo? {
        if (classification.blockedBySsrf) return null
        return when (classification.kind) {
            StreamKind.DRM_PROTECTED ->
                throw DrmProtectedStreamException(
                    classification.drmMessage ?: DRM_UNSUPPORTED_MESSAGE,
                )
            StreamKind.HLS_MANIFEST,
            StreamKind.DASH_MANIFEST -> {
                if (!isSafeRemoteUrl(classification.finalUrl)) return null
                val manifestExt =
                    if (classification.kind == StreamKind.HLS_MANIFEST) "m3u8" else "mpd"
                val cleanUrl =
                    classification.finalUrl
                        .substringBefore('#')
                        .substringBefore('?')
                        .substringBefore('？')
                val pathSegment = cleanUrl.substringAfterLast('/')
                val strippedPath =
                    pathSegment.substringBeforeLast('.', pathSegment).ifBlank { pathSegment }
                val baseName =
                    title.ifBlank { strippedPath }.ifBlank { cleanUrl }.let { sanitizeSegment(it) }
                val manifestFormat =
                    Format(
                        formatId = "manifest",
                        ext = manifestExt,
                        url = classification.finalUrl,
                        vcodec = "h264",
                        acodec = "aac",
                    )
                VideoInfo(
                    id = Integer.toHexString(classification.finalUrl.hashCode()),
                    title = baseName,
                    webpageUrl = classification.finalUrl,
                    originalUrl = classification.finalUrl,
                    extractor = "sleeve-manifest",
                    extractorKey = "SleeveManifest",
                    ext = manifestExt,
                    filename = baseName,
                    formats = listOf(manifestFormat),
                    requestedFormats = listOf(manifestFormat),
                    liveStatus = if (classification.isLive) "is_live" else null,
                )
            }
            StreamKind.DIRECT_PROGRESSIVE ->
                buildDirectVideoInfo(
                    url = classification.finalUrl,
                    title = title,
                    contentLength = classification.contentLength,
                    isAllowedInitialUrl = ::isSafeRemoteUrl,
                    fallbackExt = inferExtFromContentType(classification.contentType),
                )
            StreamKind.FALLBACK_YTDLP -> null
        }
    }

    private fun inferExtFromContentType(contentType: String): String? {
        val mime = contentType.substringBefore(';').trim().lowercase()
        return when (mime) {
            "video/mp4" -> "mp4"
            "video/webm" -> "webm"
            "video/x-matroska" -> "mkv"
            "video/quicktime" -> "mov"
            "video/mp2t" -> "ts"
            "video/x-flv" -> "flv"
            "video/3gpp" -> "3gp"
            "audio/mpeg", "audio/mp3" -> "mp3"
            "audio/mp4", "audio/x-m4a" -> "m4a"
            "audio/aac" -> "aac"
            "audio/ogg" -> "ogg"
            "audio/opus" -> "opus"
            "audio/flac", "audio/x-flac" -> "flac"
            "audio/wav", "audio/x-wav" -> "wav"
            "audio/webm" -> "weba"
            "image/jpeg" -> "jpg"
            "image/png" -> "png"
            "image/webp" -> "webp"
            "image/gif" -> "gif"
            "image/avif" -> "avif"
            "image/heic" -> "heic"
            "image/heif" -> "heif"
            else -> null
        }
    }
}
