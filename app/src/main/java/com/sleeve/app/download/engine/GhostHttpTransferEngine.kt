package com.sleeve.app.download.engine

import android.annotation.SuppressLint
import android.content.Context
import android.os.Build
import android.util.Log
import androidx.annotation.RequiresApi
import com.sleeve.app.App
import com.sleeve.app.App.Companion.audioDownloadDir
import com.sleeve.app.App.Companion.context
import com.sleeve.app.App.Companion.videoDownloadDir
import com.sleeve.app.download.CompletedNote
import com.sleeve.app.download.isLowRamProfile
import com.sleeve.app.download.ramInfo
import com.sleeve.app.ghostengine.GhostEngine
import com.sleeve.app.ghostengine.GhostEngine.TaskState
import com.sleeve.app.util.DirectMediaRules
import com.sleeve.app.util.DownloadUtil
import com.sleeve.app.util.FileUtil.getSdcardTempDir
import com.sleeve.app.util.Format
import com.sleeve.app.util.RedditResolver
import com.sleeve.app.util.sanitizeSegment
import com.yausername.youtubedl_android.YoutubeDLException
import java.io.File
import java.nio.file.Files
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

    /** Tasks paused by the user; their checkpoint stays on disk for Resume. */
    private val pausedTasks = ConcurrentHashMap.newKeySet<String>()

    /** Bounded map of active and recently-errored Ghost task artifact targets. */
    private val taskArtifactsLock = Any()
    private val taskArtifacts = LinkedHashMap<String, TaskArtifactTarget>()

    internal fun recordTaskArtifact(taskId: String, downloadDir: String, fileName: String) {
        synchronized(taskArtifactsLock) {
            taskArtifacts.remove(taskId)
            taskArtifacts[taskId] = TaskArtifactTarget(downloadDir, fileName)
            while (taskArtifacts.size > MAX_TRACKED_TASK_ARTIFACTS) {
                val oldestKey = taskArtifacts.keys.firstOrNull() ?: break
                taskArtifacts.remove(oldestKey)
            }
        }
    }

    private fun removeTaskArtifact(taskId: String): TaskArtifactTarget? =
        synchronized(taskArtifactsLock) { taskArtifacts.remove(taskId) }

    /**
     * Cancel an active Ghost engine task if running and always purge any tracked
     * checkpoint artifacts for [taskId] so explicit Cancel never leaves a stale
     * resume journal behind.
     *
     * @return true when an engine task was cancelled or tracked artifacts were removed.
     */
    fun cancel(taskId: String): Boolean {
        pausedTasks.remove(taskId)
        val cancelledEngine = ghostTasks.remove(taskId)?.also { GhostEngine.cancel(it) } != null
        val artifact = removeTaskArtifact(taskId)
        val clearedArtifacts =
            if (artifact != null) {
                clearGhostArtifactsForFile(File(artifact.downloadDir), artifact.fileName) > 0
            } else {
                false
            }
        return cancelledEngine || clearedArtifacts
    }

    /**
     * Stop an active Ghost transfer while keeping its `.parts-*` directory and
     * resume journal on disk. Unlike [cancel], nothing is deleted.
     *
     * @return true when an engine task was running and asked to pause.
     */
    fun pause(taskId: String): Boolean {
        val engineTaskId = ghostTasks.remove(taskId) ?: return false
        pausedTasks.add(taskId)
        GhostEngine.pause(engineTaskId)
        return true
    }

    /**
     * Remove a preserved checkpoint for [taskId] after another engine completed
     * the same download (a successful yt-dlp failover). The tracked artifact is
     * kept for paused or failed tasks so Cancel and Delete can still wipe it.
     */
    fun discardCheckpoint(taskId: String): Boolean {
        val artifact = removeTaskArtifact(taskId) ?: return false
        return clearGhostArtifactsForFile(File(artifact.downloadDir), artifact.fileName) > 0
    }

    /**
     * True when a non-completed Ghost transfer outcome represents an unexpected
     * error that should keep its on-disk checkpoint journal for Resume rather
     * than wiping it (cancelled transfers and yt-dlp failovers always wipe).
     */
    internal fun shouldPreserveCheckpointOnOutcome(
        outcome: GhostEngine.EngineProgress?,
        failoverReason: String?,
    ): Boolean =
        outcome != null && outcome.state == TaskState.ERROR && failoverReason == null

    /**
     * Matches only Ghost engine checkpoint/staging artifacts and never completed
     * media files or unrelated directories.
     */
    internal fun isGhostOrphanArtifact(file: File): Boolean {
        val name = file.name
        if (file.isDirectory) {
            return GHOST_PARTS_DIR_REGEX.matches(name)
        }
        if (file.isFile) {
            return name.endsWith(".sleeve.meta.json") ||
                name.endsWith(".sleeve.meta.json.tmp") ||
                name.endsWith(".tmp")
        }
        return false
    }

    /**
     * Removes orphaned Ghost checkpoint/staging artifacts under [dir] older than
     * [maxAgeMs], strictly guarded against symlinks and canonical-path escapes.
     *
     * For `.parts-*` directories, age is computed from the newest `lastModified()`
     * across the directory and its non-symlink nested entries so recently resumed
     * downloads are never swept.
     *
     * @return count of top-level orphan artifacts deleted.
     */
    internal fun sweepStaleGhostArtifacts(
        dir: File,
        nowMs: Long = System.currentTimeMillis(),
        maxAgeMs: Long = GHOST_ORPHAN_MAX_AGE_MS,
    ): Int =
        runCatching {
            if (!dir.isDirectory || maxAgeMs < 0L) return 0
            val base = canonicalDirPrefix(dir) ?: return 0
            val children = dir.listFiles() ?: return 0
            var deleted = 0
            for (child in children) {
                if (isSymbolicLinkSafe(child)) continue
                val canonical = runCatching { child.canonicalPath }.getOrNull() ?: continue
                if (!canonical.startsWith(base)) continue
                if (!isGhostOrphanArtifact(child)) continue

                val newestModified =
                    if (child.isDirectory) {
                        newestModifiedInSubtree(child, base)
                    } else {
                        child.lastModified()
                    }
                if (newestModified <= 0L || nowMs - newestModified < maxAgeMs) continue

                val removed =
                    if (child.isDirectory) {
                        deleteSafeRecursively(child, base)
                    } else {
                        runCatching { child.delete() }.getOrDefault(false)
                    }
                if (removed) {
                    deleted++
                }
            }
            deleted
        }.getOrDefault(0)

    /**
     * Deletes only Ghost checkpoint/staging artifacts belonging to [fileName]
     * inside [downloadDir], rejecting symlinks, path escapes, and unsafe names.
     *
     * @return count of top-level artifacts deleted.
     */
    internal fun clearGhostArtifactsForFile(downloadDir: File, fileName: String): Int =
        runCatching {
            if (!downloadDir.isDirectory) return 0
            if (fileName.isBlank() ||
                fileName.contains('/') ||
                fileName.contains('\\') ||
                fileName.contains("..")
            ) {
                return 0
            }
            val base = canonicalDirPrefix(downloadDir) ?: return 0
            val children = downloadDir.listFiles() ?: return 0
            val metaName = "$fileName.sleeve.meta.json"
            val metaTmpName = "$fileName.sleeve.meta.json.tmp"
            val tmpName = "$fileName.tmp"
            val partsPrefix = "$fileName.parts-"
            var deleted = 0
            for (child in children) {
                val name = child.name
                val matches =
                    if (child.isDirectory) {
                        name.startsWith(partsPrefix) && GHOST_PARTS_DIR_REGEX.matches(name)
                    } else {
                        name == metaName || name == metaTmpName || name == tmpName
                    }
                if (!matches) continue
                if (isSymbolicLinkSafe(child)) continue
                val canonical = runCatching { child.canonicalPath }.getOrNull() ?: continue
                if (!canonical.startsWith(base)) continue

                val removed =
                    if (child.isDirectory) {
                        deleteSafeRecursively(child, base)
                    } else {
                        runCatching { child.delete() }.getOrDefault(false)
                    }
                if (removed) {
                    deleted++
                }
            }
            deleted
        }.getOrDefault(0)

    private fun canonicalDirPrefix(dir: File): String? =
        runCatching {
            dir.canonicalFile.path.let {
                if (it.endsWith(File.separator)) it else it + File.separator
            }
        }.getOrNull()

    private object Api26SymlinkHelper {
        @RequiresApi(Build.VERSION_CODES.O)
        fun isSymbolicLink(file: File): Boolean = Files.isSymbolicLink(file.toPath())
    }

    @SuppressLint("NewApi")
    private fun isSymbolicLinkSafe(file: File): Boolean {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O || Build.VERSION.SDK_INT == 0) {
            val nioSymlink = runCatching { Api26SymlinkHelper.isSymbolicLink(file) }.getOrNull()
            if (nioSymlink == true) return true
        }
        return runCatching {
            val abs = file.absoluteFile
            val parentCanonical = abs.parentFile?.canonicalFile ?: return true
            val expected = File(parentCanonical, abs.name).path
            abs.canonicalPath != expected
        }.getOrDefault(true)
    }

    private fun newestModifiedInSubtree(root: File, base: String): Long {
        var newest = root.lastModified()
        val stack = ArrayDeque<File>()
        stack.addLast(root)
        while (stack.isNotEmpty()) {
            val current = stack.removeLast()
            val entries = current.listFiles() ?: continue
            for (entry in entries) {
                if (isSymbolicLinkSafe(entry)) continue
                val canonical = runCatching { entry.canonicalPath }.getOrNull() ?: continue
                if (!canonical.startsWith(base)) continue
                val mtime = entry.lastModified()
                if (mtime > newest) newest = mtime
                if (entry.isDirectory) {
                    stack.addLast(entry)
                }
            }
        }
        return newest
    }

    private fun deleteSafeRecursively(entry: File, base: String, depth: Int = 0): Boolean {
        if (depth > MAX_SWEEP_RECURSION_DEPTH) return false
        if (isSymbolicLinkSafe(entry)) return false
        val canonical = runCatching { entry.canonicalPath }.getOrNull() ?: return false
        if (!canonical.startsWith(base)) return false
        if (entry.isDirectory) {
            val children = entry.listFiles() ?: return false
            var allChildrenDeleted = true
            for (child in children) {
                if (!deleteSafeRecursively(child, base, depth + 1)) {
                    allChildrenDeleted = false
                }
            }
            if (!allChildrenDeleted) return false
        }
        return runCatching { entry.delete() }.getOrDefault(false)
    }

    private fun deleteSafeRegularFileInDir(dir: File, name: String): Boolean =
        runCatching {
            if (!dir.isDirectory) return false
            if (name.isBlank() || name.contains('/') || name.contains('\\') || name.contains("..")) {
                return false
            }
            val base = canonicalDirPrefix(dir) ?: return false
            val target = File(dir, name)
            if (!target.exists() || target.isDirectory) return false
            if (isSymbolicLinkSafe(target)) return false
            val canonical = runCatching { target.canonicalPath }.getOrNull() ?: return false
            if (!canonical.startsWith(base)) return false
            target.delete()
        }.getOrDefault(false)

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
                (cropArtwork && embedThumbnail) ||
                embedThumbnail ||
                downloadSubtitle ||
                embedSubtitle ||
                keepSubtitle ||
                autoSubtitle ||
                autoTranslatedSubtitles ||
                convertSubtitle != 0 ||
                hasEngineUnsupportedNaming(this) ||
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
        // A resumed task starts fresh: any pause marker belongs to the last run.
        pausedTasks.remove(taskId)

        if (!(job.settings.engineEnabled && job.settings.ghostEnabled) && !preferences.galleryDirect) {
            Log.d(TRANSFER_TAG, "Ghost handoff skipped: engine disabled")
            return null
        }
        if (preferences.galleryDirect) {
            Log.d(TRANSFER_TAG, "Ghost handoff: gallery direct item")
        }
        Log.d(TRANSFER_TAG, "Ghost handoff check: ${taskIdForLog(taskId)} formatIdString=${preferences.formatIdString}")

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
                val candidate = selectGhostCandidate(formatIdString, formats)
                if (candidate == null) {
                    Log.d(TRANSFER_TAG, "Ghost handoff skipped: no matching single format")
                    return null
                }
                if (
                    !singleFormatHandOffAllowed(
                        candidate,
                        preferences.mergeToMkv,
                        preferMp4 = job.settings.preferMp4,
                    )
                ) {
                    // The engine writes one stream and cannot mux: a silent video
                    // would land without audio, and an .mkv or Prefer-MP4 remux is unreachable.
                    Log.d(TRANSFER_TAG, "Ghost handoff skipped: silent video or container remux")
                    return null
                }
                // A single selected format is the exact file yt-dlp would save —
                // unknown codecs (generic extractor reports acodec=null) are fine.

                unsafeUrlRefusal(candidate.url!!)?.let {
                    Log.w(TRANSFER_TAG, "Ghost refused: ${redactUrls(it.message)}")
                    return Result.failure(it)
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
            buildMap {
                put("User-Agent", userAgent)
                if (!referer.isNullOrBlank()) {
                    put("Referer", referer)
                }
                putAll(SessionHeaderVault.headersForTarget(taskId, mediaUrl))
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
                    "Ghost engine unavailable, falling back to yt-dlp: ${redactUrls(it.message)}",
                )
                return null
            }
        ghostTasks[taskId] = engineTaskId
        recordTaskArtifact(taskId, downloadDir, fileName)
        Log.i(TRANSFER_TAG, "Ghost engine took over ${taskIdForLog(taskId)} -> $engineTaskId")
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
                val paused = pausedTasks.remove(taskId)
                // After a pause the engine keeps its checkpoint; cancel is a
                // no-op there. Only a real cancel wipes the artifacts.
                GhostEngine.cancel(engineTaskId)
                if (!paused) {
                    removeTaskArtifact(taskId)
                    val downloadDirFile = File(downloadDir)
                    clearGhostArtifactsForFile(downloadDirFile, fileName)
                    deleteSafeRegularFileInDir(downloadDirFile, fileName)
                }
                GhostEngine.clearProgress(taskId)
                throw ce
            } finally {
                ghostTasks.remove(taskId)
                GhostEngine.clearProgress(engineTaskId)
            }

        if (outcome?.state == TaskState.COMPLETED) {
            removeTaskArtifact(taskId)
            // The engine reporting COMPLETED is not proof of a file: verify the
            // exact output exists and is non-empty before history/UI claim it.
            val produced = File(downloadDir, fileName)
            if (!produced.isFile || produced.length() == 0L) {
                Log.w(TRANSFER_TAG, "Ghost reported COMPLETED without output")
                return Result.failure(
                    YoutubeDLException("Ghost engine: no output file produced")
                )
            }
            if (preferences.embedMetadata && !DirectMediaRules.isDirectImageUrl(produced.name)) {
                if (
                    !embedMetadataWithFfmpeg(
                        filePath = produced.absolutePath,
                        videoInfo = videoInfo,
                        preferences = preferences,
                    )
                ) {
                    job.onNote(CompletedNote.METADATA_NOT_EMBEDDED)
                }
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

        Log.w(TRANSFER_TAG, "Ghost engine failed for ${taskIdForLog(taskId)}: ${redactUrls(outcome?.error)}")
        val failure = planGhostFailure(outcome)
        val downloadDirFile = File(downloadDir)
        if (failure.keepCheckpoint) {
            // Keep `$fileName.sleeve.meta.json` and `$fileName.parts-*` intact so
            // Resume picks up where the transfer dropped, while removing any
            // partial output or `.tmp` staging file so retries resolve to the
            // same file name. Keep `taskArtifacts[taskId]` recorded so explicit
            // Cancel/Delete can still wipe the preserved journal.
            deleteSafeRegularFileInDir(downloadDirFile, fileName)
            deleteSafeRegularFileInDir(downloadDirFile, "$fileName.tmp")
        } else {
            removeTaskArtifact(taskId)
            clearGhostArtifactsForFile(downloadDirFile, fileName)
            deleteSafeRegularFileInDir(downloadDirFile, fileName)
        }
        return Result.failure(failure.error)
    }

    internal data class GhostFailurePlan(val keepCheckpoint: Boolean, val error: Exception)

    /**
     * What a failed Ghost outcome means for the ladder and the resume journal.
     * An SSRF block and a DNS miss in the pin are terminal: neither is a
     * failover, so the ladder never hands the URL on. A DNS miss is retryable
     * and keeps its checkpoint even when a failover reason was also recorded.
     */
    internal fun planGhostFailure(outcome: GhostEngine.EngineProgress?): GhostFailurePlan {
        // The engine quotes the URL it failed on; the message is stored with the task.
        val reason =
            redactUrls(outcome?.error?.ifBlank { outcome.state.name.lowercase() } ?: "unknown")
        if (outcome?.ssrfBlocked == true) {
            return GhostFailurePlan(
                keepCheckpoint = false,
                error = GhostSsrfBlockedException("Blocked unsafe direct URL ($reason)"),
            )
        }
        if (outcome?.dnsUnresolved == true) {
            return GhostFailurePlan(
                keepCheckpoint = shouldPreserveCheckpointOnOutcome(outcome, failoverReason = null),
                error = GhostUnresolvedHostException("Unable to resolve host ($reason)"),
            )
        }
        val failover = classifyFailoverReason(outcome)
        return GhostFailurePlan(
            keepCheckpoint = shouldPreserveCheckpointOnOutcome(outcome, failover),
            error =
                if (failover != null) GhostFailoverException(failover, "Ghost engine: $reason")
                else YoutubeDLException("Ghost engine: $reason"),
        )
    }

    private fun resolveSubworkerCount(appContext: Context): Int {
        val ram = appContext.ramInfo() ?: return 8
        return subworkersForRam(ram.totalBytes, ram.isLowRamDevice)
    }
}

internal const val GHOST_ORPHAN_MAX_AGE_MS: Long = 7L * 24L * 60L * 60L * 1000L
private val GHOST_PARTS_DIR_REGEX = Regex("^.+\\.parts-[0-9a-fA-F]{4,}$")
private const val MAX_TRACKED_TASK_ARTIFACTS = 64
private const val MAX_SWEEP_RECURSION_DEPTH = 32

internal data class TaskArtifactTarget(val downloadDir: String, val fileName: String)

/**
 * Ghost refused the transfer because a connect or redirect target resolved to
 * loopback/private/link-local/metadata space. Terminal: the download ladder
 * must not retry it through yt-dlp, whose own DNS lookup is not pinned.
 */
internal class GhostSsrfBlockedException(message: String) : IllegalArgumentException(message)

/**
 * Ghost could not resolve the host it pins its socket to. A plain network
 * error (shown as "Unable to resolve host", retryable), but terminal for the
 * ladder: yt-dlp does its own unpinned DNS, so it must not get a second try.
 */
internal class GhostUnresolvedHostException(message: String) : java.net.UnknownHostException(message)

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

/**
 * The terminal error for a media URL the guard refuses, or null when it is
 * safe. Ghost and N_m3u8DL-RE return it instead of "not handled", so the
 * ladder stops rather than passing the same URL down to yt-dlp.
 */
internal fun unsafeUrlRefusal(url: String): Exception? =
    when (evaluateRemoteUrl(url)) {
        RemoteUrlVerdict.SAFE -> null
        RemoteUrlVerdict.UNSAFE -> GhostSsrfBlockedException("Blocked unsafe direct URL")
        RemoteUrlVerdict.UNRESOLVED ->
            GhostUnresolvedHostException("Unable to resolve host \"${hostOfUrl(url)}\"")
    }

internal fun subworkersForRam(totalRamBytes: Long, isLowRamDevice: Boolean): Int =
    if (isLowRamProfile(totalRamBytes, isLowRamDevice)) {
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
