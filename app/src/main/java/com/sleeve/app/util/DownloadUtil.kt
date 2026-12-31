package com.sleeve.app.util

import androidx.annotation.CheckResult
import com.sleeve.app.App.Companion.context
import com.sleeve.app.R
import com.sleeve.app.database.objects.CommandTemplate
import com.sleeve.app.download.CompletedNote
import com.sleeve.app.download.MatchCandidate
import com.sleeve.app.download.MatchResult
import com.sleeve.app.download.Task
import com.sleeve.app.download.engine.DirectMedia
import com.sleeve.app.download.engine.DownloadSettingsSnapshot
import com.sleeve.app.download.engine.GhostHttpTransferEngine
import com.sleeve.app.download.engine.GuardProxy
import com.sleeve.app.download.engine.Nm3u8TransferEngine
import com.sleeve.app.download.engine.TransferJob
import com.sleeve.app.download.engine.TransferLadder
import com.sleeve.app.download.engine.YtDlpExtractor
import com.sleeve.app.download.engine.formatSorter
import com.sleeve.app.download.engine.isSafeRemoteUrl as engineUrlIsSafe
import com.sleeve.app.download.engine.uniqueFileName as engineUniqueFileName
import com.sleeve.app.download.model.DownloadPreferencesFactory
import com.sleeve.app.ghostengine.GhostEngine
import com.sleeve.app.ui.page.settings.network.Cookie
import com.sleeve.app.util.FileUtil.getCookieFile
import com.sleeve.app.util.PreferenceUtil.COOKIE_HEADER
import com.yausername.youtubedl_android.YoutubeDL
import com.yausername.youtubedl_android.YoutubeDLRequest
import com.yausername.youtubedl_android.YoutubeDLResponse
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

object DownloadUtil {

    object CookieScheme {
        const val NAME = "name"
        const val VALUE = "value"
        const val SECURE = "is_secure"
        const val EXPIRY = "expires_utc"
        const val HOST = "host_key"
        const val PATH = "path"
    }

    internal val jsonFormat = Json { ignoreUnknownKeys = true }

    internal const val TAG = "DownloadUtil"

    const val BASENAME = "%(title).200B"

    const val EXTENSION = ".%(ext)s"

    /** Direct-lane format marker: never a real yt-dlp format id. */
    const val DIRECT_FORMAT_ID = "direct"

    private const val ID = "[%(id)s]"

    private const val CLIP_TIMESTAMP = "%(section_start)d-%(section_end)d"

    const val OUTPUT_TEMPLATE_DEFAULT = BASENAME + EXTENSION

    const val OUTPUT_TEMPLATE_ID = "$BASENAME $ID$EXTENSION"

    internal const val OUTPUT_TEMPLATE_CLIPS = "$BASENAME [$CLIP_TIMESTAMP]$EXTENSION"

    internal const val OUTPUT_TEMPLATE_CHAPTERS =
        "chapter:$BASENAME/%(section_number)d - %(section_title).200B$EXTENSION"

    internal const val OUTPUT_TEMPLATE_SPLIT = "$BASENAME/$OUTPUT_TEMPLATE_DEFAULT"

    internal const val PLAYLIST_TITLE_SUBDIRECTORY_PREFIX = "%(playlist)s/"


    @CheckResult
    fun getPlaylistOrVideoInfo(
        playlistURL: String,
        downloadPreferences: DownloadPreferences = DownloadPreferences.createFromPreferences(),
        silent: Boolean = false,
        processId: String? = null,
        playlistEnd: Int? = null,
        noPlaylist: Boolean = false,
    ): Result<YoutubeDLInfo> =
        YtDlpExtractor.getPlaylistOrVideoInfo(
            playlistURL = playlistURL,
            downloadPreferences = downloadPreferences,
            silent = silent,
            processId = processId,
            playlistEnd = playlistEnd,
            noPlaylist = noPlaylist,
        )

    internal fun buildMetadataQuery(
        track: GhostEngine.SpotifyTrack,
        provider: String = "",
    ): String = MetadataMatch.buildMetadataQuery(track, provider)

    internal fun buildAudibleQuery(track: GhostEngine.SpotifyTrack): String =
        MetadataMatch.buildAudibleQuery(track)

    internal fun shouldWidenSearch(bestScore: Double?): Boolean =
        MetadataMatch.shouldWidenSearch(bestScore)

    internal fun matchBestCandidates(
        isActive: () -> Boolean,
        musicSearch: () -> List<GhostEngine.RankedCandidate>,
        wideSearch: () -> List<GhostEngine.RankedCandidate>,
        limit: Int = 3,
    ): List<GhostEngine.RankedCandidate>? =
        MetadataMatch.matchBestCandidates(isActive, musicSearch, wideSearch, limit)

    /** A resolved catalogue track plus the cached candidates the review sheet needs. */
    data class MetadataResolution(val videoInfo: VideoInfo, val match: MatchResult)

    internal fun noSourceResolution(
        metadata: Task.TypeInfo.MetadataTrack,
        reason: String,
    ): MetadataResolution = MetadataMatch.noSourceResolution(metadata, reason)

    internal fun GhostEngine.RankedCandidate.toMatchCandidate(): MatchCandidate =
        MatchCandidate(
            index = index,
            id = id,
            url = url.ifBlank { "https://www.youtube.com/watch?v=$id" },
            title = title,
            score = score,
            reasons = reasons,
            uploader = uploader,
            channel = channel,
            duration = duration,
        )
    internal fun GhostEngine.AudiblePart.toMatchCandidate(): MatchCandidate =
        MatchCandidate(
            index = index,
            id = id,
            url = url,
            title = title,
            score = 0.0,
            uploader = channel,
            channel = channel,
            duration = durationSeconds,
        )
    /** One gate decision: the candidate to use and whether it must be held. */
    internal data class GateDecision(
        val pick: GhostEngine.RankedCandidate,
        val held: Boolean,
        val reason: String = "",
        /**
         * Verified part set of a split, in part order. Empty for a hold and for
         * a pass: a hold has no plan, and a pass needs only its one pick.
         */
        val parts: List<GhostEngine.AudiblePart> = emptyList(),
    )

    internal fun decideGatePick(
        gate: GhostEngine.AudibleGateResult,
        ranked: List<GhostEngine.RankedCandidate>,
    ): GateDecision = MetadataMatch.decideGatePick(gate, ranked)

    @CheckResult
    fun resolveMetadataTrack(
        metadata: Task.TypeInfo.MetadataTrack,
        taskKey: String,
        preferences: DownloadPreferences,
        isActive: () -> Boolean = { true },
        /** User-edited terms that replace the catalogue-built query. */
        queryOverride: String = "",
    ): Result<MetadataResolution> =
        MetadataMatch.resolveMetadataTrack(metadata, taskKey, preferences, isActive, queryOverride)

    @CheckResult
    fun streamPlaylistOrVideoInfo(
        playlistURL: String,
        downloadPreferences: DownloadPreferences,
        processId: String,
        onRows: (PlaylistResult) -> Unit,
        noPlaylist: Boolean = false,
    ): Result<YoutubeDLInfo> =
        YtDlpExtractor.streamPlaylistOrVideoInfo(playlistURL, downloadPreferences, processId, onRows, noPlaylist)

    @CheckResult
    fun fetchVideoInfoFromUrl(
        url: String,
        playlistIndex: Int? = null,
        taskKey: String? = null,
        preferences: DownloadPreferences = DownloadPreferences.createFromPreferences(),
        flatList: Boolean = false,
    ): Result<VideoInfo> =
        YtDlpExtractor.fetchVideoInfoFromUrl(
            url = url,
            playlistIndex = playlistIndex,
            taskKey = taskKey,
            preferences = preferences,
            flatList = flatList,
        )

    @Serializable
    data class DownloadPreferences(
        val extractAudio: Boolean,
        val createThumbnail: Boolean,
        val downloadPlaylist: Boolean,
        val subdirectoryExtractor: Boolean,
        val subdirectoryPlaylistTitle: Boolean,
        val commandDirectory: String,
        val downloadSubtitle: Boolean,
        val embedSubtitle: Boolean,
        val keepSubtitle: Boolean,
        val subtitleLanguage: String,
        val autoSubtitle: Boolean,
        val autoTranslatedSubtitles: Boolean,
        val convertSubtitle: Int,
        val concurrentFragments: Int,
        val sponsorBlock: Boolean,
        val sponsorBlockCategory: String,
        val cookies: Boolean,
        val aria2c: Boolean,
        val useCustomAudioPreset: Boolean,
        val audioFormat: Int,
        val audioQuality: Int,
        val convertAudio: Boolean,
        val formatSorting: Boolean,
        val sortingFields: String,
        val audioConvertFormat: Int,
        val videoFormat: Int,
        val formatIdString: String,
        val videoResolution: Int,
        val privateMode: Boolean,
        val rateLimit: Boolean,
        val maxDownloadRate: String,
        val privateDirectory: Boolean,
        val cropArtwork: Boolean,
        val sdcard: Boolean,
        val sdcardUri: String,
        val embedThumbnail: Boolean,
        val videoClips: List<VideoClip>,
        val splitByChapter: Boolean,
        val debug: Boolean,
        val proxy: Boolean,
        val proxyUrl: String,
        val newTitle: String,
        val userAgentString: String,
        val outputTemplate: String,
        val useDownloadArchive: Boolean,
        val embedMetadata: Boolean,
        val restrictFilenames: Boolean,
        val supportAv1HardwareDecoding: Boolean,
        val forceIpv4: Boolean,
        val mergeAudioStream: Boolean,
        val mergeToMkv: Boolean,
        val galleryDirect: Boolean = false,
        // Page the direct media URL was resolved from (gallery-dl/embed/sniff
        // items). Instagram CDN hosts 403 without it. Default keeps backups
        // written before this field decodable.
        val referer: String = "",
        // Chaptered audio becomes one .m4b beside the audio switch. Defaulted
        // so backups written before this field still decode.
        val exportM4b: Boolean = false,
        // Timed DVR cap in seconds for live streams via N_m3u8DL-RE (0 = off).
        // Defaulted so backups written before this field still decode.
        val liveRecordLimitSeconds: Int = 0,
        // Keep all audio tracks when N_m3u8DL-RE downloads a multi-track manifest.
        // Defaulted so backups written before this field still decode.
        val keepAllAudioTracks: Boolean = false,
        // Route known extractor hosts (YouTube, playlists, cookie runs)
        // through GuardProxy. Internal rollback flag, default on; not in
        // settings UI. Defaulted so older backups still decode.
        val guardKnownExtractorHosts: Boolean = true,
        // Preserves explicit MERGE_OUTPUT_MKV when toggling downloadSubtitle
        // recomputes mergeToMkv. Defaulted so older backups still decode.
        val mergeOutputMkv: Boolean = false,
    ) {
        companion object {
            // A getter, not a stored field: DownloadPreferencesFactory.EMPTY builds a
            // DownloadPreferences, so whichever class initialized first would leave
            // this field null if it were read during the other's static init.
            val EMPTY: DownloadPreferences
                get() = DownloadPreferencesFactory.EMPTY

            fun createFromPreferences(): DownloadPreferences =
                DownloadPreferencesFactory.createFromPreferences()
        }
    }

    /**
     * Strips ASCII control characters and surrounding whitespace so a WebView-captured or stored
     * User-Agent value cannot inject extra HTTP headers.
     */
    internal fun sanitizeUserAgentHeader(raw: String): String =
        raw.filter { ch -> ch.code > 0x1F && ch.code != 0x7F }.trim()

    internal fun YoutubeDLRequest.applyCookieUserAgentHeader(
        userAgentString: String
    ): YoutubeDLRequest = apply {
        val sanitized = sanitizeUserAgentHeader(userAgentString)
        if (sanitized.isNotEmpty() && !hasOption("--user-agent")) {
            addOption("--add-header", "User-Agent:$sanitized")
        }
    }

    internal fun enableCookies(
        request: YoutubeDLRequest,
        userAgentString: String,
    ): YoutubeDLRequest =
        request
            .addOption("--cookies", context.getCookieFile().absolutePath)
            .applyCookieUserAgentHeader(userAgentString)

    @CheckResult
    fun getCookieListFromDatabase(): Result<List<Cookie>> = CookieStore.listFromDatabase()

    fun List<Cookie>.toCookiesFileContent(): String =
        this.fold(StringBuilder(COOKIE_HEADER)) { acc, cookie ->
                acc.append(cookie.toNetscapeCookieString()).append("\n")
            }
            .toString()

    fun getCookiesContentFromDatabase(): Result<String> =
        getCookieListFromDatabase().mapCatching { it.toCookiesFileContent() }

    @CheckResult
    fun DownloadPreferences.toFormatSorter(): String = formatSorter(this)

    /** @return true when a lane registered this id and cancelled it. */
    fun cancelGhostTask(taskId: String): Boolean = GhostHttpTransferEngine.cancel(taskId)

    /** @return true when a running N_m3u8DL-RE process was terminated. */
    fun cancelNm3u8DlRe(taskId: String): Boolean = Nm3u8TransferEngine.cancel(taskId)

    /** @return true when a running Ghost transfer was paused with its checkpoint kept. */
    fun pauseGhostTask(taskId: String): Boolean = GhostHttpTransferEngine.pause(taskId)

    /** @return true when a running N_m3u8DL-RE process was paused with its files kept. */
    fun pauseNm3u8DlRe(taskId: String): Boolean = Nm3u8TransferEngine.pause(taskId)

    /** Remove a preserved Ghost checkpoint after another lane completed the download. */
    fun discardGhostCheckpoint(taskId: String): Boolean =
        GhostHttpTransferEngine.discardCheckpoint(taskId)

    /** Remove a paused N_m3u8DL-RE work directory when its task is deleted. */
    fun discardNm3u8WorkDir(taskId: String) = Nm3u8TransferEngine.discardWorkDir(taskId)

    /** Remote-URL guard shared by engine and N_m3u8DL-RE routes. */
    internal fun isSafeRemoteUrl(url: String): Boolean = engineUrlIsSafe(url)

    /**
     * First free "name.ext", "name (1).ext", … inside [dir]. Files under
     * Download/Sleeve survive re-installs, and a name owned by another app UID
     * cannot be replaced (EPERM), so never plan to overwrite one.
     */
    internal fun uniqueFileName(dir: String, name: String): String = engineUniqueFileName(dir, name)

    /** Extensions that mark a direct file as audio for directory routing. */

    /** Extensions that mark a bare direct media link (a CDN asset such as
     * instagram.fbcdn/…jpg or video.twimg/…mp4?tag=29). These must bypass
     * yt-dlp's generic extractor: generic makes the whole URL the video id,
     * so the default "[%(id)s]" output template produces 700-byte filenames
     * (Errno 36) and plain video files hit "Requested format is not
     * available". */
    // Routing table lives in DirectMediaRules (pure, unit-tested) — the
    // user's .heic Instagram share was missing from it and fell into the
    // generic extractor.
    val DIRECT_MEDIA_EXTS get() = DirectMediaRules.MEDIA_EXTS

    fun isDirectMediaUrl(url: String): Boolean = DirectMediaRules.isDirectMediaUrl(url)

    fun isDirectImageUrl(url: String): Boolean = DirectMediaRules.isDirectImageUrl(url)

    @CheckResult
    suspend fun downloadVideo(
        videoInfo: VideoInfo? = null,
        playlistUrl: String = "",
        playlistItem: Int = 0,
        taskId: String,
        downloadPreferences: DownloadPreferences,
        progressCallback: ((Float, Long, String) -> Unit)?,
        /**
         * yt-dlp process ids must never repeat: the vendor keeps a process map
         * keyed by id and a killed-but-unreaped entry makes every later execute
         * with that id fail with "Process ID already exists" until the app
         * process dies. Each attempt asks for a fresh id instead.
         */
        processIdFactory: () -> String = { taskId },
        /** Reports the id of the attempt about to run, so cancel targets it. */
        onProcessStarted: (String) -> Unit = {},
        /** False once the task was canceled; checked before every attempt. */
        isActive: () -> Boolean = { true },
        /** Catalogue fields for the .m4b export, when the task has them. */
        m4bTagOverrides: M4bTagOverrides? = null,
        /** A secondary remark the card should carry on success. */
        onNote: (CompletedNote) -> Unit = {},
        /** Duration of the first published local file, measured before any move. */
        onLocalDurationMs: (Long) -> Unit = {},
        /** 1-based playlist position even when [playlistItem] is 0 for ownUrl entries. */
        playlistTrackIndex: Int = playlistItem,
        /** Playlist title for ownUrl entries whose single-video fetch lacks `videoInfo.playlist`. */
        playlistTitle: String = "",
    ): Result<List<String>> {
        if (videoInfo == null)
            return Result.failure(Throwable(context.getString(R.string.fetch_info_error_msg)))

        val downloadPreferences =
            resolveDirectItemThumbnailPreferences(videoInfo, downloadPreferences)

        if (!isActive()) return Result.failure(CancellationException("task canceled"))

        val url =
            playlistUrl.ifEmpty {
                videoInfo.originalUrl
                    ?: videoInfo.webpageUrl
                    ?: return Result.failure(
                        Throwable(context.getString(R.string.fetch_info_error_msg))
                    )
            }

        // One settings snapshot for the whole task: no lane re-reads
        // preference statics mid-transfer, and every rung sees the same data.
        val job =
            TransferJob(
                videoInfo = videoInfo,
                settings = DownloadSettingsSnapshot.capture(downloadPreferences),
                url = url,
                taskId = taskId,
                playlistUrl = playlistUrl,
                playlistItem = playlistItem,
                progressCallback = progressCallback,
                processIdFactory = processIdFactory,
                onProcessStarted = onProcessStarted,
                isActive = isActive,
                m4bTagOverrides = m4bTagOverrides,
                onNote = onNote,
                onLocalDurationMs = onLocalDurationMs,
                playlistTrackIndex = playlistTrackIndex,
                playlistTitle = playlistTitle,
            )

        return TransferLadder.transfer(job)
    }

    /**
     * Minimal VideoInfo for a raw media URL (gallery-dl item, sniffed page
     * asset): one synthetic "direct" format so the Ghost handoff transfers the
     * bytes without yt-dlp extraction. The bounded HEAD probe behind the
     * default keeps the queue card's size real instead of a booked zero.
     */
    fun buildDirectVideoInfo(
        url: String,
        title: String,
        contentLength: Long? = null,
    ): VideoInfo? =
        DirectMedia.buildDirectVideoInfo(
            url = url,
            title = title,
            contentLength = contentLength,
            enforceSsrfDnsOnConnect = true,
        )

    /**
     * Production direct lane: same as [buildDirectVideoInfo] but keeps why a
     * URL was refused (SSRF block vs. unresolvable host) so the task error
     * says the right thing. Always enforces the connect-time SSRF DNS filter.
     */
    internal fun resolveDirectVideoInfo(
        url: String,
        title: String,
        contentLength: Long? = null,
    ): DirectMedia.DirectInfoResult =
        DirectMedia.resolveDirectVideoInfo(
            url = url,
            title = title,
            contentLength = contentLength,
            enforceSsrfDnsOnConnect = true,
        )

    /**
     * A gallery item is a file the resolver already named, so it needs no size probe before it
     * starts; the safety check still runs. Everything else asks the server.
     */
    internal fun directLengthProbe(preferences: DownloadPreferences): Long? =
        if (preferences.galleryDirect) 0L else null

    /**
     * Direct-image / gallery items ARE the final picture, so yt-dlp's
     * thumbnail postprocessor fails on them (`Error opening output files`).
     * Direct videos (`SleeveDirect` with a video URL) keep user thumbnail flags.
     */
    internal fun resolveDirectItemThumbnailPreferences(
        videoInfo: VideoInfo,
        preferences: DownloadPreferences,
    ): DownloadPreferences {
        val resolvedUrl = videoInfo.originalUrl ?: videoInfo.webpageUrl ?: ""
        val isDirectImage =
            preferences.galleryDirect ||
                (videoInfo.extractorKey == "SleeveDirect" && isDirectImageUrl(resolvedUrl))
        return if (isDirectImage) {
            preferences.copy(createThumbnail = false, embedThumbnail = false)
        } else {
            preferences
        }
    }


    internal fun sanitizeCustomCommandUrls(raw: String): List<String> =
        YtDlpExtractor.sanitizeCustomCommandUrls(raw)

    internal fun customCommandConfigFile(cacheDir: File, taskId: String): File =
        YtDlpExtractor.customCommandConfigFile(cacheDir, taskId)

    @CheckResult
    fun executeCustomCommandTask(
        urlString: String,
        taskId: String,
        template: CommandTemplate,
        preferences: DownloadPreferences,
        progressCallback: ((Float, Long, String) -> Unit),
    ): Result<YoutubeDLResponse> {
        val urlList = sanitizeCustomCommandUrls(urlString)
        if (urlList.isEmpty()) {
            return Result.failure(IllegalArgumentException("No valid http(s) URLs in custom command"))
        }

        val configFile = customCommandConfigFile(context.cacheDir, taskId)
        return try {
            runCatching {
                FileUtil.writeContentToFile(template.template, configFile)
                val request =
                    YtDlpExtractor.buildCustomCommandBaseRequest(
                            urlList,
                            preferences,
                            userProxyInTemplate =
                                YtDlpExtractor.templateSetsProxy(template.template),
                        )
                        .apply {
                            addOption(
                                "--config-locations",
                                configFile.absolutePath,
                            )
                            if (preferences.cookies) {
                                enableCookies(this, preferences.userAgentString)
                            }
                            // Custom commands come after the options map, so the
                            // 16 KB ffmpeg override (added in the base request)
                            // stays last and `--` still ends option parsing.
                            addCommands(listOf("--"))
                        }

                ytdlpEngineGate.use {
                    YoutubeDL.getInstance()
                        .execute(
                            request = request,
                            processId = taskId,
                            // Tool output can echo the --proxy URL; never
                            // surface the guard secret in progress lines.
                            callback = { progress, eta, line ->
                                progressCallback(progress, eta, GuardProxy.redact(line))
                            },
                        )
                }
            }
                // TaskWorker stores the stack trace and the reply in the task's
                // output log; both can carry the --proxy URL under -v.
                .let { GuardProxy.redactCommandResult(it) }
        } finally {
            configFile.delete()
        }
    }
}
