package com.sleeve.app.download.engine

import com.sleeve.app.util.AUDIO_FILE_EXTENSIONS
import com.sleeve.app.util.Format
import com.sleeve.app.util.VideoInfo
import com.sleeve.app.util.sanitizeSegment
import java.util.concurrent.TimeUnit
import okhttp3.Request

private val DIRECT_AUDIO_EXTS = AUDIO_FILE_EXTENSIONS
private const val MAX_HEAD_REDIRECTS = 5

/** The direct-media lane: a raw URL is the artifact, so no extraction runs. */
internal object DirectMedia {

    /**
     * Sentinel returned by [fetchContentLength] when the URL or any redirect
     * target is rejected by the SSRF check (or the connect-time DNS filter).
     * Distinct from `-1L`, which callers/tests pass for an unknown server
     * Content-Length.
     */
    internal const val BLOCKED_REDIRECT_LENGTH = Long.MIN_VALUE

    /**
     * Sentinel returned by [fetchContentLength] when the host (or a redirect
     * target) could not be resolved. That is a network failure, not an SSRF
     * block, and is reported to the user as one.
     */
    internal const val UNRESOLVED_HOST_LENGTH = Long.MIN_VALUE + 1

    /** Why [resolveDirectVideoInfo] produced (or refused) a direct VideoInfo. */
    internal sealed interface DirectInfoResult {
        data class Ready(val info: VideoInfo) : DirectInfoResult

        /** URL or a redirect hop points at loopback/private/metadata space. */
        data object Blocked : DirectInfoResult

        /** DNS failed for [host]; surface it as a network error, still fail closed. */
        data class Unresolved(val host: String) : DirectInfoResult
    }

    /**
     * Best-effort content length for a direct media URL via a bounded HEAD
     * request; 0 means unknown, [BLOCKED_REDIRECT_LENGTH] means the URL (or a
     * redirect target) was rejected as SSRF, [UNRESOLVED_HOST_LENGTH] means DNS
     * failed. Callers run on background dispatchers (DownloaderV2.prepare
     * launches on Dispatchers.Default). No fallback guess is made when the
     * server withholds Content-Length.
     *
     * Production passes no [isAllowedInitialUrl] override and
     * `enforceSsrfDnsOnConnect = true`, so the HEAD goes through
     * [SsrfFilteringDns] and a DNS rebind between the URL check and connect
     * fails closed.
     */
    fun fetchContentLength(
        url: String,
        isAllowedInitialUrl: ((String) -> Boolean)? = null,
        enforceSsrfDnsOnConnect: Boolean = true,
    ): Long =
        when (val probe = probeContentLength(url, isAllowedInitialUrl, enforceSsrfDnsOnConnect)) {
            is LengthProbe.Length -> probe.value
            LengthProbe.Blocked -> BLOCKED_REDIRECT_LENGTH
            is LengthProbe.Unresolved -> UNRESOLVED_HOST_LENGTH
        }

    /** Result of the bounded HEAD probe, keeping which host failed DNS. */
    internal sealed interface LengthProbe {
        data class Length(val value: Long) : LengthProbe

        data object Blocked : LengthProbe

        /** [host] is the hop that failed to resolve (may be a redirect target). */
        data class Unresolved(val host: String) : LengthProbe
    }

    internal fun probeContentLength(
        url: String,
        isAllowedInitialUrl: ((String) -> Boolean)? = null,
        enforceSsrfDnsOnConnect: Boolean = true,
    ): LengthProbe {
        verdictProbe(url, isAllowedInitialUrl)?.let { return it }
        val client =
            probeHttpClient(enforceSsrfDnsOnConnect)
                .newBuilder()
                .connectTimeout(8, TimeUnit.SECONDS)
                .readTimeout(8, TimeUnit.SECONDS)
                .build()
        var currentUrl = url
        var hops = 0
        while (hops <= MAX_HEAD_REDIRECTS) {
            try {
                val request =
                    Request.Builder()
                        .url(currentUrl)
                        .head()
                        .header("User-Agent", "Mozilla/5.0 (Linux; Android)")
                        .build()
                client.newCall(request).execute().use { response ->
                    val code = response.code
                    if (code in 300..399) {
                        val location = response.header("Location")
                        if (location.isNullOrBlank() || hops >= MAX_HEAD_REDIRECTS) {
                            return LengthProbe.Length(0L)
                        }
                        val resolved =
                            resolveHttpRedirect(currentUrl, location) ?: return LengthProbe.Blocked
                        // Redirect hops always use the production check.
                        verdictProbe(resolved, null)?.let { return it }
                        currentUrl = resolved
                        hops++
                        return@use
                    }
                    val len = response.header("Content-Length")?.toLongOrNull() ?: -1L
                    return LengthProbe.Length(if (code in 200..299 && len > 0) len else 0L)
                }
                continue
            } catch (e: Throwable) {
                // Connect-time DNS filter rejected a rebind / private answer.
                // Matched by exception type through OkHttp's wrapping.
                if (isSsrfBlockedException(e)) return LengthProbe.Blocked
                // A DNS miss is a failed check, not "unknown size": stop here
                // so nothing downstream resolves the name again unpinned.
                if (isDnsFailureException(e)) return LengthProbe.Unresolved(hostOfUrl(currentUrl))
                return LengthProbe.Length(0L)
            }
        }
        return LengthProbe.Length(0L)
    }

    /** Null when [url] passes; otherwise the probe result for its verdict. */
    private fun verdictProbe(url: String, override: ((String) -> Boolean)?): LengthProbe? {
        val verdict =
            when {
                override == null -> evaluateRemoteUrl(url)
                override(url) -> RemoteUrlVerdict.SAFE
                else -> RemoteUrlVerdict.UNSAFE
            }
        return when (verdict) {
            RemoteUrlVerdict.SAFE -> null
            RemoteUrlVerdict.UNSAFE -> LengthProbe.Blocked
            RemoteUrlVerdict.UNRESOLVED -> LengthProbe.Unresolved(hostOfUrl(url))
        }
    }

    /**
     * Minimal VideoInfo for a raw media URL (gallery-dl item, sniffed page
     * asset): one synthetic "direct" format so the Ghost handoff transfers the
     * bytes without yt-dlp extraction. [contentLength] is injectable for
     * tests; production resolves it with a bounded HEAD only after the SSRF
     * check passes, so the queue card shows the real size instead of a
     * defaulting "0.00 MB". Null when the URL is blocked or unresolvable; use
     * [resolveDirectVideoInfo] when the caller needs to know which.
     */
    fun buildDirectVideoInfo(
        url: String,
        title: String,
        contentLength: Long? = null,
        isAllowedInitialUrl: ((String) -> Boolean)? = null,
        fallbackExt: String? = null,
        enforceSsrfDnsOnConnect: Boolean = true,
    ): VideoInfo? =
        (
            resolveDirectVideoInfo(
                url = url,
                title = title,
                contentLength = contentLength,
                isAllowedInitialUrl = isAllowedInitialUrl,
                fallbackExt = fallbackExt,
                enforceSsrfDnsOnConnect = enforceSsrfDnsOnConnect,
            ) as? DirectInfoResult.Ready
        )?.info

    /**
     * [buildDirectVideoInfo] with the refusal reason kept: one SSRF verdict
     * drives both the result and the user-facing error, so a DNS blip is
     * never shown as "Blocked unsafe direct URL" and a private answer is never
     * downgraded to a network error by a second lookup.
     */
    fun resolveDirectVideoInfo(
        url: String,
        title: String,
        contentLength: Long? = null,
        isAllowedInitialUrl: ((String) -> Boolean)? = null,
        fallbackExt: String? = null,
        enforceSsrfDnsOnConnect: Boolean = true,
    ): DirectInfoResult {
        val probe =
            if (contentLength != null) {
                verdictProbe(url, isAllowedInitialUrl)
                    ?: when (contentLength) {
                        // Callers may pass a sentinel from an earlier probe.
                        BLOCKED_REDIRECT_LENGTH -> LengthProbe.Blocked
                        UNRESOLVED_HOST_LENGTH -> LengthProbe.Unresolved(hostOfUrl(url))
                        else -> LengthProbe.Length(contentLength)
                    }
            } else {
                probeContentLength(url, isAllowedInitialUrl, enforceSsrfDnsOnConnect)
            }
        val resolvedLength =
            when (probe) {
                LengthProbe.Blocked -> return DirectInfoResult.Blocked
                is LengthProbe.Unresolved -> return DirectInfoResult.Unresolved(probe.host)
                is LengthProbe.Length -> probe.value
            }
        return DirectInfoResult.Ready(directVideoInfo(url, title, resolvedLength, fallbackExt))
    }

    private fun directVideoInfo(
        url: String,
        title: String,
        resolvedLength: Long,
        fallbackExt: String?,
    ): VideoInfo {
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
     * Null only means "not a direct stream, extract with yt-dlp". A refusal
     * is [DirectInfoResult.Blocked] or [DirectInfoResult.Unresolved] and must
     * end the task.
     *
     * @throws DrmProtectedStreamException when the stream is DRM-protected.
     */
    fun buildVideoInfoFromClassification(
        classification: StreamClassification,
        title: String,
    ): DirectInfoResult? {
        if (classification.blockedBySsrf) return DirectInfoResult.Blocked
        classification.unresolvedHost?.let { return DirectInfoResult.Unresolved(it) }
        return when (classification.kind) {
            StreamKind.DRM_PROTECTED ->
                throw DrmProtectedStreamException(
                    classification.drmMessage ?: DRM_UNSUPPORTED_MESSAGE,
                )
            StreamKind.HLS_MANIFEST,
            StreamKind.DASH_MANIFEST -> {
                when (evaluateRemoteUrl(classification.finalUrl)) {
                    RemoteUrlVerdict.SAFE -> Unit
                    RemoteUrlVerdict.UNSAFE -> return DirectInfoResult.Blocked
                    RemoteUrlVerdict.UNRESOLVED ->
                        return DirectInfoResult.Unresolved(hostOfUrl(classification.finalUrl))
                }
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
                val info =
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
                DirectInfoResult.Ready(info)
            }
            StreamKind.DIRECT_PROGRESSIVE ->
                resolveDirectVideoInfo(
                    url = classification.finalUrl,
                    title = title,
                    contentLength = classification.contentLength,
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
