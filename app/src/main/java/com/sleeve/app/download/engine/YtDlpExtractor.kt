package com.sleeve.app.download.engine

import android.util.Log
import androidx.annotation.CheckResult
import com.sleeve.app.App.Companion.context
import com.sleeve.app.R
import com.sleeve.app.download.model.DownloadPreferences
import com.sleeve.app.download.model.DownloadPreferencesFactory
import com.sleeve.app.util.DownloadUtil
import com.sleeve.app.util.PlaylistResult
import com.sleeve.app.util.PreferenceUtil.getBoolean
import com.sleeve.app.util.ToastUtil
import com.sleeve.app.util.USER_AGENT
import com.sleeve.app.util.VideoInfo
import com.sleeve.app.util.YoutubeDLInfo
import com.sleeve.app.util.ytdlpEngineGate
import com.yausername.youtubedl_android.YoutubeDL
import com.yausername.youtubedl_android.YoutubeDLRequest
import com.yausername.youtubedl_android.YoutubeDLResponse
import java.io.File
import java.security.MessageDigest

/**
 * yt-dlp info extraction and custom-command request helpers extracted from [DownloadUtil].
 *
 * All request option builders reuse the canonical helpers in `YtDlpRequestOptions.kt` and
 * `TransferEngine.kt` so format sorting, proxies, Reddit user-agent handling, and cookie gating
 * have a single source of truth.
 */
internal object YtDlpExtractor {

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
    ): YoutubeDLRequest =
        YoutubeDLRequest(playlistURL)
            .maybeRedditUserAgent(playlistURL, customUserAgentEnabled)
            .apply {
                // Flat playlist browsing carries no formats, so it runs on
                // yt-dlp's own client selection like every other rung.
                // addOption("--compat-options", "no-youtube-unavailable-videos")
                addOption("--flat-playlist")
                if (playlistEnd != null) {
                    addOption("--playlist-end", playlistEnd)
                }
                addOption("--dump-single-json")
                addOption("-o", DownloadUtil.BASENAME)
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
    ): Result<YoutubeDLInfo> =
        YoutubeDL.runCatching {
            if (!silent) {
                ToastUtil.makeToastSuspend(context.getString(R.string.fetching_playlist_info))
            }
            val request = buildPlaylistOrVideoInfoRequest(playlistURL, downloadPreferences, playlistEnd = playlistEnd)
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

    internal fun buildVideoInfoRequest(
        url: String,
        clients: String?,
        playlistIndex: Int?,
        preferences: DownloadPreferences,
        customUserAgentEnabled: Boolean = USER_AGENT.getBoolean(),
        applyCookies: YoutubeDLRequest.(String) -> YoutubeDLRequest = { enableCookies(it) },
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
                .apply {
                    addOption("-o", DownloadUtil.BASENAME)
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
                    addOption("--no-playlist")
                    addOption("--socket-timeout", "5")
                }
        }

    @CheckResult
    internal fun getVideoInfo(
        request: YoutubeDLRequest,
        taskKey: String? = null,
    ): Result<VideoInfo> =
        request
            .runCatching {
                val response: YoutubeDLResponse =
                    ytdlpEngineGate.use { YoutubeDL.getInstance().execute(request, taskKey, null) }
                DownloadUtil.jsonFormat.decodeFromString<VideoInfo>(response.out)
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
                        )
                    }
                    .getOrElse { return Result.failure(it) }
            val result = getVideoInfo(request, taskKey)
            if (result.isSuccess) {
                // Only a rung that worked is worth replaying at download
                // time; a null win must be replayable too, so it is
                // recorded as a win rather than skipped.
                if (taskKey != null) ExtractionClients.record(taskKey, clients)
                return result
            }
            lastFailure = result.exceptionOrNull()
            if (lastFailure is YoutubeDL.CanceledException) return Result.failure(lastFailure!!)
            // A guard-proxy block is terminal: every rung would hit the
            // same 403. An origin 403 is client-specific and keeps the
            // ladder moving, which is the whole point of the ladder.
            if (isGuardProxyBlock(lastFailure?.message)) {
                return Result.failure(GuardProxy.redactFailure(lastFailure!!))
            }
            Log.w(
                TRANSFER_TAG,
                "extraction failed${clients?.let { " (client $it)" } ?: ""}, " +
                    "ladder continues: ${GuardProxy.redact(lastFailure?.message.orEmpty()).take(160)}",
            )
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
            }
        }
}
