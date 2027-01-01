package com.sleeve.app.download.engine

import android.content.Context
import android.util.Log
import com.sleeve.app.App
import com.sleeve.app.App.Companion.audioDownloadDir
import com.sleeve.app.App.Companion.videoDownloadDir
import com.sleeve.app.download.isLowRamProfile
import com.sleeve.app.download.ramInfo
import com.sleeve.app.ghostengine.GhostEngine
import com.sleeve.app.util.DownloadUtil
import com.sleeve.app.util.Format
import com.sleeve.app.util.ProcessCompat
import com.sleeve.app.util.RedditResolver
import com.sleeve.app.util.sanitizeSegment
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CancellationException

/**
 * HLS/DASH handoff to the bundled N_m3u8DL-RE (Ghost-Downloader's binary,
 * GPL-3.0): multi-threaded segment download, AES-128 decryption, muxing.
 * Manifest URLs only; everything else fails open to yt-dlp.
 */
internal object Nm3u8TransferEngine : TransferEngine {

    internal const val MIN_FREE_DISK_BYTES = 500L * 1024L * 1024L
    private const val DISK_CHECK_INTERVAL_MS = 5_000L

    /** Idle time without stdout output before a non-live download is aborted. */
    internal const val STALL_WATCHDOG_MS = 25_000L

    /** Grace period the stall watchdog gives destroy() before destroying forcibly. */
    internal const val STALL_DESTROY_GRACE_MS = 3_000L

    /** Grace period cancel gives destroy() before destroying forcibly. */
    internal const val CANCEL_DESTROY_GRACE_MS = 3_000L

    private const val WATCHDOG_POLL_MS = 1_000L

    /** Live N_m3u8DL-RE processes by task id, so cancel can kill them. */
    private val processes = ConcurrentHashMap<String, Process>()

    /** Tasks paused by the user; their scratch directory stays on disk. */
    private val pausedTasks = ConcurrentHashMap.newKeySet<String>()

    /** @return true when a running N_m3u8DL-RE process was terminated. */
    fun cancel(taskId: String): Boolean {
        pausedTasks.remove(taskId)
        val killed = cancelProcess(taskId, processes.remove(taskId))
        if (killed) {
            Log.i(TRANSFER_TAG, "N_m3u8DL-RE cancelled task ${taskIdForLog(taskId)}")
        }
        return killed
    }

    /** Testable seam behind [cancel]: escalates destroy when [process] refuses to die. */
    internal fun cancelProcess(taskId: String, process: Process?): Boolean {
        if (process == null) return false
        destroyEscalating(process, CANCEL_DESTROY_GRACE_MS)
        return true
    }

    /**
     * Terminates [process]: first a cooperative destroy, then, when still alive
     * after [graceMs], a forced kill. A plain destroy is not enough on its own:
     * N_m3u8DL-RE ignores a soft kill while a segment fetch is wedged, and a
     * cancelled task that keeps downloading stays on the network and can later
     * reopen as Downloaded even though the user asked to stop it.
     */
    internal fun destroyEscalating(process: Process, graceMs: Long) {
        runCatching { process.destroy() }
        if (
            ProcessCompat.isAlive(process) &&
                !runCatching { ProcessCompat.waitFor(process, graceMs, TimeUnit.MILLISECONDS) }
                    .getOrDefault(false)
        ) {
            ProcessCompat.destroyForcibly(process)
        }
    }

    /**
     * Starts a daemon thread that terminates [process] when no stdout line has
     * been seen for [stallThresholdMs]: first a cooperative destroy, then a
     * forced kill after [stallGraceMs]. [onStall] runs once from the watchdog
     * thread after the kill; callers use it to log and raise a failover flag.
     * Live recordings never get a watchdog: they legitimately sit silent
     * between segments and their own disk-check loop owns the kill switch.
     */
    internal fun startStallWatchdog(
        process: Process,
        lastActivityMs: AtomicLong,
        stallThresholdMs: Long = STALL_WATCHDOG_MS,
        stallGraceMs: Long = STALL_DESTROY_GRACE_MS,
        onStall: () -> Unit,
    ): Thread {
        val thread =
            Thread {
                while (ProcessCompat.isAlive(process)) {
                    val idleMs = System.currentTimeMillis() - lastActivityMs.get()
                    if (idleMs >= stallThresholdMs) {
                        destroyEscalating(process, stallGraceMs)
                        onStall()
                        break
                    }
                    if (runCatching { Thread.sleep(WATCHDOG_POLL_MS) }.isFailure) break
                }
            }
        thread.isDaemon = true
        thread.name = "nm3u8-stall-watchdog"
        return thread
    }

    /**
     * Stop a running N_m3u8DL-RE process but keep its work directory for the
     * next run. Unlike [cancel], the scratch files are not deleted.
     */
    fun pause(taskId: String): Boolean {
        val process = processes.remove(taskId) ?: return false
        pausedTasks.add(taskId)
        process.destroy()
        return true
    }

    /** Delete a paused task's preserved work directory when the task is removed. */
    fun discardWorkDir(taskId: String) {
        pausedTasks.remove(taskId)
        runCatching {
            workDirForTask(App.context.cacheDir, taskId).deleteRecursively()
        }
    }

    /** RAM-aware thread budget for N_m3u8DL-RE segment workers. */
    internal fun nm3u8ThreadsForRam(totalRamBytes: Long, isLowRamDevice: Boolean): Int =
        if (isLowRamProfile(totalRamBytes, isLowRamDevice)) {
            4
        } else {
            8
        }

    private fun resolveThreadCount(appContext: Context): Int {
        val ram = appContext.ramInfo() ?: return 8
        return nm3u8ThreadsForRam(ram.totalBytes, ram.isLowRamDevice)
    }

    /** Stream selection flags: keep all audio tracks or let N_m3u8DL-RE auto-select. */
    internal fun selectNm3u8TrackArgs(keepAllAudioTracks: Boolean): List<String> =
        if (keepAllAudioTracks) {
            listOf("-sv", "best", "-sa", "all")
        } else {
            listOf("--auto-select")
        }

    /**
     * Picks the output container for N_m3u8DL-RE muxing: `.mkv` when requested or
     * when codecs (VP9/AV1/Opus) do not safely copy into `.mp4`; otherwise `.mp4`
     * so Android Gallery playback stays intact with stream-copy (`-c copy`).
     */
    internal fun chooseNm3u8Container(
        vcodec: String?,
        acodec: String?,
        mergeOutputMkv: Boolean,
    ): String {
        if (mergeOutputMkv) return "mkv"
        val lowerVideo = vcodec?.lowercase().orEmpty()
        val lowerAudio = acodec?.lowercase().orEmpty()
        val mkvVideo =
            lowerVideo.contains("vp9") ||
                lowerVideo.contains("vp09") ||
                lowerVideo.contains("av01") ||
                lowerVideo.contains("av1")
        val mkvAudio = lowerAudio.contains("opus")
        return if (mkvVideo || mkvAudio) "mkv" else "mp4"
    }

    /** Formats a positive DVR recording duration in seconds as `HH:mm:ss`. */
    internal fun formatLiveRecordLimit(seconds: Int): String? {
        if (seconds <= 0) return null
        val h = seconds / 3600
        val m = (seconds % 3600) / 60
        val s = seconds % 60
        return "%02d:%02d:%02d".format(Locale.US, h, m, s)
    }

    /** Builds timed live-recording (DVR) CLI flags when a limit is configured. */
    internal fun buildLiveDvrArgs(liveRecordLimitSeconds: Int): List<String> {
        val formatted = formatLiveRecordLimit(liveRecordLimitSeconds) ?: return emptyList()
        return listOf("--live-record-limit", formatted, "--live-real-time-merge")
    }

    /** Checks whether usable storage meets the minimum headroom floor. */
    internal fun hasSufficientDiskSpace(
        usableBytes: Long,
        minBytes: Long = MIN_FREE_DISK_BYTES,
    ): Boolean = usableBytes >= minBytes

    /**
     * Picks the destination filename when salvaging a partial live recording so an
     * unmuxed stream (such as `.ts`) keeps its real extension instead of being
     * mislabeled as [defaultContainer].
     */
    internal fun salvageTargetFileName(
        baseName: String,
        producedExtension: String,
        defaultContainer: String,
    ): String {
        val ext =
            producedExtension.trim().trimStart('.').lowercase().ifBlank {
                defaultContainer.trim().trimStart('.').lowercase().ifBlank { "mp4" }
            }
        return "$baseName.$ext"
    }

    /**
     * Removes orphaned `nm3re_*` scratch directories under [cacheDir] older than
     * [maxAgeMs], safely constrained inside [cacheDir].
     */
    internal fun sweepStaleWorkDirs(
        cacheDir: File,
        nowMs: Long = System.currentTimeMillis(),
        maxAgeMs: Long = 24L * 60 * 60 * 1000L,
    ): Int =
        runCatching {
            if (!cacheDir.isDirectory) return 0
            val base =
                cacheDir.canonicalPath.let {
                    if (it.endsWith(File.separator)) it else it + File.separator
                }
            val children = cacheDir.listFiles() ?: return 0
            var deleted = 0
            for (child in children) {
                if (!child.isDirectory) continue
                if (!child.name.startsWith("nm3re_")) continue
                val canonical = runCatching { child.canonicalPath }.getOrNull() ?: continue
                if (!canonical.startsWith(base)) continue
                if (nowMs - child.lastModified() < maxAgeMs) continue
                if (runCatching { child.deleteRecursively() }.getOrDefault(false)) {
                    deleted++
                }
            }
            deleted
        }.getOrDefault(0)

    private fun usableSpaceFor(dir: File): Long {
        if (!dir.exists()) {
            dir.mkdirs()
        }
        var cur: File? = dir
        while (cur != null && !cur.exists()) {
            cur = cur.parentFile
        }
        return cur?.usableSpace ?: 0L
    }

    /**
     * Derives an isolated scratch directory under [cacheDir] by SHA-256 hashing
     * [taskId], preventing path traversal when [taskId] contains URLs or "../".
     */
    internal fun workDirForTask(cacheDir: File, taskId: String): File {
        val hash =
            MessageDigest.getInstance("SHA-256")
                .digest(taskId.toByteArray(Charsets.UTF_8))
                .joinToString("") { "%02x".format(it) }
        val dir = File(cacheDir, "nm3re_$hash")
        val base =
            cacheDir.canonicalPath.let {
                if (it.endsWith(File.separator)) it else it + File.separator
            }
        require(dir.canonicalPath.startsWith(base)) {
            "N_m3u8DL-RE workDir escaped cacheDir"
        }
        return dir
    }

    /**
     * Copies [source] to [target] via a sibling .tmp file and verifies byte count
     * before replacing [target], so a failed copy never leaves a truncated output
     * or discards [source] prematurely.
     */
    internal fun copyAtomically(source: File, target: File): Boolean {
        val expectedBytes = source.length()
        if (!source.isFile || expectedBytes <= 0L) return false
        val parent = target.parentFile ?: return false
        if (!parent.exists() && !parent.mkdirs()) return false
        val tmp = File(parent, "${target.name}.tmp")
        return runCatching {
            tmp.delete()
            source.copyTo(tmp, overwrite = true)
            if (!tmp.isFile || tmp.length() != expectedBytes) {
                tmp.delete()
                return false
            }
            if (!replaceFileSafely(tmp, target)) {
                tmp.delete()
                return false
            }
            target.isFile && target.length() == expectedBytes
        }.getOrElse {
            tmp.delete()
            false
        }
    }

    /**
     * N_m3u8DL-RE puts every `--header` on every host it fetches (variant playlists, keys,
     * segments on a CDN), so Cookie/Authorization cannot be scoped to the manifest's host.
     * A task that holds them is left to yt-dlp.
     */
    internal fun holdsSessionCredentials(taskId: String, manifestUrl: String): Boolean =
        SessionHeaderVault.headersForTarget(taskId, manifestUrl).isNotEmpty()

    /**
     * Formats Referer, User-Agent, and any extra same-origin session headers
     * for N_m3u8DL-RE `--header` flags, stripping CR/LF characters and omitting
     * blank values.
     */
    internal fun buildHeaderArgs(
        referer: String,
        userAgent: String,
        extraHeaders: Map<String, String> = emptyMap(),
    ): List<String> =
        buildList {
            val cleanReferer = referer.replace("\r", "").replace("\n", "").trim()
            if (cleanReferer.isNotEmpty()) {
                add("--header")
                add("Referer: $cleanReferer")
            }
            val cleanUserAgent = userAgent.replace("\r", "").replace("\n", "").trim()
            if (cleanUserAgent.isNotEmpty()) {
                add("--header")
                add("User-Agent: $cleanUserAgent")
            }
            for ((rawKey, rawValue) in extraHeaders) {
                val cleanKey = rawKey.replace("\r", "").replace("\n", "").trim()
                val cleanValue = rawValue.replace("\r", "").replace("\n", "").trim()
                if (cleanKey.isNotEmpty() && cleanValue.isNotEmpty()) {
                    add("--header")
                    add("$cleanKey: $cleanValue")
                }
            }
        }

    /**
     * N_m3u8DL-RE can mux to MKV via ffmpeg and select all audio tracks from a
     * multi-track manifest, but a video-only strand must be declined unless
     * [keepAllAudioTracks] is active and audio streams exist on the source.
     */
    internal fun canHandOffManifestPick(
        pick: Format,
        formats: List<Format>,
        keepAllAudioTracks: Boolean,
    ): Boolean =
        !pick.isVideoOnly() || (keepAllAudioTracks && formats.any { it.containsAudio() })

    /**
     * Preference-level eligibility for N_m3u8DL-RE. Anything requiring yt-dlp
     * post-processing or network routing (proxy / Force IPv4) stays on yt-dlp.
     * The aria2c switch does not count: aria2c only takes plain files.
     */
    internal fun canUseNm3u8(preferences: DownloadUtil.DownloadPreferences): Boolean =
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
                rateLimit ||
                cookies ||
                sdcard ||
                useDownloadArchive ||
                proxy ||
                forceIpv4 ||
                videoClips.isNotEmpty() ||
                splitByChapter)
        }

    /**
     * N_m3u8DL-RE v0.6.0-beta refuses to start without an existing ffmpeg binary
     * (Program.cs throws `ffmpegNotFound` when the path is missing), and it also
     * runs ffmpeg for media info and the `-M` mux; `--skip-merge` skips only the
     * merge step. On a 16 KB page-size device the bundled libffmpeg.so dies in
     * the dynamic linker, so the lane stays off and the caller falls back to
     * yt-dlp.
     */
    internal fun canRunOnPageSize(pageSizeBytes: Long? = systemPageSizeBytes()): Boolean =
        !is16KbPageSize(pageSizeBytes)

    /** @return null when this download was NOT handled (caller falls back). */
    override suspend fun transfer(job: TransferJob): Result<List<String>>? {
        if (!job.settings.engineEnabled || !job.settings.nm3u8Enabled) return null
        if (!canRunOnPageSize()) {
            Log.w(
                TRANSFER_TAG,
                "N_m3u8DL-RE skipped: 16 KB page-size device, bundled ffmpeg cannot run",
            )
            return null
        }
        val bin =
            nativeBinary("libnm3u8dlre.so")
                ?.takeIf { canExecuteElf(it) }
                ?: return null.also {
                    Log.d(TRANSFER_TAG, "N_m3u8DL-RE skipped: binary missing or wrong arch")
                }

        val preferences = job.preferences
        val videoInfo = job.videoInfo
        val taskId = job.taskId
        // A resumed task starts fresh: any pause marker belongs to the last run.
        pausedTasks.remove(taskId)

        val (manifestUrl, manifestFormat) =
            with(preferences) {
                if (!canUseNm3u8(this)) {
                    Log.d(
                        TRANSFER_TAG,
                        "N_m3u8DL-RE skipped: yt-dlp post-processing or network routing requested",
                    )
                    return null
                }
                if (formatIdString.contains('+')) return null

                val allFormats =
                    videoInfo.requestedFormats.orEmpty() + videoInfo.formats.orEmpty()
                val manifestish =
                    allFormats
                        .filter { !it.url.isNullOrBlank() }
                        .filter { ManifestDetection.isManifestFormat(it) }
                val pick =
                    if (formatIdString.isNotEmpty())
                        manifestish.firstOrNull { it.formatId == formatIdString }
                    else
                        manifestish.maxByOrNull { it.tbr ?: it.fileSizeApprox ?: 0.0 }
                if (pick == null) return null
                if (!canHandOffManifestPick(pick, allFormats, keepAllAudioTracks)) {
                    Log.d(TRANSFER_TAG, "N_m3u8DL-RE skipped: silent video strand")
                    return null
                }
                (pick.url ?: return null) to pick
            }
        unsafeUrlRefusal(manifestUrl)?.let {
            Log.w(TRANSFER_TAG, "N_m3u8DL-RE refused: ${redactUrls(GuardProxy.redact(it.message.orEmpty()))}")
            return Result.failure(it)
        }
        if (holdsSessionCredentials(taskId, manifestUrl)) {
            Log.d(TRANSFER_TAG, "N_m3u8DL-RE skipped: session credentials stay off other hosts")
            return null
        }

        val rawBaseName =
            preferences.newTitle.ifEmpty { videoInfo.filename ?: videoInfo.title }
                .ifBlank { "download" }
                .let { sanitizeSegment(it) }
        val baseName =
            when {
                rawBaseName.endsWith(".m3u8", ignoreCase = true) ->
                    rawBaseName.dropLast(5).ifBlank { "download" }
                rawBaseName.endsWith(".mpd", ignoreCase = true) ->
                    rawBaseName.dropLast(4).ifBlank { "download" }
                else -> rawBaseName
            }
        val downloadDir =
            when {
                preferences.privateDirectory -> App.privateDownloadDir
                // The folder follows the stream that was actually picked, not
                // the download-type flag: an audio-only manifest is audio.
                outputIsAudio(preferences.extractAudio, listOf(manifestFormat)) ->
                    audioDownloadDir
                else -> videoDownloadDir
            }
        val container =
            chooseNm3u8Container(
                vcodec = manifestFormat.vcodec,
                acodec = manifestFormat.acodec,
                mergeOutputMkv = job.settings.mergeOutputMkv || preferences.mergeToMkv,
            )
        // The copy below overwrites, but Scoped Storage refuses a replace that
        // crosses app ownership (a file left by another install): copyTo then
        // throws EPERM and the lane falls back to yt-dlp for nothing. Land
        // beside the existing file instead, like every other lane does.
        val fileName =
            uniqueFileName(
                downloadDir,
                "$baseName.$container", // N_m3u8DL-RE muxes to container when ffmpeg is present
            )

        val downloadDirFile = File(downloadDir)
        if (
            !hasSufficientDiskSpace(usableSpaceFor(downloadDirFile)) ||
                !hasSufficientDiskSpace(usableSpaceFor(App.context.cacheDir))
        ) {
            Log.w(TRANSFER_TAG, "N_m3u8DL-RE aborted: insufficient free storage")
            return Result.failure(
                IOException("Not enough free storage (at least 500 MB required)")
            )
        }

        // N_m3u8DL-RE re-resolves the manifest and segment hosts itself;
        // through the guard proxy it can only reach checked addresses.
        val guardProxy =
            runCatching { GuardProxy.url(ipv4Only = false) }.getOrElse { return Result.failure(it) }
        var finalTarget = File(downloadDir, fileName)
        val workDir = workDirForTask(App.context.cacheDir, taskId).apply { mkdirs() }
        var process: Process? = null
        var nreStartedAtMs = System.currentTimeMillis()
        try {
            val threadCount = resolveThreadCount(App.context)
            val args =
                mutableListOf(
                    bin.absolutePath,
                    manifestUrl,
                    "--save-dir=${workDir.absolutePath}",
                    "--save-name=media",
                    "--tmp-dir=${File(workDir, "tmp").apply { mkdirs() }.absolutePath}",
                    "--thread-count=$threadCount",
                    "--download-retry-count=3",
                    "--http-request-timeout=30",
                    "--concurrent-download=true",
                    "--binary-merge=true",
                    "--del-after-done=true",
                    "--no-log=true",
                    "--no-ansi-color=true",
                    "--disable-update-check=true",
                    "--use-system-proxy=false",
                    "--custom-proxy=$guardProxy",
                )
            args.addAll(selectNm3u8TrackArgs(preferences.keepAllAudioTracks))
            args.addAll(buildLiveDvrArgs(preferences.liveRecordLimitSeconds))
            nativeBinary("libffmpeg.so")?.let {
                args.add("--ffmpeg-binary-path=${it.absolutePath}")
                args.add("-M")
                args.add("format=$container")
            }
            val pageReferer =
                listOfNotNull(videoInfo.webpageUrl, videoInfo.originalUrl)
                    .firstOrNull { it.isNotBlank() && it != manifestUrl }
            val referer =
                preferences.referer.ifBlank {
                    if (manifestUrl.contains("cdninstagram") || manifestUrl.contains("fbcdn")) {
                        "https://www.instagram.com/"
                    } else {
                        pageReferer.orEmpty()
                    }
                }
            val userAgent = preferences.userAgentString.ifBlank { RedditResolver.BROWSER_UA }
            args.addAll(buildHeaderArgs(referer = referer, userAgent = userAgent))

            Log.i(TRANSFER_TAG, "N_m3u8DL-RE took over ${taskIdForLog(taskId)} (${hostForLog(manifestUrl)})")
            process =
                runCatching {
                    ProcessBuilder(args)
                        .apply {
                            // N_m3u8DL-RE starts ffmpeg to mux, and that child inherits this path.
                            val ffmpegLibDir = ffmpegLibraryPath(App.context.noBackupFilesDir)
                            val existingLd = environment()["LD_LIBRARY_PATH"]
                            environment()["LD_LIBRARY_PATH"] =
                                if (existingLd.isNullOrBlank()) ffmpegLibDir
                                else "$ffmpegLibDir:$existingLd"
                            redirectErrorStream(true)
                        }
                        .start()
                }.getOrElse {
                    Log.w(TRANSFER_TAG, "N_m3u8DL-RE unavailable, falling back to yt-dlp: ${redactUrls(GuardProxy.redact(it.message.orEmpty()))}")
                    return null
                }
            // Registered so a task cancel can terminate the process; waitFor
            // below would otherwise block until the transfer finishes.
            processes[taskId] = process
            nreStartedAtMs = System.currentTimeMillis()
            GhostEngine.publishProgress(
                GhostEngine.EngineProgress(
                    taskId = taskId,
                    state = GhostEngine.TaskState.RUNNING,
                    downloadedBytes = 0L,
                    totalBytes = -1L,
                    speedBps = 0L,
                    engineName = ENGINE_NAME,
                )
            )

            val isLiveRecording =
                preferences.liveRecordLimitSeconds > 0 || videoInfo.liveStatus == "is_live"
            var lastDiskCheckMs = System.currentTimeMillis()
            var abortedLowDisk = false

            // Kills the process when it stops producing output. A wedged
            // segment fetch used to leave the progress card frozen forever
            // with no failover to yt-dlp.
            val lastActivityMs = AtomicLong(System.currentTimeMillis())
            var stallAborted = false
            val watchdog =
                if (isLiveRecording) {
                    null
                } else {
                    startStallWatchdog(
                        process = process,
                        lastActivityMs = lastActivityMs,
                        onStall = {
                            Log.w(
                                TRANSFER_TAG,
                                "N_m3u8DL-RE stalled: no output for ${STALL_WATCHDOG_MS / 1000}s, terminated",
                            )
                            stallAborted = true
                        },
                    ).also { it.start() }
                }

            process.inputStream.bufferedReader().useLines { lines ->
                for (rawLine in lines) {
                    lastActivityMs.set(System.currentTimeMillis())
                    // The tool may echo its arguments, --custom-proxy included.
                    val line = GuardProxy.redact(rawLine)
                    val percent = NM3U8_PERCENT_REGEX.find(line)
                    if (percent != null) {
                        val pct = percent.groupValues[1].toFloatOrNull() ?: 0f
                        GhostEngine.publishProgress(parseNm3u8LineProgress(taskId, line, pct))
                        job.progressCallback?.invoke(
                            pct,
                            0,
                            "N_m3u8DL-RE: ${line.takeLast(80)}",
                        )
                    }
                    if (isLiveRecording) {
                        val now = System.currentTimeMillis()
                        if (now - lastDiskCheckMs >= DISK_CHECK_INTERVAL_MS) {
                            lastDiskCheckMs = now
                            if (
                                !hasSufficientDiskSpace(usableSpaceFor(downloadDirFile)) ||
                                    !hasSufficientDiskSpace(usableSpaceFor(App.context.cacheDir))
                            ) {
                                abortedLowDisk = true
                                Log.w(
                                    TRANSFER_TAG,
                                    "N_m3u8DL-RE live recording stopping: free storage below 500 MB",
                                )
                                process.destroy()
                                break
                            }
                        }
                    }
                }
            }
            val code =
                if (abortedLowDisk) {
                    runCatching {
                        if (!ProcessCompat.waitFor(process, 3, TimeUnit.SECONDS)) {
                            ProcessCompat.destroyForcibly(process)
                        }
                        process.exitValue()
                    }.getOrDefault(-1)
                } else {
                    runCatching { process.waitFor() }.getOrDefault(-1)
                }
            watchdog?.join(1_000L)
            if (stallAborted && code != 0) {
                // A watchdog kill shows up here as a non-zero exit: hand the
                // task to yt-dlp instead of reporting it as a failed download.
                // A code of 0 means the process actually finished despite the
                // silent stretch, so the produced file stays authoritative.
                Log.w(
                    TRANSFER_TAG,
                    "N_m3u8DL-RE stalled for ${STALL_WATCHDOG_MS / 1000}s with no output, falling back to yt-dlp",
                )
                return null
            }
            if (pausedTasks.contains(taskId)) {
                Log.i(TRANSFER_TAG, "N_m3u8DL-RE paused; keeping temporary files for resume")
                return Result.failure(CancellationException("N_m3u8DL-RE paused"))
            }
            // Stream-copy done; the produced file is the largest under workDir.
            val produced =
                workDir
                    .walkTopDown()
                    .filter { it.isFile && !it.relativeTo(workDir).path.startsWith("tmp") }
                    .maxByOrNull { it.length() }

            if (abortedLowDisk) {
                val salvageTarget =
                    produced?.let {
                        val salvageName =
                            uniqueFileName(
                                downloadDir,
                                salvageTargetFileName(
                                    baseName = baseName,
                                    producedExtension = it.extension,
                                    defaultContainer = container,
                                ),
                            )
                        File(downloadDir, salvageName)
                    }
                if (
                    produced != null &&
                        produced.length() > 0L &&
                        salvageTarget != null &&
                        copyAtomically(produced, salvageTarget)
                ) {
                    finalTarget = salvageTarget
                    produced.delete()
                    Log.w(
                        TRANSFER_TAG,
                        "N_m3u8DL-RE live recording salvaged after low storage: ${salvageTarget.name}",
                    )
                    job.progressCallback?.invoke(
                        100f,
                        0,
                        "N_m3u8DL-RE: low storage, salvaged partial recording",
                    )
                } else {
                    Log.w(
                        TRANSFER_TAG,
                        "N_m3u8DL-RE live recording stopped on low storage with no salvageable file",
                    )
                    return Result.failure(
                        IOException("Recording stopped: not enough free storage (at least 500 MB required)")
                    )
                }
            } else {
                if (code != 0 || produced == null || produced.length() == 0L) {
                    Log.w(TRANSFER_TAG, "N_m3u8DL-RE failed (exit $code), falling back to yt-dlp")
                    return null
                }

                if (!copyAtomically(produced, finalTarget)) {
                    Log.w(TRANSFER_TAG, "N_m3u8DL-RE atomic copy failed, falling back to yt-dlp")
                    return null
                }
                produced.delete()
            }
        } finally {
            processes.remove(taskId)
            process?.let { proc ->
                if (ProcessCompat.isAlive(proc)) {
                    ProcessCompat.destroyForcibly(proc)
                }
            }
            if (!pausedTasks.contains(taskId)) {
                workDir.deleteRecursively()
            }
        }

        if (
            preferences.embedMetadata &&
                !com.sleeve.app.util.DirectMediaRules.isDirectImageUrl(finalTarget.name)
        ) {
            if (
                !embedMetadataWithFfmpeg(
                    filePath = finalTarget.absolutePath,
                    videoInfo = videoInfo,
                    preferences = preferences,
                )
            ) {
                job.onNote(com.sleeve.app.download.CompletedNote.METADATA_NOT_EMBEDDED)
            }
        }
        return onFinishDownloading(
            preferences = preferences,
            videoInfo = videoInfo,
            downloadPath = downloadDir,
            sdcardUri = preferences.sdcardUri,
            startedAtMs = nreStartedAtMs,
            produced = finalTarget,
            isActive = job.isActive,
            onNote = job.onNote,
            onLocalDurationMs = job.onLocalDurationMs,
        )
    }

    internal const val ENGINE_NAME = "N_m3u8DL-RE"

    /**
     * Progress percent on an N_m3u8DL-RE status line. Real N_m3u8DL-RE builds
     * print a bare ` 40.2% 249.9MB/621.2MB 1.31MB/s 00:04:39` with no brackets;
     * the old bracket-only pattern missed them, so the card showed a blank
     * wavy bar until the download suddenly finished. The bracketed legacy
     * shape still matches because the pattern only looks for the number.
     */
    internal val NM3U8_PERCENT_REGEX = Regex("""(\d{1,3}(?:\.\d+)?)\s*%""")

    private val NM3U8_BYTES_SPEED_REGEX =
        Regex(
            """([0-9.]+\s*[KMGTP]?i?B)\s*/\s*([0-9.]+\s*[KMGTP]?i?B)(?:\s+([0-9.]+\s*[KMGTP]?i?B)\s*/\s*s)?""",
            RegexOption.IGNORE_CASE,
        )

    /**
     * Parse one N_m3u8DL-RE stdout status line into an [GhostEngine.EngineProgress]
     * snapshot: percent from the caller, downloaded/total bytes and speed from
     * the line. The UI derives the remaining-time label from bytes plus speed,
     * so byte-level parity with the yt-dlp card is all a manifest download
     * needs for a matching progress readout.
     */
    internal fun parseNm3u8LineProgress(
        taskId: String,
        line: String,
        percent: Float,
    ): GhostEngine.EngineProgress {
        val match = NM3U8_BYTES_SPEED_REGEX.find(line)
        val downloaded = match?.groupValues?.getOrNull(1)?.let(::parseByteSize) ?: 0L
        val total = match?.groupValues?.getOrNull(2)?.let(::parseByteSize) ?: -1L
        val speedBps =
            match?.groupValues?.getOrNull(3)?.takeIf { it.isNotBlank() }?.let(::parseByteSize)
                ?: 0L
        val effectiveDownloaded =
            if (downloaded > 0L) downloaded
            else if (total > 0L && percent >= 0f) (total * (percent / 100.0)).toLong()
            else 0L
        return GhostEngine.EngineProgress(
            taskId = taskId,
            state = GhostEngine.TaskState.RUNNING,
            downloadedBytes = effectiveDownloaded,
            totalBytes = total,
            speedBps = speedBps,
            engineName = ENGINE_NAME,
        )
    }
}
