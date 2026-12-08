package com.sleeve.app.download.engine

import android.os.Build
import android.util.Log
import com.sleeve.app.App
import com.sleeve.app.App.Companion.audioDownloadDir
import com.sleeve.app.App.Companion.context
import com.sleeve.app.App.Companion.videoDownloadDir
import com.sleeve.app.R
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
import com.sleeve.app.util.M4bPlan
import com.sleeve.app.util.isNumberInRange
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

    override suspend fun transfer(job: TransferJob): Result<List<String>>? {
        val videoInfo = job.videoInfo
        val settings = job.settings
        val url = job.url
        val downloadPreferences = job.preferences

        with(downloadPreferences) {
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
            val telemetryCallback: ((Float, Long, String) -> Unit)? = { progress, etaInSeconds, line ->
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
            while (attemptIndex < ladder.size) {
                val clients = ladder[attemptIndex]
                if (!job.isActive()) return Result.failure(CancellationException("task canceled"))
                lastDestination = null
                val processId = job.processIdFactory()
                job.onProcessStarted(processId)
                val request =
                    YoutubeDLRequest(url)
                        .maybeRedditUserAgent(url, settings.customUserAgentEnabled)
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
                        if (galleryDirect) {
                            // Engine declined this direct item and we fell back to
                            // yt-dlp: without the page referer the generic
                            // extractor gets 403 from instagram CDN hosts.
                            val directReferer =
                                referer.ifBlank {
                                    if (
                                        url.contains("cdninstagram") || url.contains("fbcdn")
                                    ) {
                                        "https://www.instagram.com/"
                                    } else {
                                        ""
                                    }
                                }
                            if (directReferer.isNotBlank()) {
                                addOption("--add-headers", "Referer:$directReferer")
                            }
                        }
                        if (restrictFilenames) {
                            addOption("--restrict-filenames")
                        }
                        if (proxy) {
                            enableProxy(proxyUrl)
                        }
                        if (forceIpv4) {
                            addOption("-4")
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

                        if (job.playlistItem != 0 && downloadPlaylist) {
                            addOption("--playlist-items", job.playlistItem)
                            if (subdirectoryPlaylistTitle && !videoInfo.playlist.isNullOrEmpty()) {
                                outputBuilder.append(PLAYLIST_TITLE_SUBDIRECTORY_PREFIX)
                            }
                            //                    addOption("--compat-options",
                            // "no-youtube-unavailable-videos")
                        } else {
                            addOption("--no-playlist")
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
                            )
                        } else {
                            if (privateDirectory) pathBuilder.append(App.privateDownloadDir)
                            else pathBuilder.append(videoDownloadDir)
                            addOptionsForVideoDownloads(settings)
                        }
                        if (sponsorBlock) {
                            addOption("--sponsorblock-remove", sponsorBlockCategory)
                        }

                        if (createThumbnail) {
                            addOption("--write-thumbnail")
                            addOption("--convert-thumbnails", "png")
                        }
                        if (subdirectoryExtractor) {
                            pathBuilder.append("/${videoInfo.extractorKey}")
                        }

                        if (sdcard) {
                            addOption("-P", context.getSdcardTempDir(videoInfo.id).absolutePath)
                        } else {
                            addOption("-P", pathBuilder.toString())
                        }

                        videoClips.forEach {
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

                        if (splitByChapter) {
                            addOption("-o", OUTPUT_TEMPLATE_CHAPTERS)
                            addOption("--split-chapters")
                        }

                        // Generic/direct links make yt-dlp use the whole URL as
                        // the video id, so a template containing [%(id)s] (the
                        // default) produces 700-char filenames and Errno 36 on
                        // CDN shares. Trim the final name (extension preserved)
                        // at the source; 80 chars keeps even fullwidth names
                        // inside ext4's 255-byte component limit.
                        addOption("--trim-filenames", "80")

                        val output =
                            if (splitByChapter) {
                                OUTPUT_TEMPLATE_SPLIT
                            } else if (videoClips.isEmpty()) {
                                outputTemplate
                            } else {
                                OUTPUT_TEMPLATE_CLIPS
                            }

                        addOption("-o", outputBuilder.append(output).toString())

                        addCommands(
                            listOf(
                                "--print-to-file",
                                "after_move:filepath",
                                pathReport.absolutePath,
                            )
                        )

                        for (s in request.buildCommand()) Log.d(TRANSFER_TAG, s)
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
                    return Result.failure(attemptFailure)
                }
                // aria2c can exit 22 after writing every byte. Rerun the same
                // rung with yt-dlp's own downloader: it finds the whole part,
                // confirms the length with the server and renames it, instead
                // of this rung failing and the next one downloading again.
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
                            "$failureMessage; rotating extraction clients",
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
                    attemptFailure.printStackTrace()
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
                        "$failureMessage",
                )
                return Result.failure(attemptFailure)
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
