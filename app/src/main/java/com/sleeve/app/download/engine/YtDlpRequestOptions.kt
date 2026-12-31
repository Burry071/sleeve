package com.sleeve.app.download.engine

import com.sleeve.app.App.Companion.context
import com.sleeve.app.util.CONVERT_ASS
import com.sleeve.app.util.CONVERT_LRC
import com.sleeve.app.util.CONVERT_M4A
import com.sleeve.app.util.CONVERT_MP3
import com.sleeve.app.util.CONVERT_SRT
import com.sleeve.app.util.CONVERT_VTT
import com.sleeve.app.util.DownloadUtil
import com.sleeve.app.util.FORMAT_COMPATIBILITY
import com.sleeve.app.util.FORMAT_QUALITY
import com.sleeve.app.util.FileUtil
import com.sleeve.app.util.FileUtil.getArchiveFile
import com.sleeve.app.util.FileUtil.getConfigFile
import com.sleeve.app.util.HIGH
import com.sleeve.app.util.LOW
import com.sleeve.app.util.M4A
import com.sleeve.app.util.MEDIUM
import com.sleeve.app.util.OPUS
import com.sleeve.app.util.RedditResolver
import com.sleeve.app.util.ULTRA_LOW
import com.sleeve.app.util.connectWithDelimiter
import com.yausername.youtubedl_android.YoutubeDLRequest

private const val CROP_ARTWORK_COMMAND =
    """--ppa "ffmpeg: -c:v mjpeg -vf crop=\"'if(gt(ih,iw),iw,ih)':'if(gt(iw,ih),ih,iw)'\"""""

/**
 * A path that can never exist. yt-dlp treats a missing `--ffmpeg-location` as
 * "no ffmpeg" and never starts the binary.
 */
internal const val FFMPEG_DISABLED_LOCATION = "/nonexistent/sleeve-ffmpeg-disabled"

/** Trailing args that point yt-dlp at a missing ffmpeg on a 16 KB page device. */
internal fun ffmpegDisabledArgs(pageSizeBytes: Long? = systemPageSizeBytes()): List<String> =
    if (is16KbPageSize(pageSizeBytes)) {
        listOf("--ffmpeg-location", FFMPEG_DISABLED_LOCATION)
    } else {
        emptyList()
    }

/**
 * youtubedl-android appends its own `--ffmpeg-location <nativeLibraryDir>/libffmpeg.so`
 * in executeImpl after the request options. yt-dlp's argparse keeps the last
 * occurrence, so the override goes into the custom command list, which
 * buildCommand emits after the options.
 */
internal fun YoutubeDLRequest.disableFfmpegOn16Kb(
    pageSizeBytes: Long? = systemPageSizeBytes(),
): YoutubeDLRequest =
    apply {
        val args = ffmpegDisabledArgs(pageSizeBytes)
        if (args.isNotEmpty()) addCommands(args)
    }

/**
 * True when the user asked for metadata, chapters or a thumbnail to be embedded
 * and the 16 KB page-size guard left out yt-dlp's ffmpeg postprocessors.
 */
internal fun metadataEmbeddingSkippedOn16Kb(
    preferences: DownloadUtil.DownloadPreferences,
    pageSizeBytes: Long? = systemPageSizeBytes(),
): Boolean =
    is16KbPageSize(pageSizeBytes) &&
        (preferences.embedMetadata || preferences.embedThumbnail)

internal fun YoutubeDLRequest.enableCookies(userAgentString: String): YoutubeDLRequest =
    DownloadUtil.enableCookies(this, userAgentString)

/**
 * Reddit hard-blocks non-browser user agents before the extractor can even
 * reach the JSON API, so requests for reddit hosts present as the browser this
 * device runs. Skipped when the user set a custom UA.
 */
internal fun YoutubeDLRequest.maybeRedditUserAgent(
    url: String,
    customUserAgentEnabled: Boolean,
): YoutubeDLRequest =
    apply {
        if (RedditResolver.isRedditHost(url) && !customUserAgentEnabled) {
            addOption("--user-agent", RedditResolver.BROWSER_UA)
        }
    }

private val CREDENTIAL_HEADER_LINE = Regex("""(?i)^\s*(Authorization|Proxy-Authorization)\s*:""")

/**
 * Headers the in-app browser sent for a captured stream. Without the Referer a
 * hotlink-protected CDN answers 403. yt-dlp scopes a Cookie header to the URL's
 * own domain, so it never reaches another host.
 *
 * Authorization and Proxy-Authorization are deliberately never passed to
 * yt-dlp: `--add-headers` applies to every request in the run, including CDNs,
 * HLS/DASH fragments, keys and redirects, so a bearer token scoped by
 * SessionHeaderVault to one origin would leak to other hosts. Proxy credentials
 * belong in the proxy URL or config, never in origin headers. Host-scoped
 * Authorization needs a host-scoped proxy/GuardProxy injection in a follow-up.
 */
internal fun YoutubeDLRequest.addCaptureHeaders(
    referer: String,
    userAgent: String,
    cookie: String,
): YoutubeDLRequest =
    apply {
        if (referer.isNotBlank()) addCaptureHeader("Referer", referer)
        if (userAgent.isNotBlank() && !hasOption("--user-agent")) addOption("--user-agent", userAgent)
        if (cookie.isNotBlank()) addCaptureHeader("Cookie", cookie)
    }

/** Fail closed if a captured value carries a credential header line. */
private fun YoutubeDLRequest.addCaptureHeader(name: String, value: String) {
    val safeValue =
        value
            .split(Regex("""\r?\n"""))
            .filterNot { CREDENTIAL_HEADER_LINE.containsMatchIn(it) }
            .joinToString("\r\n")
            .trim()
    if (safeValue.isNotBlank()) addOption("--add-headers", "$name:$safeValue")
}

internal fun YoutubeDLRequest.enableProxy(proxyUrl: String): YoutubeDLRequest =
    this.addOption("--proxy", proxyUrl)

/**
 * Proxy and IP family for one yt-dlp run. The user's proxy wins; otherwise
 * every http(s) URL (known extractor hosts, playlists and cookie-carrying
 * runs included) goes through [GuardProxy], and yt-dlp hands that `--proxy`
 * on to aria2c and ffmpeg, so none of them resolve hosts on their own.
 * Preflight probing still skips known hosts; routing does not. The
 * [DownloadUtil.DownloadPreferences.guardKnownExtractorHosts] flag (default
 * on) is the rollback switch for known-host routing.
 *
 * [userProxyInTemplate] is for custom commands. yt-dlp reads the template as a
 * config file, and a command-line `--proxy` beats a config-file one, so
 * adding the guard's `--proxy` would silently replace the user's own. When the
 * template sets a proxy, the guard stays out of the way, as it does for the
 * proxy setting.
 */
internal fun YoutubeDLRequest.applyNetworkRouting(
    url: String,
    preferences: DownloadUtil.DownloadPreferences,
    userProxyInTemplate: Boolean = false,
): YoutubeDLRequest =
    apply {
        when {
            preferences.proxy -> enableProxy(preferences.proxyUrl)
            userProxyInTemplate -> Unit
            StreamClassifier.shouldRouteThroughGuard(
                url,
                guardKnownExtractorHosts = preferences.guardKnownExtractorHosts,
            ) -> enableProxy(GuardProxy.url(ipv4Only = preferences.forceIpv4))
        }
        if (preferences.forceIpv4) addOption("-4")
    }

internal fun YoutubeDLRequest.useDownloadArchive(): YoutubeDLRequest =
    this.addOption("--download-archive", context.getArchiveFile().absolutePath)

internal fun YoutubeDLRequest.enableAria2c(): YoutubeDLRequest =
    this.addOption("--downloader", "libaria2c.so")

/** aria2c only takes plain files, so `-N` still applies to HLS/DASH with aria2c on. */
internal fun YoutubeDLRequest.applyTransferOptions(
    aria2c: Boolean,
    concurrentFragments: Int,
): YoutubeDLRequest =
    apply {
        if (aria2c) enableAria2c()
        if (concurrentFragments > 1) addOption("--concurrent-fragments", concurrentFragments)
    }

internal fun audioFormatSorter(preferences: DownloadUtil.DownloadPreferences): String =
    preferences.run {
        if (!useCustomAudioPreset) return@run ""
        val format =
            when (audioFormat) {
                M4A -> "acodec:aac"
                OPUS -> "acodec:opus"
                else -> ""
            }
        val quality =
            when (audioQuality) {
                HIGH -> "abr~192"
                MEDIUM -> "abr~128"
                LOW -> "abr~64"
                ULTRA_LOW -> "abr~32"
                else -> ""
            }
        return@run connectWithDelimiter(format, quality, delimiter = ",")
    }

internal fun videoFormatSorter(preferences: DownloadUtil.DownloadPreferences): String =
    preferences.run {
        val format =
            when (videoFormat) {
                FORMAT_COMPATIBILITY -> "proto,vcodec:h264,ext"
                FORMAT_QUALITY ->
                    if (supportAv1HardwareDecoding) {
                        "vcodec:av01"
                    } else {
                        "vcodec:vp9.2"
                    }

                else -> ""
            }
        val res =
            when (videoResolution) {
                1 -> "res:2160"
                2 -> "res:1440"
                3 -> "res:1080"
                4 -> "res:720"
                5 -> "res:480"
                6 -> "res:360"
                7 -> "+res"
                else -> ""
            }
        val sorter =
            if (videoFormat == FORMAT_COMPATIBILITY) {
                connectWithDelimiter(format, res, delimiter = ",")
            } else {
                connectWithDelimiter(res, format, delimiter = ",")
            }
        return@run sorter
    }

/** Combined `-S` value: video terms first, then the audio preset. */
internal fun formatSorter(preferences: DownloadUtil.DownloadPreferences): String =
    connectWithDelimiter(
        videoFormatSorter(preferences),
        audioFormatSorter(preferences),
        delimiter = ",",
    )

internal fun YoutubeDLRequest.addOptionsForVideoDownloads(
    settings: DownloadSettingsSnapshot,
    pageSizeBytes: Long? = systemPageSizeBytes(),
): YoutubeDLRequest {
    val request = this
    val ffmpegAllowed = !is16KbPageSize(pageSizeBytes)
    with(settings.preferences) {
        if (embedMetadata && ffmpegAllowed) request.addOption("--add-metadata")
        request.addOption("--no-embed-info-json")
        // "direct" is the direct-lane marker, not a yt-dlp format id.
        // When such a task falls back to yt-dlp (e.g. a manifest URL
        // with the Ghost engine off), the format sorter must pick the
        // format — `-f direct` always fails format selection.
        if (formatIdString.isNotEmpty() && formatIdString != DownloadUtil.DIRECT_FORMAT_ID) {
            request.addOption("-f", formatIdString)
            if (mergeAudioStream) {
                request.addOption("--audio-multistreams")
            }
        } else if (!ffmpegAllowed) {
            // No ffmpeg to merge separate streams: pick one muxed file, not bv*+ba.
            request.addOption("-f", "b[ext=mp4]/b")
        } else {
            request.applyFormatSorter(settings.preferences, formatSorter(settings.preferences))
        }
        if (downloadSubtitle) {
            if (autoSubtitle) {
                request.addOption("--write-auto-subs")
                if (!autoTranslatedSubtitles) {
                    request.addOption("--extractor-args", "youtube:skip=translated_subs")
                }
            }
            subtitleLanguage
                .takeIf { it.isNotEmpty() }
                ?.let { request.addOption("--sub-langs", it) }
            if (embedSubtitle && ffmpegAllowed) {
                request.addOption("--embed-subs")
                if (keepSubtitle) {
                    request.addOption("--write-subs")
                }
            } else {
                request.addOption("--write-subs")
            }
            when (convertSubtitle) {
                CONVERT_ASS -> if (ffmpegAllowed) request.addOption("--convert-subs", "ass")
                CONVERT_SRT -> if (ffmpegAllowed) request.addOption("--convert-subs", "srt")
                CONVERT_VTT -> if (ffmpegAllowed) request.addOption("--convert-subs", "vtt")
                CONVERT_LRC -> if (ffmpegAllowed) request.addOption("--convert-subs", "lrc")
                else -> {}
            }
        }
        if (ffmpegAllowed && (mergeToMkv || settings.preferMp4)) {
            val target =
                when {
                    // The explicit toggle always wins over "Prefer MP4".
                    settings.mergeOutputMkv -> "mkv"
                    settings.preferMp4 -> "mp4/mkv"
                    else -> "mkv" // merge forced by embedded subtitles
                }
            request.addOption("--remux-video", target)
            request.addOption("--merge-output-format", target)
        }
        if (embedThumbnail && ffmpegAllowed) {
            request.addOption("--embed-thumbnail")
        }
        if (embedMetadata && videoClips.isEmpty() && ffmpegAllowed) {
            request.addOption("--embed-chapters")
        }
    }
    return request.disableFfmpegOn16Kb(pageSizeBytes)
}

internal fun YoutubeDLRequest.addOptionsForAudioDownloads(
    id: String,
    settings: DownloadSettingsSnapshot,
    playlistUrl: String,
    playlistTrackIndex: Int = 0,
    playlistTitle: String = "",
    pageSizeBytes: Long? = systemPageSizeBytes(),
): YoutubeDLRequest {
    val request = this
    val ffmpegAllowed = !is16KbPageSize(pageSizeBytes)
    with(settings.preferences) {
        if (ffmpegAllowed) request.addOption("-x")
        if (downloadSubtitle) {
            request.addOption("--write-subs")

            if (autoSubtitle) {
                request.addOption("--write-auto-subs")
                if (!autoTranslatedSubtitles) {
                    request.addOption("--extractor-args", "youtube:skip=translated_subs")
                }
            }
            subtitleLanguage
                .takeIf { it.isNotEmpty() }
                ?.let { request.addOption("--sub-langs", it) }
            when (convertSubtitle) {
                CONVERT_ASS -> if (ffmpegAllowed) request.addOption("--convert-subs", "ass")
                CONVERT_SRT -> if (ffmpegAllowed) request.addOption("--convert-subs", "srt")
                CONVERT_VTT -> if (ffmpegAllowed) request.addOption("--convert-subs", "vtt")
                CONVERT_LRC -> if (ffmpegAllowed) request.addOption("--convert-subs", "lrc")
                else -> {}
            }
        }
        if (formatIdString.isNotEmpty() && formatIdString != DownloadUtil.DIRECT_FORMAT_ID) {
            request.addOption("-f", formatIdString)
            if (mergeAudioStream) {
                request.addOption("--audio-multistreams")
            }
        } else if (!ffmpegAllowed) {
            // `-x` normally sets this default; without it, pick audio-only
            // explicitly so the fallback is not a combined video file.
            request.addOption("-f", "bestaudio/best")
        } else if (!convertAudio) {
            request.applyFormatSorter(settings.preferences, audioFormatSorter(settings.preferences))
        }
        // Conversion is a postprocessor, not a format pick: a user-chosen
        // audio format still has to come out as MP3/M4A when they asked for it.
        if (convertAudio && ffmpegAllowed) {
            when (audioConvertFormat) {
                CONVERT_MP3 -> request.addOption("--audio-format", "mp3")
                CONVERT_M4A -> request.addOption("--audio-format", "m4a")
            }
        }

        if (embedMetadata && ffmpegAllowed) {
            request.addOption("--embed-metadata")
        }
        if (embedThumbnail && ffmpegAllowed) {
            request.addOption("--embed-thumbnail")
            if (!createThumbnail) {
                request.addOption("--convert-thumbnails", "jpg")
            }

            if (cropArtwork) {
                val configFile = context.getConfigFile(id)
                FileUtil.writeContentToFile(CROP_ARTWORK_COMMAND, configFile)
                request.addOption("--config", configFile.absolutePath)
            }
        }
        request.addOption("--parse-metadata", "%(release_year,upload_date)s:%(meta_date)s")

        if (playlistUrl.isNotEmpty()) {
            request.addOption("--parse-metadata", "%(album,playlist,title)s:%(meta_album)s")
            request.addOption("--parse-metadata", "%(track_number,playlist_index)d:%(meta_track)s")
        } else if (playlistTrackIndex > 0) {
            val safeAlbum =
                playlistTitle.trim().replace("%", "%%").replace(":", " -")
            val albumExpr =
                if (safeAlbum.isNotEmpty()) "%(album,playlist|$safeAlbum)s:%(meta_album)s"
                else "%(album,playlist,title)s:%(meta_album)s"
            request.addOption("--parse-metadata", albumExpr)
            request.addOption(
                "--parse-metadata",
                "%(track_number,playlist_index|$playlistTrackIndex)d:%(meta_track)s",
            )
        } else {
            request.addOption("--parse-metadata", "%(album,title)s:%(meta_album)s")
        }
    }
    return request.disableFfmpegOn16Kb(pageSizeBytes)
}
