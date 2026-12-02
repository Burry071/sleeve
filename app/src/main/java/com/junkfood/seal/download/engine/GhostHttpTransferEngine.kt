package com.junkfood.seal.download.engine

import android.app.ActivityManager
import android.content.Context
import android.util.Log
import com.junkfood.seal.App
import com.junkfood.seal.App.Companion.audioDownloadDir
import com.junkfood.seal.App.Companion.context
import com.junkfood.seal.App.Companion.videoDownloadDir
import com.junkfood.seal.ghostengine.GhostEngine
import com.junkfood.seal.ghostengine.GhostEngine.TaskState
import com.junkfood.seal.util.DownloadUtil
import com.junkfood.seal.util.FileUtil.getSdcardTempDir
import com.junkfood.seal.util.Format
import com.junkfood.seal.util.RedditResolver
import com.junkfood.seal.util.sanitizeSegment
import com.yausername.youtubedl_android.YoutubeDLException
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Ghost engine handoff (Ghost Downloader ADR-0007 pattern): yt-dlp extracts,
 * the embedded engine transfers the bytes. Eligible only when the selected
 * format is a single progressive HTTP stream and nothing requires yt-dlp's
 * post-processing; anything else fails open to the stock path.
 */
internal object GhostHttpTransferEngine : TransferEngine {

    /** processId -> embedded-engine task id, for cancellation routing. */
    private val ghostTasks = ConcurrentHashMap<String, String>()

    /** @return true when an engine task was registered for this id and cancelled. */
    fun cancel(taskId: String): Boolean =
        ghostTasks.remove(taskId)?.also { GhostEngine.cancel(it) } != null

    /**
     * Preference-level eligibility for Ghost HTTP transfer. Anything requiring
     * yt-dlp post-processing or network routing (proxy / Force IPv4) stays on
     * yt-dlp so user routing preferences are never bypassed.
     */
    internal fun canUseGhost(preferences: DownloadUtil.DownloadPreferences): Boolean =
        with(preferences) {
            !(downloadPlaylist ||
                extractAudio ||
                convertAudio ||
                sponsorBlock ||
                createThumbnail ||
                cropArtwork ||
                embedThumbnail ||
                downloadSubtitle ||
                embedSubtitle ||
                keepSubtitle ||
                autoSubtitle ||
                autoTranslatedSubtitles ||
                convertSubtitle != 0 ||
                aria2c ||
                rateLimit ||
                cookies ||
                useDownloadArchive ||
                proxy ||
                forceIpv4 ||
                videoClips.isNotEmpty() ||
                splitByChapter)
        }

    /**
     * True when [format] represents a segmented HLS/DASH manifest (by synthetic
     * extractor key, manifest extension, or URL hint) that Ghost must decline
     * so N_m3u8DL-RE or yt-dlp handles segment assembly instead of downloading
     * the raw playlist text.
     */
    internal fun isManifestCandidate(format: Format, extractorKey: String? = null): Boolean {
        if (extractorKey.equals("SleeveManifest", ignoreCase = true)) return true
        if (format.ext?.lowercase() in setOf("m3u8", "mpd")) return true
        val lower = format.url.orEmpty().lowercase()
        return listOf("m3u8", "mpd", "manifest", "hls", "dash").any { it in lower }
    }

    /** @return null when this download was NOT handled (caller falls back). */
    override suspend fun transfer(job: TransferJob): Result<List<String>>? {
        val preferences = job.preferences
        val videoInfo = job.videoInfo
        val taskId = job.taskId

        if (!job.settings.engineEnabled && !preferences.galleryDirect) {
            Log.d(TRANSFER_TAG, "Ghost handoff skipped: engine disabled")
            return null
        }
        if (preferences.galleryDirect) {
            Log.d(TRANSFER_TAG, "Ghost handoff: gallery direct item")
        }
        Log.d(TRANSFER_TAG, "Ghost handoff check: taskId=$taskId formatIdString=${preferences.formatIdString}")

        val eligibleFormat =
            with(preferences) {
                if (!canUseGhost(this)) {
                    Log.d(
                        TRANSFER_TAG,
                        "Ghost handoff skipped: yt-dlp post-processing or network routing requested",
                    )
                    return null
                }
                if (formatIdString.contains('+')) {
                    Log.d(TRANSFER_TAG, "Ghost handoff skipped: merged video+audio formats")
                    return null
                }

                val formats =
                    (videoInfo.requestedFormats.orEmpty() + videoInfo.formats.orEmpty())
                        .filter { !it.url.isNullOrBlank() }
                        .distinctBy { it.formatId to it.url }
                Log.d(
                    TRANSFER_TAG,
                    "Ghost handoff formats: ids=${formats.map { it.formatId }} requestedIds=${videoInfo.requestedFormats?.map { it.formatId }}",
                )
                val candidate =
                    if (formatIdString.isNotEmpty())
                        formats.firstOrNull { it.formatId == formatIdString }
                            ?: formats.firstOrNull {
                                it.formatId != null && formatIdString.startsWith(it.formatId!!)
                            }
                    else formats.singleOrNull()
                if (candidate == null) {
                    Log.d(TRANSFER_TAG, "Ghost handoff skipped: no matching single format")
                    return null
                }
                if (!singleFormatHandOffAllowed(candidate, job.settings.mergeOutputMkv)) {
                    // The engine writes one stream and cannot mux: a silent video
                    // would land without audio, and an .mkv remux is unreachable.
                    Log.d(TRANSFER_TAG, "Ghost handoff skipped: silent video or mkv remux")
                    return null
                }
                // A single selected format is the exact file yt-dlp would save —
                // unknown codecs (generic extractor reports acodec=null) are fine.

                val url = candidate.url!!
                if (!isSafeRemoteUrl(url)) {
                    Log.d(TRANSFER_TAG, "Ghost handoff skipped: unsafe url")
                    return null
                }
                if (isManifestCandidate(candidate, videoInfo.extractorKey)) {
                    Log.d(TRANSFER_TAG, "Ghost handoff skipped: segmented manifest url")
                    return null
                }
                candidate
            }

        val ext = eligibleFormat.ext?.takeIf { it.isNotBlank() } ?: "bin"
        val baseName =
            preferences.newTitle.ifEmpty { videoInfo.filename ?: videoInfo.title }
                .ifBlank { "download" }
                .let { sanitizeSegment(it) }
        val downloadDir =
            ghostOutputDir(
                sdcardStagingDir =
                    if (preferences.sdcard) context.getSdcardTempDir(videoInfo.id) else null,
                privateDirectory = preferences.privateDirectory,
                privateDir = App.privateDownloadDir,
                audioDir = audioDownloadDir,
                videoDir = videoDownloadDir,
                isAudioOnly = eligibleFormat.isAudioOnly(),
            )
        // The engine writes atomically with a rename, which fails with EPERM
        // when the destination already exists and belongs to another install
        // (shared Download/Sleeve keeps files across app re-installs). Pick a
        // free name instead of overwriting, the same way yt-dlp lands a new
        // file beside an existing one.
        // videoInfo.filename already carries the container (direct links name
        // the file after the URL), so appending ext again wrote "clip.mp4.mp4".
        val fileName =
            uniqueFileName(
                downloadDir,
                if (baseName.endsWith(".$ext", ignoreCase = true)) baseName
                else "$baseName.$ext",
            )

        // Gallery/embed items carry a per-item Referer from the resolver;
        // prefer it, and reconstruct from what is available here otherwise:
        // the extraction page (yt-dlp formats), falling back to the canonical
        // instagram referer for instagram CDN hosts, which reject signed
        // media without it. Direct items keep the media url as their page,
        // which is not a referer — skip those.
        val mediaUrl = eligibleFormat.url!!
        val pageReferer =
            listOfNotNull(videoInfo.webpageUrl, videoInfo.originalUrl)
                .firstOrNull { it.isNotBlank() && it != mediaUrl }
        val referer =
            preferences.referer.ifBlank {
                if (mediaUrl.contains("cdninstagram") || mediaUrl.contains("fbcdn")) {
                    "https://www.instagram.com/"
                } else {
                    pageReferer
                }
            }
        // An empty UA is not "no header": the engine would send `User-Agent:`
        // and CDNs that gate on it (w3schools) answer 403 for a transfer that
        // yt-dlp completes. Present as the browser the device claims to be.
        val userAgent = preferences.userAgentString.ifBlank { RedditResolver.BROWSER_UA }
        val engineHeaders =
            if (referer.isNullOrBlank()) {
                mapOf("User-Agent" to userAgent)
            } else {
                mapOf(
                    "User-Agent" to userAgent,
                    "Referer" to referer,
                )
            }
        val subworkerCount = resolveSubworkerCount(context)
        val enqueued =
            GhostEngine.download(
                url = mediaUrl,
                headers = engineHeaders,
                outputDir = downloadDir,
                fileName = fileName,
                subworkerCount = subworkerCount,
            )
        val engineTaskId =
            enqueued.getOrElse {
                Log.w(
                    TRANSFER_TAG,
                    "Ghost engine unavailable, falling back to yt-dlp: ${it.message}",
                )
                return null
            }
        ghostTasks[taskId] = engineTaskId
        Log.i(TRANSFER_TAG, "Ghost engine took over $taskId -> $engineTaskId ($fileName)")
        val engineStartedAtMs = System.currentTimeMillis()
        val defaultEngineName = if (subworkerCount > 1) "Ghost ${subworkerCount}x" else "Ghost"

        val outcome =
            try {
                withContext(Dispatchers.IO) {
                    coroutineScope {
                        // Collect THIS engine task's isolated flow (never the legacy
                        // shared slot) and mirror live per-segment telemetry into the
                        // app taskId slot for active download cards.
                        val bridge =
                            launch {
                                GhostEngine.progressFlowFor(engineTaskId).collect { p ->
                                    if (p == null || p.taskId != engineTaskId) return@collect
                                    if (p.state != TaskState.RUNNING && p.state != TaskState.WAITING) {
                                        return@collect
                                    }
                                    GhostEngine.publishProgress(
                                        p.copy(
                                            taskId = taskId,
                                            engineName = p.engineName.ifBlank { defaultEngineName },
                                            failoverReason = "",
                                        )
                                    )
                                    if (p.totalBytes > 0) {
                                        job.progressCallback?.invoke(
                                            p.downloadedBytes * 100f / p.totalBytes,
                                            0,
                                            "Ghost: %.1f / %.1f MB • %.1f MB/s".format(
                                                p.downloadedBytes / 1_048_576.0,
                                                p.totalBytes / 1_048_576.0,
                                                p.speedBps / 1_048_576.0,
                                            ),
                                        )
                                    } else if (p.state == TaskState.RUNNING) {
                                        job.progressCallback?.invoke(-1f, 0, "Ghost: downloading…")
                                    }
                                }
                            }
                        try {
                            GhostEngine.watch(engineTaskId)
                        } finally {
                            bridge.cancel()
                        }
                    }
                }
            } catch (ce: CancellationException) {
                GhostEngine.cancel(engineTaskId)
                GhostEngine.clearProgress(taskId)
                throw ce
            } finally {
                ghostTasks.remove(taskId)
                GhostEngine.clearProgress(engineTaskId)
            }

        if (outcome?.state == TaskState.COMPLETED) {
            // The engine reporting COMPLETED is not proof of a file: verify the
            // exact output exists and is non-empty before history/UI claim it.
            val produced = File(downloadDir, fileName)
            if (!produced.isFile || produced.length() == 0L) {
                Log.w(TRANSFER_TAG, "Ghost reported COMPLETED without output: ${produced.absolutePath}")
                return Result.failure(
                    YoutubeDLException("Ghost engine: no output file produced")
                )
            }
            if (preferences.embedMetadata) {
                embedMetadataWithFfmpeg(
                    filePath = produced.absolutePath,
                    videoInfo = videoInfo,
                    preferences = preferences,
                )
            }
            return onFinishDownloading(
                preferences = preferences,
                videoInfo = videoInfo,
                downloadPath = downloadDir,
                sdcardUri = preferences.sdcardUri,
                startedAtMs = engineStartedAtMs,
                produced = produced,
                isActive = job.isActive,
                onNote = job.onNote,
                onLocalDurationMs = job.onLocalDurationMs,
            )
        }

        val reason =
            outcome?.error?.ifBlank { outcome.state.name.lowercase() } ?: "unknown"
        val failover = classifyFailoverReason(outcome)
        Log.w(TRANSFER_TAG, "Ghost engine failed for $taskId: $reason")
        // A failed transfer leaves either a single-stream partial, the
        // staging file, or the segment directory; none is media, and a
        // later retry would scan them as output. Drop them now.
        File(downloadDir).listFiles()?.forEach { file ->
            if (file.name == fileName || file.name.startsWith("$fileName.")) {
                file.deleteRecursively()
            }
        }
        if (failover != null) {
            return Result.failure(GhostFailoverException(failover, "Ghost engine: $reason"))
        }
        return Result.failure(YoutubeDLException("Ghost engine: $reason"))
    }

    private fun resolveSubworkerCount(appContext: Context): Int {
        val am = appContext.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
            ?: return 8
        val memInfo = ActivityManager.MemoryInfo()
        am.getMemoryInfo(memInfo)
        return subworkersForRam(memInfo.totalMem, am.isLowRamDevice)
    }
}

private const val GHOST_LOW_RAM_THRESHOLD_BYTES = 4L * 1024 * 1024 * 1024

/**
 * Typed failure returned when Ghost hits an upstream refusal (403/429/503) or
 * sustained throttling so the ladder fails over cleanly to yt-dlp and exposes
 * the failover reason in live telemetry.
 */
internal class GhostFailoverException(
    val failoverReason: String,
    message: String,
) : Exception(message)

/**
 * Classify whether a non-completed Ghost outcome represents a clean auto-failover
 * trigger (HTTP 403/429/503, sustained throttling, or ignored Range header).
 * Returns a concise display reason or null when the error is not a known trigger.
 */
internal fun classifyFailoverReason(outcome: GhostEngine.EngineProgress?): String? {
    if (outcome == null || outcome.state == TaskState.COMPLETED || outcome.state == TaskState.CANCELLED) {
        return null
    }
    outcome.failoverReason.trim().takeIf { it.isNotEmpty() }?.let { return it }
    val err = outcome.error
    return when {
        err.contains("HTTP 403", ignoreCase = true) -> "HTTP 403"
        err.contains("HTTP 429", ignoreCase = true) -> "HTTP 429"
        err.contains("HTTP 503", ignoreCase = true) -> "HTTP 503"
        err.contains("throttled", ignoreCase = true) -> "throttled"
        err.contains("server ignored Range", ignoreCase = true) -> "Range ignored"
        else -> null
    }
}

internal fun subworkersForRam(totalRamBytes: Long, isLowRamDevice: Boolean): Int =
    if (isLowRamDevice || (totalRamBytes > 0L && totalRamBytes <= GHOST_LOW_RAM_THRESHOLD_BYTES)) {
        4
    } else {
        8
    }

/**
 * Where the engine writes. With "Save to SD card" on, yt-dlp and N_m3u8DL-RE
 * stage in the app-owned temp folder under that card and the finish line moves
 * the file from there; writing to the local folder left the move with nothing
 * to copy, so a complete transfer was reported as failed and downloaded again.
 */
internal fun ghostOutputDir(
    sdcardStagingDir: File?,
    privateDirectory: Boolean,
    privateDir: String,
    audioDir: String,
    videoDir: String,
    isAudioOnly: Boolean,
): String =
    when {
        sdcardStagingDir != null -> sdcardStagingDir.absolutePath
        privateDirectory -> privateDir
        isAudioOnly -> audioDir
        else -> videoDir
    }
