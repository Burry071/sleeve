package com.sleeve.app.download.engine

import android.util.Log
import androidx.annotation.CheckResult
import com.sleeve.app.App
import com.sleeve.app.R
import com.sleeve.app.download.model.DownloadPreferences
import com.sleeve.app.download.model.DownloadPreferencesFactory
import com.sleeve.app.util.DownloadUtil
import com.sleeve.app.util.PlaylistResult
import com.sleeve.app.util.PreferenceUtil.getBoolean
import com.sleeve.app.util.USER_AGENT
import com.sleeve.app.util.VideoInfo
import com.sleeve.app.util.YoutubeDLInfo
import com.sleeve.app.util.isYouTubeUrl
import com.sleeve.app.util.ytdlpEngineGate
import com.yausername.youtubedl_android.YoutubeDL
import com.yausername.youtubedl_android.YoutubeDLRequest
import com.yausername.youtubedl_android.YoutubeDLResponse
import java.io.File
import java.security.MessageDigest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/**
 * yt-dlp info extraction and custom-command request helpers extracted from [DownloadUtil].
 *
 * All request option builders reuse the canonical helpers in `YtDlpRequestOptions.kt` and
 * `TransferEngine.kt` so format sorting, proxies, Reddit user-agent handling, and cookie gating
 * have a single source of truth.
 */
internal object YtDlpExtractor {
    /** yt-dlp warns about an -o template with no extension, so every extractor call spells it out. */
    internal const val EXTRACTOR_OUTPUT_TEMPLATE = DownloadUtil.BASENAME + DownloadUtil.EXTENSION


    /**
     * Builds the single `youtube:...` value for `--extractor-args`.
     *
     * One argument per extractor: a second `youtube:...` option would have to be merged by yt-dlp,
     * and its precedence is not documented. Returns empty string when no overrides apply.
     */
    internal fun buildYoutubeExtractorArgs(
        clients: String?,
        autoSubtitle: Boolean,
        autoTranslatedSubtitles: Boolean,
    ): String {
        val parts =
            buildList {
                if (!clients.isNullOrBlank()) add("player_client=$clients")
                if (autoSubtitle && !autoTranslatedSubtitles) {
                    add("skip=translated_subs")
                }
            }
        return if (parts.isEmpty()) "" else "youtube:${parts.joinToString(separator = ";")}"
    }

    internal fun buildPlaylistOrVideoInfoRequest(
        playlistURL: String,
        preferences: DownloadPreferences,
        customUserAgentEnabled: Boolean = USER_AGENT.getBoolean(),
        applyCookies: YoutubeDLRequest.(String) -> YoutubeDLRequest = { enableCookies(it) },
        playlistEnd: Int? = null,
        streamRows: Boolean = false,
        noPlaylist: Boolean = false,
        quickJsPath: String? = null,
        pageSizeBytes: Long? = systemPageSizeBytes(),
    ): YoutubeDLRequest =
        YoutubeDLRequest(playlistURL)
            .maybeRedditUserAgent(playlistURL, customUserAgentEnabled)
            .applyQuickJsRuntime(quickJsPath)
            .disableFfmpegOn16Kb(pageSizeBytes)
            .apply {
                // Flat playlist browsing carries no formats, so it runs on
                // yt-dlp's own client selection like every other rung.
                // addOption("--compat-options", "no-youtube-unavailable-videos")
                addOption("--flat-playlist")
                // A watch?v=X&list=Y link is video X unless the user asked for the list.
                if (noPlaylist) addOption("--no-playlist")
                if (playlistEnd != null) {
                    addOption("--playlist-end", playlistEnd)
                }
                // -j prints one row per entry as yt-dlp lists them, so the
                // selection page can fill in while a long playlist loads.
                addOption(if (streamRows) "-j" else "--dump-single-json")
                addOption("-o", EXTRACTOR_OUTPUT_TEMPLATE)
                addOption("-R", "1")
                addOption("--socket-timeout", "5")
                preferences.run {
                    if (extractAudio) {
                        addOption("-x")
                    }
                    applyFormatSorter(this, formatSorter(this))
                    applyNetworkRouting(playlistURL, this)
                    if (cookies) {
                        applyCookies(userAgentString)
                    }
                    if (restrictFilenames) {
                        addOption("--restrict-filenames")
                    }
                }
            }

    @CheckResult
    fun getPlaylistOrVideoInfo(
        playlistURL: String,
        downloadPreferences: DownloadPreferences = DownloadPreferencesFactory.createFromPreferences(),
        silent: Boolean = false,
        processId: String? = null,
        playlistEnd: Int? = null,
        noPlaylist: Boolean = false,
    ): Result<YoutubeDLInfo> =
        YoutubeDL.runCatching {
            val request =
                buildPlaylistOrVideoInfoRequest(
                    playlistURL,
                    downloadPreferences,
                    playlistEnd = playlistEnd,
                    noPlaylist = noPlaylist,
                    quickJsPath = JsEngineProbe.qjsPath(App.context),
                )
            // The task id lets a canceled match kill its yt-dlp search through
            // destroyProcessById; playlist browsing keeps the URL key.
            // Receiver-style call: there is no getInstance() to grep for, so wrap it explicitly.
            ytdlpEngineGate.use { execute(request, processId ?: playlistURL) }.out.run {
                val playlistInfo = DownloadUtil.jsonFormat.decodeFromString<PlaylistResult>(this)
                if (playlistInfo.type != "playlist") {
                    DownloadUtil.jsonFormat.decodeFromString<VideoInfo>(this)
                } else playlistInfo
            }
        }
            .let { GuardProxy.redactResult(it) }

    /**
     * Lists [playlistURL] row by row. [onRows] gets a growing snapshot at most every
     * [ROW_EMIT_MS]. A list that fails partway fails with [ListingStoppedException], which
     * carries the rows it got so the picker can offer them with a retry.
     */
    @CheckResult
    fun streamPlaylistOrVideoInfo(
        playlistURL: String,
        downloadPreferences: DownloadPreferences,
        processId: String,
        onRows: (PlaylistResult) -> Unit,
        noPlaylist: Boolean = false,
    ): Result<YoutubeDLInfo> {
        val stream = PlaylistStream(playlistURL)
        var lastEmit = 0L
        val run =
            YoutubeDL.runCatching {
                val request =
                    buildPlaylistOrVideoInfoRequest(
                        playlistURL,
                        downloadPreferences,
                        streamRows = true,
                        noPlaylist = noPlaylist,
                        quickJsPath = JsEngineProbe.qjsPath(App.context),
                    )
                ytdlpEngineGate.use {
                    execute(request, processId) { _, _, line ->
                        if (stream.accept(line)) {
                            val now = System.currentTimeMillis()
                            if (stream.size == 1 || now - lastEmit >= ROW_EMIT_MS) {
                                lastEmit = now
                                onRows(stream.snapshot())
                            }
                        }
                    }
                }
            }
        listingResult(if (stream.size > 0) stream.snapshot() else null, run.exceptionOrNull())?.let {
            return it
        }
        return GuardProxy.redactResult(
            run.mapCatching { response ->
                stream.video
                    ?: DownloadUtil.jsonFormat.decodeFromString<VideoInfo>(response.out)
            }
        )
    }

    private const val ROW_EMIT_MS = 250L

    internal fun buildVideoInfoRequest(
        url: String,
        clients: String?,
        playlistIndex: Int?,
        preferences: DownloadPreferences,
        customUserAgentEnabled: Boolean = USER_AGENT.getBoolean(),
        applyCookies: YoutubeDLRequest.(String) -> YoutubeDLRequest = { enableCookies(it) },
        sessionCookie: String = "",
        flatList: Boolean = false,
        quickJsPath: String? = null,
        pageSizeBytes: Long? = systemPageSizeBytes(),
    ): YoutubeDLRequest =
        with(preferences) {
            val youtubeArgs =
                buildYoutubeExtractorArgs(
                    clients = clients,
                    autoSubtitle = autoSubtitle,
                    autoTranslatedSubtitles = autoTranslatedSubtitles,
                )
            YoutubeDLRequest(url)
                .maybeRedditUserAgent(url, customUserAgentEnabled)
                .applyQuickJsRuntime(quickJsPath)
                .disableFfmpegOn16Kb(pageSizeBytes)
                .apply {
                    addOption("-o", EXTRACTOR_OUTPUT_TEMPLATE)
                    if (youtubeArgs.isNotEmpty()) {
                        addOption("--extractor-args", youtubeArgs)
                    }
                    if (restrictFilenames) {
                        addOption("--restrict-filenames")
                    }
                    if (extractAudio) {
                        addOption("-x")
                    }
                    applyFormatSorter(this@with, formatSorter(this@with))
                    if (cookies) {
                        applyCookies(userAgentString)
                    }
                    addCaptureHeaders(
                        referer = referer,
                        userAgent = if (referer.isNotBlank() && !cookies) userAgentString else "",
                        cookie = sessionCookie,
                    )
                    applyNetworkRouting(url, this@with)
                    if (autoSubtitle) {
                        addOption("--write-auto-subs")
                    }
                    if (playlistIndex != null) {
                        addOption("--playlist-items", playlistIndex)
                        addOption("--dump-json")
                    } else {
                        addOption("--dump-single-json")
                    }
                    addOption("-R", "1")
                    // An item picked by index is read from its list. --no-playlist would turn a
                    // watch?v=X&list=Y link into video X for every index.
                    if (playlistIndex == null) addOption("--no-playlist")
                    // A pure list URL ignores --no-playlist. Listing it flat
                    // takes seconds; extracting every entry takes minutes.
                    if (flatList && playlistIndex == null) addOption("--flat-playlist")
                    addOption("--socket-timeout", "5")
                }
        }

    @CheckResult
    internal fun getVideoInfo(
        request: YoutubeDLRequest,
        taskKey: String? = null,
        rejectPlaylist: Boolean = false,
    ): Result<VideoInfo> =
        request
            .runCatching {
                val response: YoutubeDLResponse =
                    ytdlpEngineGate.use { YoutubeDL.getInstance().execute(request, taskKey, null) }
                decodeVideoInfo(response.out, rejectPlaylist)
            }
            // Debug (-v) stderr lands in the exception message and echoes the
            // --proxy URL; mask the guard secret before anything stores it.
            .let { GuardProxy.redactResult(it) }

    @CheckResult
    fun fetchVideoInfoFromUrl(
        url: String,
        playlistIndex: Int? = null,
        taskKey: String? = null,
        preferences: DownloadPreferences = DownloadPreferencesFactory.createFromPreferences(),
        flatList: Boolean = false,
    ): Result<VideoInfo> {
        // Extraction clients rotate on failure: YouTube's bot checks and
        // rate limits are client-specific, so a request yt-dlp's default
        // selection refuses often succeeds on the TV/embedded pair.
        // Cancellation always stops the ladder.
        val clientLadder: List<String?> =
            extractionLadder(url = url, recorded = null, hasRecordedWin = false)

        var lastFailure: Throwable? = null
        clientLadder.forEach { clients ->
            val request =
                runCatching {
                        buildVideoInfoRequest(
                            url = url,
                            clients = clients,
                            playlistIndex = playlistIndex,
                            preferences = preferences,
                            sessionCookie =
                                taskKey?.let { SessionHeaderVault.headersForTarget(it, url)["Cookie"] }.orEmpty(),
                            flatList = flatList,
                            quickJsPath = JsEngineProbe.qjsPath(App.context),
                        )
                    }
                    .getOrElse { return Result.failure(it) }
            val result = getVideoInfo(request, taskKey, rejectPlaylist = flatList)
            if (result.isSuccess) {
                // Only a rung that worked is worth replaying at download
                // time; a null win must be replayable too, so it is
                // recorded as a win rather than skipped.
                if (taskKey != null) ExtractionClients.record(taskKey, clients)
                return result
            }
            lastFailure = result.exceptionOrNull()
            if (lastFailure is YoutubeDL.CanceledException) return Result.failure(lastFailure!!)
            // Every rung would list the same playlist again.
            if (lastFailure is PlaylistUrlException) return Result.failure(lastFailure!!)
            // A guard-proxy block is terminal: every rung would hit the
            // same 403. An origin 403 is client-specific and keeps the
            // ladder moving, which is the whole point of the ladder.
            if (isGuardProxyBlock(lastFailure?.message)) {
                return Result.failure(GuardProxy.redactFailure(lastFailure!!))
            }
            Log.w(
                TRANSFER_TAG,
                "extraction failed${clients?.let { " (client $it)" } ?: ""}, " +
                    "ladder continues: ${redactUrls(GuardProxy.redact(lastFailure?.message.orEmpty()).take(160))}",
            )
        }
        // A YouTube read that failed on every client is blamed on yt-dlp unless the JavaScript
        // runtime it needs is itself broken.
        if (isYouTubeUrl(url)) {
            JsEngineProbe.forApp(App.context).brokenReason()?.let {
                return Result.failure(
                    JsRuntimeUnavailableException(it, lastFailure?.let { f -> GuardProxy.redactFailure(f) })
                )
            }
        }
        return Result.failure(
            lastFailure?.let { GuardProxy.redactFailure(it) }
                ?: IllegalStateException("extraction failed")
        )
    }

    /**
     * True only for a proxy-tunnel refusal (GuardProxy answered 403 to the
     * CONNECT), never for an origin `HTTP Error 403: Forbidden`, which the
     * client ladder exists to work around.
     */
    internal fun isGuardProxyBlock(message: String?): Boolean {
        if (message.isNullOrEmpty()) return false
        if ("HTTP Error 403" in message) return false
        return "Tunnel connection failed: 403" in message || "ProxyError" in message
    }

    internal fun sanitizeCustomCommandUrls(raw: String): List<String> =
        raw.split(Regex("\\s+"))
            .asSequence()
            .map { it.trim() }
            .filter { token ->
                if (token.isEmpty() || token.startsWith("-")) return@filter false
                if (token.any { it.code < 0x20 || it.code == 0x7F }) return@filter false
                val schemeEnd = token.indexOf("://")
                if (schemeEnd <= 0) return@filter false
                val scheme = token.substring(0, schemeEnd).lowercase()
                if (scheme != "http" && scheme != "https") return@filter false
                val afterScheme = token.substring(schemeEnd + 3)
                val authEnd =
                    afterScheme.indexOfAny(charArrayOf('/', '?', '#')).let {
                        if (it == -1) afterScheme.length else it
                    }
                afterScheme.substring(0, authEnd).isNotBlank()
            }
            .toList()

    internal fun customCommandConfigFile(cacheDir: File, taskId: String): File {
        val digest =
            MessageDigest.getInstance("SHA-256")
                .digest(taskId.toByteArray(Charsets.UTF_8))
                .joinToString("") { "%02x".format(it) }
        return File(cacheDir, "config_${digest.take(16)}.txt")
    }

    /**
     * True when a custom-command template sets its own proxy: an argument that
     * is `--proxy` or the unambiguous abbreviation `--prox`, bare or as
     * `--proxy=URL`. The template is tokenized the way yt-dlp reads a config
     * file (`shlex.split(..., comments=True)`), so a quoted `#` or a quoted
     * `--proxy` inside another option's value is not mistaken for a comment or
     * an option.
     */
    internal fun templateSetsProxy(template: String): Boolean =
        configTokens(template).any {
            val name = it.substringBefore('=')
            name == "--proxy" || name == "--prox"
        }

    /** POSIX shell word splitting with `#` comments, as yt-dlp applies to a config file. */
    internal fun configTokens(text: String): List<String> {
        val tokens = mutableListOf<String>()
        val current = StringBuilder()
        var inToken = false
        var i = 0
        fun flush() {
            if (inToken) tokens += current.toString()
            current.clear()
            inToken = false
        }
        while (i < text.length) {
            val c = text[i]
            when {
                c == '\'' -> {
                    inToken = true
                    val end = text.indexOf('\'', i + 1)
                    if (end < 0) return tokens + (current.toString() + text.substring(i + 1))
                    current.append(text, i + 1, end)
                    i = end
                }
                c == '"' -> {
                    inToken = true
                    i++
                    while (i < text.length && text[i] != '"') {
                        if (text[i] == '\\' && i + 1 < text.length && text[i + 1] in "\"\\") i++
                        current.append(text[i])
                        i++
                    }
                }
                c == '\\' -> {
                    inToken = true
                    if (i + 1 < text.length) {
                        i++
                        current.append(text[i])
                    }
                }
                c == '#' -> {
                    flush()
                    while (i < text.length && text[i] != '\n') i++
                }
                // shlex splits on these four only; NBSP, VT and FF are word characters.
                c == ' ' || c == '\t' || c == '\r' || c == '\n' -> flush()
                else -> {
                    inToken = true
                    current.append(c)
                }
            }
            i++
        }
        flush()
        return tokens
    }

    internal fun buildCustomCommandBaseRequest(
        urlList: List<String>,
        preferences: DownloadPreferences,
        applyArchive: YoutubeDLRequest.() -> YoutubeDLRequest = { useDownloadArchive() },
        userProxyInTemplate: Boolean = false,
        pageSizeBytes: Long? = systemPageSizeBytes(),
    ): YoutubeDLRequest =
        with(preferences) {
            YoutubeDLRequest(urlList).apply {
                // The template is attached later as --config-locations, and a
                // command-line option beats a config-file one, so a guard
                // --proxy added here would override the template's own.
                // [userProxyInTemplate] therefore keeps the guard out.
                // --proxy is run-global, so route on any URL that needs
                // the guard, not just the first: with the rollback flag
                // off, a known-host first URL must not leave a later
                // unknown URL unguarded.
                val routeUrl =
                    urlList.firstOrNull {
                        StreamClassifier.shouldRouteThroughGuard(
                            it,
                            guardKnownExtractorHosts = preferences.guardKnownExtractorHosts,
                        )
                    } ?: urlList.firstOrNull()
                routeUrl?.let { applyNetworkRouting(it, preferences, userProxyInTemplate) }
                commandDirectory.takeIf { it.isNotEmpty() }?.let { addOption("-P", it) }
                addOption("--newline")
                if (aria2c) {
                    enableAria2c()
                }
                if (useDownloadArchive) {
                    applyArchive()
                }
                if (restrictFilenames) {
                    addOption("--restrict-filenames")
                }
            }.disableFfmpegOn16Kb(pageSizeBytes)
        }
}

/** The URL is a playlist, not one item. The caller opens playlist selection. */
class PlaylistUrlException : Exception("playlist url")

/** The listing failed after [rows] came in. */
class ListingStoppedException(val rows: PlaylistResult, cause: Throwable) :
    Exception(cause.message, cause)

/**
 * How a streamed listing ends once rows came in: complete, or stopped partway. A cancel is the
 * user closing the sheet, not a failure. Null when no row arrived.
 */
internal fun listingResult(rows: PlaylistResult?, failure: Throwable?): Result<PlaylistResult>? =
    when {
        rows == null -> null
        failure == null || failure is YoutubeDL.CanceledException -> Result.success(rows)
        else -> Result.failure(ListingStoppedException(rows, GuardProxy.redactFailure(failure)))
    }

/**
 * Only the configure sheet asks to reject a playlist, so it can open the picker. Share, quick
 * download and the task worker decode it as one item, and yt-dlp downloads every entry, which
 * is how multi-item posts, galleries and multi-part videos work.
 */
internal fun decodeVideoInfo(out: String, rejectPlaylist: Boolean): VideoInfo {
    // Parsed once: the playlist check and the decode share the tree.
    val json = DownloadUtil.jsonFormat.parseToJsonElement(out)
    if (rejectPlaylist && json.isPlaylist()) throw PlaylistUrlException()
    return DownloadUtil.jsonFormat.decodeFromJsonElement<VideoInfo>(json)
}

private fun JsonElement.isPlaylist(): Boolean =
    (this as? JsonObject)?.get("_type")?.let { (it as? JsonPrimitive)?.content } == "playlist"

/** True when yt-dlp printed a playlist object instead of a single item. */
internal fun isPlaylistJson(out: String): Boolean =
    runCatching {
            Json.parseToJsonElement(out).jsonObject["_type"]?.jsonPrimitive?.content == "playlist"
        }
        .getOrDefault(false)
