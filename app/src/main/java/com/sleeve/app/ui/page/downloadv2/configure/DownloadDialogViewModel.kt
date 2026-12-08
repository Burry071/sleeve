package com.sleeve.app.ui.page.downloadv2.configure

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.sleeve.app.database.objects.CommandTemplate
import com.sleeve.app.download.DownloaderV2
import com.sleeve.app.download.Task
import com.sleeve.app.download.TaskFactory
import com.sleeve.app.download.engine.hostForLog
import com.sleeve.app.App
import com.sleeve.app.R
import com.sleeve.app.download.engine.redactUrls
import com.sleeve.app.ghostengine.GhostEngine
import com.sleeve.app.ghostengine.GhostEngine.GalleryItem
import com.sleeve.app.ghostengine.GhostEngine.SpotifyTrack
import com.sleeve.app.util.CONVERT_MP3
import com.sleeve.app.util.CUSTOM_COMMAND
import com.sleeve.app.util.DownloadType
import com.sleeve.app.util.DownloadUtil
import com.sleeve.app.util.FORMAT_SELECTION
import com.sleeve.app.util.FileUtil
import com.sleeve.app.util.FormatSelectionPolicy
import com.sleeve.app.util.NetworkPolicy
import com.sleeve.app.util.PlaylistResult
import com.sleeve.app.util.PreferenceUtil
import com.sleeve.app.util.PreferenceUtil.getBoolean
import com.sleeve.app.util.SPOTIFY_CLIENT_ID
import com.sleeve.app.util.SPOTIFY_CLIENT_SECRET
import com.sleeve.app.util.PreferenceUtil.getString
import com.sleeve.app.util.SleeveQuickDownload
import com.sleeve.app.util.ToastUtil
import com.sleeve.app.util.VideoInfo
import com.yausername.youtubedl_android.YoutubeDL
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.UUID
import android.util.Log

private const val TAG = "DownloadDialogViewModel"
private const val RESOLVE_COOLDOWN_MS = 3000L

class DownloadDialogViewModel(private val downloader: DownloaderV2) : ViewModel() {

    /** Cooldown for repeated resolves of the same source and link. */
    private val resolveGate = ResolveGate(RESOLVE_COOLDOWN_MS)

    /** Last accepted preset download (ms since epoch); see downloadWithPreset. */
    private var lastPresetDownloadAt = 0L

    /**
     * True when [url] was already resolved for [kind] within the cooldown.
     * The caller must return immediately. Parking the sheet on the URL input is
     * required: the duplicate arrives after the sheet was already put into
     * Loading by showDialog(), and silently returning would leave that Loading
     * attached to a job that has finished — a spinner that never resolves.
     */
    private fun resolveThrottled(kind: String, url: String): Boolean {
        if (resolveGate.accept(kind, url)) return false
        mSheetStateFlow.update { SheetState.InputUrl }
        return true
    }

    sealed interface SelectionState {
        data object Idle : SelectionState

        data class PlaylistSelection(
            val result: PlaylistResult,
            val preferences: DownloadUtil.DownloadPreferences =
                DownloadUtil.DownloadPreferences.EMPTY,
        ) : SelectionState

        /** [audioOnly] is the type the user picked before the fetch; the
         * format page honours it instead of re-reading the global preference.
         * [splitByChapter] and [convertAudio] are the configure sheet's
         * per-download overrides, not Settings values. */
        data class FormatSelection(
            val info: VideoInfo,
            val audioOnly: Boolean = false,
            val splitByChapter: Boolean = false,
            val convertAudio: Boolean = false,
            val preferences: DownloadUtil.DownloadPreferences =
                DownloadUtil.DownloadPreferences.EMPTY,
        ) : SelectionState

        data class MetadataTracks(
            val provider: String,
            val playlistTitle: String,
            val tracks: List<SpotifyTrack>,
        ) : SelectionState
    }

    sealed interface SheetState {
        data object InputUrl : SheetState

        data class Configure(val urlList: List<String>) : SheetState

        data class Loading(val taskKey: String, val job: Job) : SheetState

        data class Error(
            val action: Action,
            val throwable: Throwable,
            /** Friendly text mirroring [Task.DownloadState.Error.message]; blank falls back. */
            val message: String = "",
        ) : SheetState
    }

    sealed interface SheetValue {
        data object Expanded : SheetValue

        data object Hidden : SheetValue
    }

    sealed interface Action {
        /** Link this action fetches, when it has one. The error page reads it
         * through this property, so adding an action can never leave it with an
         * unhandled branch to throw on. */
        val url: String?
            get() = null

        data object HideSheet : Action

        data class ShowSheet(val urlList: List<String>? = null) : Action

        data class FetchSpotify(override val url: String) : Action

        data class FetchAudible(override val url: String) : Action

        data class FetchGallery(override val url: String) : Action

        data class DownloadMetadataTracks(
            val provider: String,
            val playlistTitle: String,
            val tracks: List<SpotifyTrack>,
        ) : Action

        data class ProceedWithURLs(val urlList: List<String>) : Action

        data object Reset : Action

        data class FetchPlaylist(
            override val url: String,
            val preferences: DownloadUtil.DownloadPreferences,
        ) : Action

        data class FetchFormats(
            override val url: String,
            val audioOnly: Boolean,
            val preferences: DownloadUtil.DownloadPreferences,
        ) : Action

        data class DownloadWithPreset(
            val urlList: List<String>,
            val preferences: DownloadUtil.DownloadPreferences,
        ) : Action

        data class RunCommand(
            override val url: String,
            val template: CommandTemplate,
            val preferences: DownloadUtil.DownloadPreferences,
        ) : Action

        data object Cancel : Action
    }

    private val mSelectionStateFlow: MutableStateFlow<SelectionState> =
        MutableStateFlow(SelectionState.Idle)
    private val mSheetStateFlow: MutableStateFlow<SheetState> =
        MutableStateFlow(SheetState.InputUrl)
    private val mSheetValueFlow: MutableStateFlow<SheetValue> = MutableStateFlow(SheetValue.Hidden)
    private val mConfigureSessionFlow: MutableStateFlow<ConfigureSessionState> =
        MutableStateFlow(ConfigureSessionState())

    val selectionStateFlow = mSelectionStateFlow.asStateFlow()
    val sheetStateFlow = mSheetStateFlow.asStateFlow()
    val sheetValueFlow = mSheetValueFlow.asStateFlow()
    val configureSessionFlow: StateFlow<ConfigureSessionState> = mConfigureSessionFlow.asStateFlow()

    /**
     * Re-reads Settings defaults into a fresh [ConfigureSessionState] so a new
     * sheet opening never inherits sticky per-task overrides from an earlier URL.
     */
    fun refreshBasePreferences(
        basePreferences: DownloadUtil.DownloadPreferences? = null,
        selectedType: DownloadType? = null,
        useFormatSelection: Boolean? = null,
    ) {
        val resolvedPreferences =
            basePreferences
                ?: runCatching { DownloadUtil.DownloadPreferences.createFromPreferences() }
                    .getOrDefault(DownloadUtil.DownloadPreferences.EMPTY)
        val typeEntries =
            runCatching {
                if (CUSTOM_COMMAND.getBoolean()) DownloadType.entries
                else DownloadType.entries - DownloadType.Command
            }
                .getOrDefault(DownloadType.entries - DownloadType.Command)
        val storedType =
            selectedType
                ?: runCatching { PreferenceUtil.getDownloadType() }.getOrNull()
                ?: mConfigureSessionFlow.value.selectedType
        val resolvedType =
            FormatSelectionPolicy.fallbackType(storedType, typeEntries) ?: DownloadType.Video
        val resolvedFormatSelection =
            useFormatSelection
                ?: runCatching { FORMAT_SELECTION.getBoolean() }
                    .getOrDefault(mConfigureSessionFlow.value.useFormatSelection)

        mConfigureSessionFlow.update {
            it.resetFor(
                basePreferences = resolvedPreferences,
                selectedType = resolvedType,
                useFormatSelection = resolvedFormatSelection,
            )
        }
    }

    fun updateConfigureSession(transform: (ConfigureSessionState) -> ConfigureSessionState) {
        mConfigureSessionFlow.update(transform)
    }

    /** Batch whose match review should be on screen; set by the card and the notification. */
    private val mMatchReviewBatchFlow = MutableStateFlow<String?>(null)
    val matchReviewBatchFlow = mMatchReviewBatchFlow.asStateFlow()

    fun openMatchReview(batchId: String) {
        mMatchReviewBatchFlow.value = batchId
    }

    fun closeMatchReview() {
        mMatchReviewBatchFlow.value = null
    }

    /** A destination the shell should open at once; set by notification actions. */
    private val mRouteRequestFlow = MutableStateFlow<String?>(null)
    val routeRequestFlow = mRouteRequestFlow.asStateFlow()

    fun requestRoute(route: String) {
        mRouteRequestFlow.value = route
    }

    fun consumeRouteRequest() {
        mRouteRequestFlow.value = null
    }

    /**
     * A gallery match resolved asynchronously from [Action.ShowSheet] or
     * [Action.ProceedWithURLs]. Handed back to the host so [Action.FetchGallery]
     * passes through [PendingMetered] like every other download-starting action.
     */
    private val mPendingGalleryFlow = MutableStateFlow<Action.FetchGallery?>(null)
    val pendingGalleryFlow = mPendingGalleryFlow.asStateFlow()

    fun consumePendingGallery() {
        mPendingGalleryFlow.value = null
    }

    private val sheetState
        get() = sheetStateFlow.value

    fun postAction(action: Action) {
        with(action) {
            when (this) {
                is Action.ProceedWithURLs -> proceedWithUrls(this)
                is Action.FetchFormats -> fetchFormat(this)
                is Action.FetchPlaylist -> fetchPlaylist(this)
                is Action.DownloadWithPreset -> downloadWithPreset(urlList, preferences)
                is Action.RunCommand -> runCommand(url, template, preferences)
                Action.HideSheet -> hideDialog()
                is Action.ShowSheet -> showDialog(this)
                is Action.FetchSpotify -> fetchSpotify(this)
                is Action.FetchAudible -> fetchAudible(this)
                is Action.FetchGallery -> fetchGallery(this)
                is Action.DownloadMetadataTracks -> downloadMetadataTracks(this)
                Action.Cancel -> cancel()
                Action.Reset -> resetFlow()
            }
        }
    }

    private fun proceedWithUrls(action: Action.ProceedWithURLs) {
        action.urlList.firstOrNull { isSpotifyUrl(it) }?.let { spotifyUrl ->
            fetchSpotify(Action.FetchSpotify(spotifyUrl))
            return
        }
        action.urlList.firstOrNull { isAudibleUrl(it) }?.let { audibleUrl ->
            fetchAudible(Action.FetchAudible(audibleUrl))
            return
        }
        galleryCandidateUrl(action.urlList)?.let { candidate ->
            probeGalleryOrConfigure(action.urlList, candidate)
            return
        }
        mSheetStateFlow.update { SheetState.Configure(action.urlList) }
    }

    private fun fetchPlaylist(action: Action.FetchPlaylist) {
        val (url, preferences) = action

        val job =
            viewModelScope.launch(Dispatchers.IO) {
                App.enginesReady.await()
                DownloadUtil.getPlaylistOrVideoInfo(
                        playlistURL = url,
                        downloadPreferences = preferences,
                    )
                    .onSuccess { info ->
                        withContext(Dispatchers.Main) {
                            when (info) {
                                is PlaylistResult -> {
                                    mSelectionStateFlow.update {
                                        SelectionState.PlaylistSelection(
                                            result = info,
                                            preferences = preferences,
                                        )
                                    }
                                }

                                is VideoInfo -> {
                                    mSelectionStateFlow.update {
                                        SelectionState.FormatSelection(
                                            info = info,
                                            splitByChapter = preferences.splitByChapter,
                                            preferences = preferences,
                                        )
                                    }
                                }
                            }
                            hideDialog()
                        }
                    }
                    .onFailure { th ->
                        mSheetStateFlow.update {
                            SheetState.Error(
                                action = action,
                                throwable = th,
                                message = th.message.orEmpty(),
                            )
                        }
                    }
            }
        mSheetStateFlow.update { SheetState.Loading(taskKey = "FetchPlaylist_$url", job = job) }
    }

    private fun fetchFormat(action: Action.FetchFormats) {
        val (url, audioOnly, preferences) = action

        val job =
            viewModelScope.launch(Dispatchers.IO) {
                App.enginesReady.await()
                DownloadUtil.fetchVideoInfoFromUrl(
                        url = url,
                        preferences = preferences.copy(extractAudio = audioOnly),
                        taskKey = "FetchFormat_$url",
                    )
                    .onSuccess { info ->
                        withContext(Dispatchers.Main) {
                            val resolvedPreferences =
                                preferences.copy(
                                    extractAudio = audioOnly,
                                    convertAudio = audioOnly && preferences.convertAudio,
                                )
                            mSelectionStateFlow.update {
                                SelectionState.FormatSelection(
                                    info = info,
                                    audioOnly = audioOnly,
                                    splitByChapter = resolvedPreferences.splitByChapter,
                                    convertAudio = resolvedPreferences.convertAudio,
                                    preferences = resolvedPreferences,
                                )
                            }
                            hideDialog()
                        }
                    }
                    .onFailure { th ->
                        withContext(Dispatchers.Main) {
                            mSheetStateFlow.update {
                                SheetState.Error(
                                    action,
                                    throwable = th,
                                    message = th.message.orEmpty(),
                                )
                            }
                        }
                    }
            }

        mSheetStateFlow.update { SheetState.Loading(taskKey = "FetchFormat_$url", job = job) }
    }

    private fun downloadWithPreset(
        urlList: List<String>,
        preferences: DownloadUtil.DownloadPreferences,
    ) {
        // The sheet hides on the first tap; a very fast second tap must not
        // queue the same batch again (two tasks, two files, two history rows).
        val now = System.currentTimeMillis()
        if (now - lastPresetDownloadAt < 1000) return
        lastPresetDownloadAt = now
        urlList.distinct().forEach { downloader.enqueue(Task(url = it, preferences = preferences)) }
        hideDialog()
    }

    private fun runCommand(
        url: String,
        template: CommandTemplate,
        preferences: DownloadUtil.DownloadPreferences,
    ) {
        downloader.enqueue(TaskFactory.createCustomCommand(url, template, preferences))
        // The command is queued; leaving the sheet open over the queue looks
        // like the tap did nothing.
        hideDialog()
    }

    private fun hideDialog() {
        mPendingGalleryFlow.value = null
        mSheetValueFlow.update { SheetValue.Hidden }
        // Success paths only hide the sheet; they never park the state. Without
        // this the next open resurrects a Loading whose job is already gone.
        if (sheetState is SheetState.Loading) cancel()
        mSheetStateFlow.update { SheetState.InputUrl }
    }

    private fun showDialog(action: Action.ShowSheet) {
        refreshBasePreferences()
        val urlList = action.urlList
        urlList?.firstOrNull { isSpotifyUrl(it) }?.let { spotifyUrl ->
            mSheetValueFlow.update { SheetValue.Expanded }
            fetchSpotify(Action.FetchSpotify(spotifyUrl))
            return
        }
        urlList?.firstOrNull { isAudibleUrl(it) }?.let { audibleUrl ->
            mSheetValueFlow.update { SheetValue.Expanded }
            fetchAudible(Action.FetchAudible(audibleUrl))
            return
        }
        galleryCandidateUrl(urlList)?.let { candidate ->
            // gallery-dl check runs on IO (first call loads ~300 site modules);
            // a hit routes to the gallery flow via PendingMetered, a miss falls
            // through to Configure.
            mSheetValueFlow.update { SheetValue.Expanded }
            probeGalleryOrConfigure(urlList!!, candidate)
            return
        }
        if (!urlList.isNullOrEmpty()) {
            mSheetStateFlow.update { SheetState.Configure(urlList) }
        } else {
            mSheetStateFlow.update { SheetState.InputUrl }
        }
        mSheetValueFlow.update { SheetValue.Expanded }
    }

    private fun probeGalleryOrConfigure(urlList: List<String>, candidate: String) {
        val job =
            viewModelScope.launch(Dispatchers.IO) {
                val matched =
                    runCatching { GhostEngine.galleryMatches(candidate) }
                        .onFailure { Log.e(TAG, "galleryMatches error: ${redactUrls(it.message)}") }
                        .getOrDefault(false)
                Log.i(TAG, "gallery pre-route: host=${hostForLog(candidate)} matched=$matched")
                withContext(Dispatchers.Main) {
                    if (matched) {
                        if (!NetworkPolicy.canStartDownloads()) {
                            // Park off Loading so dismissing the metered dialog
                            // never leaves the sheet on a finished job's spinner.
                            mSheetStateFlow.update { SheetState.Configure(urlList) }
                        }
                        mPendingGalleryFlow.value = Action.FetchGallery(candidate)
                    } else {
                        mSheetStateFlow.update { SheetState.Configure(urlList) }
                    }
                }
            }
        mSheetStateFlow.update {
            SheetState.Loading(taskKey = "Gallery_$candidate", job = job)
        }
    }

    private fun fetchGallery(action: Action.FetchGallery) {
        if (resolveThrottled("gallery", action.url)) return
        val job =
            viewModelScope.launch(Dispatchers.IO) {
                SleeveQuickDownload.enqueue(App.context, action.url, downloader)
                    .onSuccess { (queued, source) ->
                        withContext(Dispatchers.Main) {
                            resetSelectionState()
                            ToastUtil.makeToast(
                                App.context.getString(R.string.gallery_items_queued, queued, source),
                            )
                            hideDialog()
                        }
                    }
                    .onFailure { th ->
                        Log.e(TAG, "gallery resolve failed: ${redactUrls(th.message)}")
                        val message = th.message ?: ""
                        val friendly =
                            if (
                                Regex(
                                    "401|403|429|login required|login page|redirect to login|rate.?limit",
                                    RegexOption.IGNORE_CASE,
                                )
                                    .containsMatchIn(message)
                            ) {
                                App.context.getString(R.string.gallery_auth_required)
                            } else {
                                message
                            }
                        withContext(Dispatchers.Main) {
                            mSheetStateFlow.update {
                                SheetState.Error(
                                    action,
                                    IllegalStateException(friendly),
                                    message = friendly,
                                )
                            }
                        }
                    }
            }
        mSheetStateFlow.update {
            SheetState.Loading(taskKey = "Gallery_${action.url}", job = job)
        }
    }

    private fun isSpotifyUrl(url: String) =
        url.contains("spotify.com/") || url.startsWith("spotify:")

    private fun isAudibleUrl(url: String) = Regex("audible\\.[a-z.]+/").containsMatchIn(url)

    private fun fetchSpotify(action: Action.FetchSpotify) {
        if (resolveThrottled("spotify", action.url)) return
        val job =
            viewModelScope.launch(Dispatchers.IO) {
                GhostEngine.spotifyResolve(
                        url = action.url,
                        clientId = SPOTIFY_CLIENT_ID.getString(),
                        clientSecret = SPOTIFY_CLIENT_SECRET.getString(),
                    )
                    .onSuccess { (playlistTitle, tracks) ->
                        withContext(Dispatchers.Main) {
                            mSelectionStateFlow.update {
                                SelectionState.MetadataTracks(
                                    provider = "Spotify",
                                    playlistTitle = playlistTitle,
                                    tracks = tracks,
                                )
                            }
                            hideDialog()
                        }
                    }
                    .onFailure { th ->
                        withContext(Dispatchers.Main) {
                            mSheetStateFlow.update {
                                SheetState.Error(action, th, message = th.message.orEmpty())
                            }
                        }
                    }
            }
        mSheetStateFlow.update {
            SheetState.Loading(taskKey = "FetchSpotify_${action.url}", job = job)
        }
    }

    private fun downloadMetadataTracks(action: Action.DownloadMetadataTracks) {
        // Matching used to run here, one blocking yt-dlp search per song with a toast each
        // time. Now every selected song becomes a task immediately and the queue matches up to
        // three at a time, with one batch notification.
        val preferences = DownloadUtil.DownloadPreferences.createFromPreferences()
        val tracks =
            action.tracks.mapIndexed { index, track ->
                Task.TypeInfo.MetadataTrack(
                    index = index,
                    provider = action.provider,
                    title = track.title,
                    artist = track.artist,
                    album = track.album,
                    durationMs = track.durationMs,
                    authors = track.authors,
                    language = track.language,
                )
            }
        val tasks =
            TaskFactory.createMetadataTasks(
                provider = action.provider,
                playlistTitle = action.playlistTitle,
                batchId = UUID.randomUUID().toString(),
                tracks = tracks,
                preferences = preferences,
            )
        tasks.forEach(downloader::enqueue)
        resetSelectionState()
        ToastUtil.makeToast(App.context.getString(R.string.tracks_queued, tasks.size))
        hideDialog()
    }

    private fun fetchAudible(action: Action.FetchAudible) {
        if (resolveThrottled("audible", action.url)) return
        val job =
            viewModelScope.launch(Dispatchers.IO) {
                GhostEngine.audibleResolve(url = action.url)
                    .onSuccess { (bookTitle, tracks) ->
                        withContext(Dispatchers.Main) {
                            mSelectionStateFlow.update {
                                SelectionState.MetadataTracks(
                                    provider = "Audible",
                                    playlistTitle = bookTitle,
                                    tracks = tracks,
                                )
                            }
                            hideDialog()
                        }
                    }
                    .onFailure { th ->
                        withContext(Dispatchers.Main) {
                            mSheetStateFlow.update {
                                SheetState.Error(action, th, message = th.message.orEmpty())
                            }
                        }
                    }
            }
        mSheetStateFlow.update {
            SheetState.Loading(taskKey = "FetchAudible_${action.url}", job = job)
        }
    }

    private fun cancel() {
        val state = sheetState as? SheetState.Loading ?: return
        // Gallery, Spotify, and Audible resolve without a process, so killing one
        // is best-effort; the job cancel is what actually stops every lane.
        if (ResolveTaskKeys.isProcessBacked(state.taskKey)) {
            YoutubeDL.destroyProcessById(id = state.taskKey)
        }
        state.job.cancel()
    }

    /**
     * Drop the whole configure flow. A Reset can land while a resolve is still
     * Loading — that Loading carries a live job and possibly a yt-dlp process,
     * and leaving it parked made the next open show a spinner whose job was
     * already gone.
     */
    private fun resetFlow() {
        mPendingGalleryFlow.value = null
        if (sheetState is SheetState.Loading) cancel()
        mSheetStateFlow.update { SheetState.InputUrl }
        mConfigureSessionFlow.update { it.resetFor(it.basePreferences) }
        resetSelectionState()
    }

    private fun resetSelectionState() {
        mSelectionStateFlow.update { SelectionState.Idle }
    }
}

/**
 * Immutable per-sheet configure state owned by [DownloadDialogViewModel].
 * Every chip toggle mutates this session copy only; global MMKV Settings keep
 * their own defaults so nothing leaks across URLs.
 */
data class ConfigureSessionState(
    val basePreferences: DownloadUtil.DownloadPreferences = DownloadUtil.DownloadPreferences.EMPTY,
    val selectedType: DownloadType = DownloadType.Video,
    val useFormatSelection: Boolean = false,
    val sessionPreferences: DownloadUtil.DownloadPreferences = basePreferences,
    val splitByChapter: Boolean = false,
    val convertAudioOverride: Boolean? = null,
) {
    val convertAudio: Boolean
        get() =
            resolveSessionConvertAudio(
                selectedType = selectedType,
                override = convertAudioOverride,
                settingsConvertAudio = basePreferences.convertAudio,
            )

    fun selectType(type: DownloadType): ConfigureSessionState {
        val nextUseFormatSelection =
            if (type == DownloadType.Playlist) false else useFormatSelection
        val nextOverride = if (type == DownloadType.Audio) convertAudioOverride else null
        val nextSessionPreferences =
            if (type == DownloadType.Audio) {
                sessionPreferences
            } else {
                sessionPreferences.copy(audioConvertFormat = basePreferences.audioConvertFormat)
            }
        return copy(
            selectedType = type,
            useFormatSelection = nextUseFormatSelection,
            convertAudioOverride = nextOverride,
            sessionPreferences = nextSessionPreferences,
        )
    }

    fun setUseFormatSelection(enabled: Boolean): ConfigureSessionState =
        copy(
            useFormatSelection =
                if (selectedType == DownloadType.Playlist) false else enabled
        )

    fun toggleCookies(enabled: Boolean = !sessionPreferences.cookies): ConfigureSessionState =
        copy(sessionPreferences = sessionPreferences.copy(cookies = enabled))

    fun toggleDownloadSubtitle(
        enabled: Boolean = !sessionPreferences.downloadSubtitle
    ): ConfigureSessionState =
        copy(sessionPreferences = sessionPreferences.copy(downloadSubtitle = enabled))

    fun toggleCreateThumbnail(
        enabled: Boolean = !sessionPreferences.createThumbnail
    ): ConfigureSessionState =
        copy(sessionPreferences = sessionPreferences.copy(createThumbnail = enabled))

    fun updateSessionPreferences(
        preferences: DownloadUtil.DownloadPreferences
    ): ConfigureSessionState = copy(sessionPreferences = preferences)

    fun toggleSplitByChapter(enabled: Boolean = !splitByChapter): ConfigureSessionState =
        copy(splitByChapter = enabled)

    fun setConvertAudio(convert: Boolean): ConfigureSessionState =
        copy(
            convertAudioOverride = convert,
            sessionPreferences =
                applySessionAudioConvertChip(
                    sessionPreferences = sessionPreferences,
                    basePreferences = basePreferences,
                    convertAudio = convert,
                ),
        )

    fun effectivePreferences(): DownloadUtil.DownloadPreferences =
        sessionPreferences.copy(
            extractAudio = FormatSelectionPolicy.audioOnly(selectedType),
            convertAudio = convertAudio,
            splitByChapter = splitByChapter,
        )

    fun effectivePlaylistPreferences(): DownloadUtil.DownloadPreferences =
        sessionPreferences.copy(splitByChapter = splitByChapter)

    /**
     * Merges freshly saved Settings defaults (e.g. from Video/Audio preset quick
     * settings) into this active session while preserving session-only chip choices.
     */
    fun withBasePreferences(
        newBasePreferences: DownloadUtil.DownloadPreferences
    ): ConfigureSessionState {
        val mergedSession =
            newBasePreferences.copy(
                cookies =
                    if (sessionPreferences.cookies != basePreferences.cookies) {
                        sessionPreferences.cookies
                    } else {
                        newBasePreferences.cookies
                    },
                downloadSubtitle =
                    if (sessionPreferences.downloadSubtitle != basePreferences.downloadSubtitle) {
                        sessionPreferences.downloadSubtitle
                    } else {
                        newBasePreferences.downloadSubtitle
                    },
                createThumbnail =
                    if (sessionPreferences.createThumbnail != basePreferences.createThumbnail) {
                        sessionPreferences.createThumbnail
                    } else {
                        newBasePreferences.createThumbnail
                    },
                audioConvertFormat =
                    if (convertAudioOverride == true && selectedType == DownloadType.Audio) {
                        CONVERT_MP3
                    } else {
                        newBasePreferences.audioConvertFormat
                    },
                liveRecordLimitSeconds =
                    if (
                        sessionPreferences.liveRecordLimitSeconds !=
                            basePreferences.liveRecordLimitSeconds
                    ) {
                        sessionPreferences.liveRecordLimitSeconds
                    } else {
                        newBasePreferences.liveRecordLimitSeconds
                    },
                keepAllAudioTracks =
                    if (
                        sessionPreferences.keepAllAudioTracks !=
                            basePreferences.keepAllAudioTracks
                    ) {
                        sessionPreferences.keepAllAudioTracks
                    } else {
                        newBasePreferences.keepAllAudioTracks
                    },
            )
        return copy(
            basePreferences = newBasePreferences,
            sessionPreferences = mergedSession,
        )
    }

    fun resetFor(
        basePreferences: DownloadUtil.DownloadPreferences,
        selectedType: DownloadType = this.selectedType,
        useFormatSelection: Boolean = this.useFormatSelection,
        splitByChapter: Boolean = false,
    ): ConfigureSessionState =
        ConfigureSessionState(
            basePreferences = basePreferences,
            selectedType = selectedType,
            useFormatSelection =
                if (selectedType == DownloadType.Playlist) false else useFormatSelection,
            sessionPreferences = basePreferences,
            splitByChapter = splitByChapter,
            convertAudioOverride = null,
        )

    companion object {
        fun fromConfig(
            basePreferences: DownloadUtil.DownloadPreferences,
            config: Config,
        ): ConfigureSessionState {
            val resolvedType =
                config.downloadType?.let {
                    FormatSelectionPolicy.fallbackType(it, config.typeEntries)
                } ?: config.typeEntries.firstOrNull() ?: DownloadType.Video
            return ConfigureSessionState(
                basePreferences = basePreferences,
                selectedType = resolvedType,
                useFormatSelection =
                    if (resolvedType == DownloadType.Playlist) false else config.useFormatSelection,
                sessionPreferences = basePreferences,
                splitByChapter = false,
                convertAudioOverride = null,
            )
        }
    }
}

internal fun resolveSessionConvertAudio(
    selectedType: DownloadType?,
    override: Boolean?,
    settingsConvertAudio: Boolean,
): Boolean {
    if (!FormatSelectionPolicy.showsAudioConversion(selectedType)) return false
    return override
        ?: FormatSelectionPolicy
            .sessionOptions(selectedType, settingsConvertAudio)
            .convertAudio
}

internal fun applySessionAudioConvertChip(
    sessionPreferences: DownloadUtil.DownloadPreferences,
    basePreferences: DownloadUtil.DownloadPreferences,
    convertAudio: Boolean,
): DownloadUtil.DownloadPreferences =
    sessionPreferences.copy(
        audioConvertFormat =
            if (convertAudio) CONVERT_MP3 else basePreferences.audioConvertFormat
    )

/**
 * The single predicate both enqueue hosts gate on: only these actions hand a
 * task to the download pipeline, so only these need the metered check. The
 * `when` is exhaustive on purpose: a new [DownloadDialogViewModel.Action] must
 * state whether it starts a download or it does not compile, so no lane can
 * silently skip the gate.
 */
internal fun DownloadDialogViewModel.Action.startsDownload(): Boolean =
    when (this) {
        is DownloadDialogViewModel.Action.DownloadWithPreset,
        is DownloadDialogViewModel.Action.RunCommand,
        is DownloadDialogViewModel.Action.DownloadMetadataTracks,
        is DownloadDialogViewModel.Action.FetchGallery -> true

        DownloadDialogViewModel.Action.HideSheet,
        is DownloadDialogViewModel.Action.ShowSheet,
        is DownloadDialogViewModel.Action.FetchSpotify,
        is DownloadDialogViewModel.Action.FetchAudible,
        is DownloadDialogViewModel.Action.ProceedWithURLs,
        DownloadDialogViewModel.Action.Reset,
        is DownloadDialogViewModel.Action.FetchPlaylist,
        is DownloadDialogViewModel.Action.FetchFormats,
        DownloadDialogViewModel.Action.Cancel -> false
    }

// instagram.com belongs here: the anonymous embed resolves reels to their
// poster JPG, so the gallery pre-route silently downloaded an image, skipped
// the preference sheet, and never fetched the video. yt-dlp is the lane that
// returns the actual reel; letting the sheet open also keeps IG consistent
// with the other video hosts.
private val VIDEO_FIRST_HOSTS: Regex =
    Regex("youtube\\.com|youtu\\.be|vimeo\\.com|twitch\\.tv|tiktok\\.com|twitter\\.com|x\\.com|reddit\\.com|redd\\.it|instagram\\.com")

/** Hosts whose video flows yt-dlp already serves well stay on yt-dlp. */
internal fun isVideoFirstHost(url: String): Boolean = VIDEO_FIRST_HOSTS.containsMatchIn(url)

/** First URL eligible for gallery-dl pre-routing (not Spotify/Audible and not video-first). */
internal fun galleryCandidateUrl(urlList: List<String>?): String? =
    urlList?.firstOrNull { !isVideoFirstHost(it) }

