package com.sleeve.app.download.engine

import android.os.Build
import android.util.Log
import com.sleeve.app.App
import com.sleeve.app.App.Companion.audioDownloadDir
import com.sleeve.app.App.Companion.context
import com.sleeve.app.App.Companion.videoDownloadDir
import com.sleeve.app.R
import com.sleeve.app.download.CompletedNote
import com.sleeve.app.ghostengine.GhostEngine
import com.sleeve.app.util.ArchiveIndex
import com.sleeve.app.util.DownloadErrorMessages
import com.sleeve.app.util.DownloadUtil.OUTPUT_TEMPLATE_CHAPTERS
import com.sleeve.app.util.DownloadUtil.OUTPUT_TEMPLATE_CLIPS
import com.sleeve.app.util.DownloadUtil.OUTPUT_TEMPLATE_SPLIT
import com.sleeve.app.util.DownloadUtil.PLAYLIST_TITLE_SUBDIRECTORY_PREFIX
import com.sleeve.app.util.FileUtil.getArchiveFile
import com.sleeve.app.util.FileUtil.getExternalTempDir
import com.sleeve.app.util.FileUtil.getSdcardTempDir
import com.sleeve.app.util.OutputTemplate
import com.sleeve.app.util.M4bPlan
import com.sleeve.app.util.VideoClip
import com.sleeve.app.util.isNumberInRange
import com.sleeve.app.util.sanitizeSegment
import com.sleeve.app.util.ytdlpEngineGate
import com.yausername.youtubedl_android.YoutubeDL
import com.yausername.youtubedl_android.YoutubeDLRequest
import java.io.File
import java.util.Locale
import kotlinx.coroutines.CancellationException

/**
 * The stock yt-dlp lane and the last rung of the ladder. Re-extracts on every
 * attempt with a rotating `player_client` set: the client that won the info
 * fetch may still be refused the media GET, so each failure steps down to
 * yt-dlp's own selection and then the no-JS "tv" rung.
 */
internal object YtDlpTransferEngine : TransferEngine {

    override suspend fun transfer(job: TransferJob): Result<List<String>>? =
        transfer(job, systemPageSizeBytes())

    internal suspend fun transfer(
        job: TransferJob,
        pageSizeBytes: Long?,
    ): Result<List<String>>? {
        val videoInfo = job.videoInfo
        val settings = job.settings
        val url = job.url
        val downloadPreferences = job.preferences

        with(downloadPreferences) {
            // Clips and chapter splits need ffmpeg; on a 16 KB page device the
            // flags would fail, so skip them once for every attempt.
            val clipPlan =
                planClipAndSplit(
                    videoClips = videoClips,
                    splitByChapter = splitByChapter,
                    pageSizeBytes = pageSizeBytes,
                    logWarn = { Log.w(TRANSFER_TAG, it) },
                )
            // The download re-extracts, so the winning info-fetch rung goes
            // first — including a null win, which is yt-dlp's own selection.
            // That win is no media win: SABR-era YouTube can 403 the media GET
            // of a client that claimed the info fine ("SABR-only streaming").
            // Any failure rotates down the ladder; the rung list is fixed up
            // front so a cancel or a rotation cannot change what comes next.
            val ladder: List<String?> =
                extractionLadder(
                    url = url,
                    recorded = ExtractionClients.get(job.taskId),
                    hasRecordedWin = ExtractionClients.hasWin(job.taskId),
                )
            val downloadStartedAtMs = System.currentTimeMillis()
            // Off for the rest of the ladder once aria2c's finished part is
            // handed to yt-dlp's own downloader.
            var useAria2c = aria2c
            // The file the running attempt writes, for reading what aria2c left.
            var lastDestination: String? = null
            fun engineLabel() = if (useAria2c) "aria2c" else "yt-dlp"
            GhostEngine.publishProgress(
                GhostEngine.EngineProgress(
                    taskId = job.taskId,
                    state = GhostEngine.TaskState.RUNNING,
                    downloadedBytes = 0L,
                    totalBytes = -1L,
                    speedBps = 0L,
                    engineName = engineLabel(),
                    failoverReason = job.failoverReason,
                )
            )
            val telemetryCallback: ((Float, Long, String) -> Unit)? = { progress, etaInSeconds, rawLine ->
                // Tool output can echo the --proxy URL; redact once here
                // so progress state and logs never carry the guard secret.
                val line = GuardProxy.redact(rawLine)
                Aria2cOutcome.destinationOf(line)?.let { lastDestination = it }
                parseYtDlpLineProgress(
                        taskId = job.taskId,
                        line = line,
                        percent = progress,
                        engineName = engineLabel(),
                        failoverReason = job.failoverReason,
                    )
                    ?.let { GhostEngine.publishProgress(it) }
                job.progressCallback?.invoke(progress, etaInSeconds, line)
            }
            // The finish line needs the exact file THIS attempt wrote, not a
            // folder-mtime guess (which cross-contaminates concurrent downloads
            // and leaves splitByChapter without its unsplit master). The report
            // is a cache file read once and removed in finally.
            var attemptIndex = 0
            // yt-dlp's own metadata/thumbnail postprocessors are left out on a
            // 16 KB page device, so attach the same note the direct engines use.
            fun noteMetadataSkippedOn16Kb() {
                if (metadataEmbeddingSkippedOn16Kb(downloadPreferences)) {
                    Log.w(
                        TRANSFER_TAG,
                        "ffmpeg: metadata embedding skipped on a 16 KB page-size device",
                    )
                    job.onNote(CompletedNote.METADATA_NOT_EMBEDDED)
                }
            }
            while (attemptIndex < ladder.size) {
                val clients = ladder[attemptIndex]
                if (!job.isActive()) return Result.failure(CancellationException("task canceled"))
                lastDestination = null
                val processId = job.processIdFactory()
                job.onProcessStarted(processId)
                val request =
                    YoutubeDLRequest(url)
                        .maybeRedditUserAgent(url, settings.customUserAgentEnabled)
                        .applyQuickJsRuntime(JsEngineProbe.qjsPath(context))
                runCatching { request.applyNetworkRouting(url, downloadPreferences) }
                    .onFailure { return Result.failure(it) }
                if (clients != null) {
                    Log.i(
                        TRANSFER_TAG,
                        "download attempt ${attemptIndex + 1}: player_client=$clients",
                    )
                    request.addOption("--extractor-args", "youtube:player_client=$clients")
                } else {
                    Log.i(TRANSFER_TAG, "download attempt ${attemptIndex + 1}: yt-dlp default clients")
                }
                val pathBuilder = StringBuilder()
                val outputBuilder = StringBuilder()
                val pathReport = M4bPlan.reportFile(context.cacheDir, job.taskId)
                pathReport.delete()
                var produced: File? = null

                val attemptFailure =
                    try {
                        request
                            .apply {
                        addOption("--no-mtime")
                        //                addOption("-v")
                        if (cookies) {
                            enableCookies(userAgentString)
                        }
                        // A gallery item or a stream captured in the browser: the
                        // CDN wants the page it came from, or it answers 403.
                        val directReferer =
                            referer.ifBlank {
                                if (
                                    galleryDirect &&
                                        (url.contains("cdninstagram") || url.contains("fbcdn"))
                                ) {
                                    "https://www.instagram.com/"
                                } else {
                                    ""
                                }
                            }
                        val sessionHeaders =
                            SessionHeaderVault.headersForTarget(job.taskId, url)
                        // yt-dlp scopes Cookie to the URL's own domain, but
                        // --add-headers sends Authorization and
                        // Proxy-Authorization to every fragment, key and
                        // redirect in the run. Only Cookie goes here.
                        addCaptureHeaders(
                            referer = directReferer,
                            userAgent = if (referer.isNotBlank() && !cookies) userAgentString else "",
                            cookie = sessionHeaders["Cookie"].orEmpty(),
                        )
                        if (restrictFilenames) {
                            addOption("--restrict-filenames")
                        }
                        if (debug) {
                            addOption("-v")
                        }
                        if (useDownloadArchive) {
                            val archiveFile = context.getArchiveFile()
                            if (
                                ArchiveIndex.contains(
                                    archiveFile,
                                    videoInfo.extractorKey,
                                    videoInfo.id,
                                )
                            ) {
                                // Returned, not thrown: this site has no
                                // surrounding try/catch, and a throw would
                                // escape the caller's onFailure and wedge the
                                // task in Running.
                                return Result.failure(
                                    DownloadErrorMessages.AlreadyDownloadedError(
                                        extractorKey = videoInfo.extractorKey,
                                        id = videoInfo.id,
                                        message = context.getString(R.string.download_archive_error),
                                    )
                                )
                            } else {
                                useDownloadArchive()
                            }
                        }

                        if (rateLimit && maxDownloadRate.isNumberInRange(1, 1000000)) {
                            addOption("-r", "${maxDownloadRate}K")
                        }

                        val playlistSubdir =
                            playlistSubdirectoryPrefix(
                                videoInfoPlaylist = videoInfo.playlist,
                                jobPlaylistTitle = job.playlistTitle,
                                inPlaylist = job.playlistItem != 0 || job.playlistTrackIndex != 0,
                                subdirectoryPlaylistTitle = subdirectoryPlaylistTitle,
                            )
                        if (job.playlistItem != 0) {
                            addOption("--playlist-items", job.playlistItem)
                            //                    addOption("--compat-options",
                            // "no-youtube-unavailable-videos")
                        } else {
                            addOption("--no-playlist")
                        }
                        if (playlistSubdir.isNotEmpty()) {
                            outputBuilder.append(playlistSubdir)
                        }

                        applyTransferOptions(
                            aria2c = useAria2c,
                            concurrentFragments = concurrentFragments,
                        )

                        val pickedFormats =
                            selectedFormats(formatIdString, videoInfo.formats.orEmpty())
                        val toAudioDir =
                            outputIsAudio(extractAudio, pickedFormats) ||
                                (pickedFormats.isEmpty() && videoInfo.vcodec == "none")
                        if (toAudioDir) {
                            if (privateDirectory) pathBuilder.append(App.privateDownloadDir)
                            else pathBuilder.append(audioDownloadDir)
                            addOptionsForAudioDownloads(
                                id = videoInfo.id,
                                settings = settings,
                                playlistUrl = job.playlistUrl,
                                playlistTrackIndex = job.playlistTrackIndex,
                                playlistTitle = videoInfo.playlist?.takeIf { it.isNotBlank() } ?: job.playlistTitle,
                            )
                        } else {
                            if (privateDirectory) pathBuilder.append(App.privateDownloadDir)
                            else pathBuilder.append(videoDownloadDir)
                            addOptionsForVideoDownloads(settings)
                        }
                        if (sponsorBlock) {
                            if (is16KbPageSize(pageSizeBytes)) {
                                Log.w(
                                    TRANSFER_TAG,
                                    "ffmpeg: SponsorBlock removal skipped on a 16 KB page-size device",
                                )
                            } else {
                                addOption("--sponsorblock-remove", sponsorBlockCategory)
                            }
                        }

                        if (createThumbnail) {
                            addOption("--write-thumbnail")
                            if (!is16KbPageSize(pageSizeBytes)) {
                                addOption(
                                    "--convert-thumbnails",
                                    if (embedThumbnail) "jpg" else "png",
                                )
                            }
                        }
                        if (subdirectoryExtractor) {
                            pathBuilder.append("/${videoInfo.extractorKey}")
                        }

                        if (sdcard) {
                            addOption("-P", context.getSdcardTempDir(videoInfo.id).absolutePath)
                        } else {
                            addOption("-P", pathBuilder.toString())
                        }

                        clipPlan.clips.forEach {
                            addOption(
                                "--download-sections",
                                "*%d-%d".format(locale = Locale.US, it.start, it.end),
                            )
                        }
                        if (newTitle.isNotEmpty()) {
                            addCommands(listOf("--replace-in-metadata", "title", ".+", newTitle))
                        }
                        if (Build.VERSION.SDK_INT > 23 && !sdcard)
                            addOption("-P", "temp:" + getExternalTempDir())

                        if (clipPlan.splitByChapter) {
                            addOption("-o", OutputTemplate.bounded(OUTPUT_TEMPLATE_CHAPTERS))
                            addOption("--split-chapters")
                        }

                        // Fields are capped in bytes by OutputTemplate.bounded; the trim only
                        // covers literal text in a custom template.
                        addOption("--trim-filenames", "200")

                        val output =
                            if (clipPlan.splitByChapter) {
                                OUTPUT_TEMPLATE_SPLIT
                            } else if (clipPlan.clips.isEmpty()) {
                                outputTemplate
                            } else {
                                OUTPUT_TEMPLATE_CLIPS
                            }

                        addOption("-o", OutputTemplate.bounded(outputBuilder.append(output).toString()))

                        addCommands(
                            listOf(
                                "--print-to-file",
                                "after_move:filepath",
                                pathReport.absolutePath,
                            )
                        )

                    }
                            .runCatching {
                                ytdlpEngineGate.use {
                                    YoutubeDL.getInstance()
                                        .execute(
                                            request = this,
                                            processId = processId,
                                            callback = telemetryCallback,
                                        )
                                }
                            }
                            .exceptionOrNull()
                            .also {
                                val outDir =
                                    if (sdcard) context.getSdcardTempDir(videoInfo.id)
                                    else File(pathBuilder.toString())
                                produced = M4bPlan.producedFrom(pathReport, outDir)
                            }
                    } finally {
                        pathReport.delete()
                    }
                if (attemptFailure == null) {
                    noteMetadataSkippedOn16Kb()
                    return onFinishDownloading(
                        preferences = downloadPreferences,
                        videoInfo = videoInfo,
                        downloadPath = pathBuilder.toString(),
                        sdcardUri = sdcardUri,
                        startedAtMs = downloadStartedAtMs,
                        produced = produced,
                        m4bTagOverrides = job.m4bTagOverrides,
                        isActive = job.isActive,
                        onNote = job.onNote,
                        onLocalDurationMs = job.onLocalDurationMs,
                    )
                }
                val failureMessage = attemptFailure.message.orEmpty()
                // A cancel or a killed process is not a client refusal; rotating
                // would restart the download the user just stopped.
                if (!job.isActive() || attemptFailure is YoutubeDL.CanceledException) {
                    return Result.failure(GuardProxy.redactFailure(attemptFailure))
                }
                // A guard-proxy block is terminal on every rung, same as
                // extraction; an origin 403 still rotates clients.
                if (YtDlpExtractor.isGuardProxyBlock(failureMessage)) {
                    Log.e(
                        TRANSFER_TAG,
                        "download blocked by guard proxy: ${GuardProxy.redact(failureMessage)}",
                    )
                    return Result.failure(GuardProxy.redactFailure(attemptFailure))
                }
                // aria2c can exit 22 after writing every byte. Rerun this rung with yt-dlp's own
                // downloader, which finds the whole part and renames it.
                if (useAria2c && Aria2cOutcome.finishedDespiteExit(failureMessage, lastDestination)) {
                    Log.w(
                        TRANSFER_TAG,
                        "aria2c exited 22 with a finished part; finishing with yt-dlp's downloader",
                    )
                    useAria2c = false
                    continue
                }
                // Extraction success is no media success: the parallel info
                // call never touches the media host. Any rung-1/rung-2 failure
                // costs one more attempt; the next rung re-extracts fresh.
                if (attemptIndex < ladder.lastIndex) {
                    Log.w(
                        TRANSFER_TAG,
                        "player_client=${clients ?: "<yt-dlp default>"} failure: " +
                            "${GuardProxy.redact(failureMessage)}; rotating extraction clients",
                    )
                    ExtractionClients.clear(job.taskId)
                    attemptIndex++
                    continue
                }
                // The caller retries an aria2c failure with yt-dlp's own
                // downloader, which would resume over aria2c's holes.
                if (useAria2c && Aria2cOutcome.clearUnfinished(lastDestination)) {
                    Log.w(TRANSFER_TAG, "removed an unfinished aria2c part before the retry")
                }
                if (
                    sponsorBlock &&
                        failureMessage.contains(
                            "Unable to communicate with SponsorBlock API",
                        )
                ) {
                    Log.w(TRANSFER_TAG, "SponsorBlock unreachable: ${redactUrls(GuardProxy.redact(failureMessage))}")
                    noteMetadataSkippedOn16Kb()
                    return onFinishDownloading(
                        preferences = downloadPreferences,
                        videoInfo = videoInfo,
                        downloadPath = pathBuilder.toString(),
                        sdcardUri = sdcardUri,
                        startedAtMs = downloadStartedAtMs,
                        produced = produced,
                        m4bTagOverrides = job.m4bTagOverrides,
                        isActive = job.isActive,
                        onNote = job.onNote,
                        onLocalDurationMs = job.onLocalDurationMs,
                    )
                }
                Log.e(
                    TRANSFER_TAG,
                    "download failed on player_client=${clients ?: "<yt-dlp default>"}: " +
                        GuardProxy.redact(failureMessage),
                )
                // The message reaches Task state, the error report and the
                // output log; with -v it carries the --proxy URL.
                return Result.failure(GuardProxy.redactFailure(attemptFailure))
            }
            // Every rung returns above; kept for exhaustiveness.
            return Result.failure(IllegalStateException("download failed"))
        }
    }

    private val YT_DLP_BYTES_SPEED_REGEX =
        Regex(
            """\[download]\s+(?:(\d+(?:\.\d+)?)%\s+(of)\s+~?\s*)?([0-9.]+\s*[KMGTP]?i?B)(?:\s+in\s+\S+)?(?:\s+at\s+([0-9.]+\s*[KMGTP]?i?B)/s)?""",
            RegexOption.IGNORE_CASE,
        )

    private val ARIA2_BYTES_SPEED_REGEX =
        Regex(
            """\[#[0-9a-f]+\s+([0-9.]+\s*[KMGTP]?i?B)/([0-9.]+\s*[KMGTP]?i?B)\([^)]*\).*?DL:([0-9.]+\s*[KMGTP]?i?B)""",
            RegexOption.IGNORE_CASE,
        )

    /**
     * Parse a yt-dlp or aria2c stdout line into an [GhostEngine.EngineProgress]
     * snapshot for [TaskProgressRegistry]. Returns null for non-transfer lines.
     */
    internal fun parseYtDlpLineProgress(
        taskId: String,
        line: String,
        percent: Float,
        engineName: String,
        failoverReason: String = "",
    ): GhostEngine.EngineProgress? {
        val trimmed = line.lineSequence().lastOrNull { it.isNotBlank() }?.trim() ?: return null
        ARIA2_BYTES_SPEED_REGEX.find(trimmed)?.let { match ->
            val downloaded = parseByteSize(match.groupValues[1]) ?: 0L
            val total = parseByteSize(match.groupValues[2]) ?: -1L
            val speedBps = parseByteSize(match.groupValues[3]) ?: 0L
            return GhostEngine.EngineProgress(
                taskId = taskId,
                state = GhostEngine.TaskState.RUNNING,
                downloadedBytes = downloaded,
                totalBytes = total,
                speedBps = speedBps,
                engineName = "aria2c",
                failoverReason = failoverReason,
            )
        }
        YT_DLP_BYTES_SPEED_REGEX.find(trimmed)?.let { match ->
            val hasTotal = match.groupValues[2].equals("of", ignoreCase = true)
            val parsedSize = parseByteSize(match.groupValues[3]) ?: -1L
            val pct =
                match.groupValues[1].toFloatOrNull()
                    ?: percent.takeIf { it >= 0f }
                    ?: -1f
            val total: Long
            val downloaded: Long
            if (hasTotal) {
                total = parsedSize
                downloaded =
                    if (total > 0L && pct >= 0f) {
                        (total * (pct.coerceIn(0f, 100f) / 100.0)).toLong()
                    } else 0L
            } else {
                total = -1L
                downloaded = parsedSize.coerceAtLeast(0L)
            }
            val speedBps =
                match.groupValues[4].takeIf { it.isNotBlank() }?.let(::parseByteSize) ?: 0L
            return GhostEngine.EngineProgress(
                taskId = taskId,
                state = GhostEngine.TaskState.RUNNING,
                downloadedBytes = downloaded,
                totalBytes = total,
                speedBps = speedBps,
                engineName = engineName,
                failoverReason = failoverReason,
            )
        }
        return null
    }
}

internal fun playlistSubdirectoryPrefix(
    videoInfoPlaylist: String?,
    jobPlaylistTitle: String,
    inPlaylist: Boolean,
    subdirectoryPlaylistTitle: Boolean,
): String {
    if (!subdirectoryPlaylistTitle || !inPlaylist) return ""
    if (!videoInfoPlaylist.isNullOrEmpty()) return PLAYLIST_TITLE_SUBDIRECTORY_PREFIX
    val safeTitle =
        sanitizeSegment(
                jobPlaylistTitle,
                collapseWhitespace = true,
                trimWhitespace = true,
            )
            .replace("%", "%%")
    return if (safeTitle.isNotEmpty()) "$safeTitle/" else ""
}

/** Clip ranges and chapter splitting actually in effect for one yt-dlp run. */
internal data class ClipSplitPlan(
    val clips: List<VideoClip>,
    val splitByChapter: Boolean,
)

/**
 * Clips (`--download-sections`) and chapter splitting (`--split-chapters`) both
 * run ffmpeg, which is disabled on a 16 KB page device, so those options are
 * dropped with a warning instead of failing the download.
 */
internal fun planClipAndSplit(
    videoClips: List<VideoClip>,
    splitByChapter: Boolean,
    pageSizeBytes: Long? = systemPageSizeBytes(),
    logWarn: (String) -> Unit = {},
): ClipSplitPlan {
    if (!is16KbPageSize(pageSizeBytes)) return ClipSplitPlan(videoClips, splitByChapter)
    if (videoClips.isNotEmpty()) {
        logWarn("ffmpeg: clips skipped on a 16 KB page-size device")
    }
    if (splitByChapter) {
        logWarn("ffmpeg: chapter split skipped on a 16 KB page-size device")
    }
    return ClipSplitPlan(emptyList(), false)
}
