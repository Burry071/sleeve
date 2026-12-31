package com.sleeve.app.ui.page.downloadv2.configure

import android.util.Log
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.sleeve.app.App
import com.sleeve.app.R
import com.sleeve.app.database.objects.CommandTemplate
import com.sleeve.app.download.DownloaderV2
import com.sleeve.app.download.Task
import com.sleeve.app.download.TaskFactory
import com.sleeve.app.download.engine.ListingStoppedException
import com.sleeve.app.download.engine.PageIdentity
import com.sleeve.app.download.engine.PlaylistUrlException
import com.sleeve.app.download.engine.StreamClassifier
import com.sleeve.app.download.engine.hostForLog
import com.sleeve.app.download.engine.linkSheetType
import com.sleeve.app.download.engine.redactUrls
import com.sleeve.app.download.model.withSubtitleState
import com.sleeve.app.ghostengine.GhostEngine
import com.sleeve.app.ghostengine.GhostEngine.SpotifyTrack
import com.sleeve.app.util.CONVERT_MP3
import com.sleeve.app.util.CUSTOM_COMMAND
import com.sleeve.app.util.DownloadType
import com.sleeve.app.util.DownloadUtil
import com.sleeve.app.util.FORMAT_SELECTION
import com.sleeve.app.util.FormatSelectionPolicy
import com.sleeve.app.util.NetworkPolicy
import com.sleeve.app.util.PlaylistResult
import com.sleeve.app.util.PreferenceUtil
import com.sleeve.app.util.PreferenceUtil.getBoolean
import com.sleeve.app.util.PreferenceUtil.getString
import com.sleeve.app.util.SPOTIFY_CLIENT_ID
import com.sleeve.app.util.SPOTIFY_CLIENT_SECRET
import com.sleeve.app.util.SleeveQuickDownload
import com.sleeve.app.util.ToastUtil
import com.sleeve.app.util.VideoInfo
import com.sleeve.app.util.YoutubeDLInfo
import com.sleeve.app.util.findURLsFromString
import com.yausername.youtubedl_android.YoutubeDL
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private const val TAG = "DownloadDialogViewModel"
private const val RESOLVE_COOLDOWN_MS = 3000L

/** Lists a link with yt-dlp, row by row. */
fun interface LinkLister {
    fun list(
        url: String,
        preferences: DownloadUtil.DownloadPreferences,
        processId: String,
        onRows: (PlaylistResult) -> Unit,
        noPlaylist: Boolean,
    ): Result<YoutubeDLInfo>
}

class DownloadDialogViewModel(
    private val downloader: DownloaderV2,
    private val listLink: LinkLister = LinkLister(DownloadUtil::streamPlaylistOrVideoInfo),
) : ViewModel() {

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

        /**
         * [loading] stays true while more rows are still coming in. [stopped] means the listing
         * failed partway: [result] holds what loaded and [retry] lists it again.
         */
        data class PlaylistSelection(
            val result: PlaylistResult,
            val preferences: DownloadUtil.DownloadPreferences =
                DownloadUtil.DownloadPreferences.EMPTY,
            val loading: Boolean = false,
            val stopped: Boolean = false,
            val retry: Action.FetchPlaylist? = null,
            val formatChosen: Boolean = false,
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
            /** Rows the catalogue returned with nothing to match; they are not listed. */
            val skipped: Int = 0,
            /** Full catalogue row count before the 1000-row cap. */
            val totalTracks: Int = tracks.size,
            /** True when the catalogue held more rows than [tracks]. */
            val truncated: Boolean = false,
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

        /** [preferredType] preselects the type, e.g. Playlist from the Playlists tab. */
        data class ShowSheet(
            val urlList: List<String>? = null,
            val preferredType: DownloadType? = null,
            /** Pasted from Pictures: the link goes to the picture resolver. */
            val pictures: Boolean = false,
        ) : Action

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

        /**
         * Lists [url]. [noPlaylist] reads a watch?v=X&list=Y link as video X. With [formatChosen]
         * Audio or Video was already picked: a single item queues at once, and a list's picker
         * queues every picked entry in that format.
         */
        data class FetchPlaylist(
            override val url: String,
            val preferences: DownloadUtil.DownloadPreferences,
            val noPlaylist: Boolean = false,
            val formatChosen: Boolean = false,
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

    private fun sheetTypeFor(urls: List<String>?, preferred: DownloadType?): DownloadType? =
        linkSheetType(
            urls = urls,
            preferred = preferred,
            stored = runCatching { PreferenceUtil.getDownloadType() }.getOrNull(),
        )

    private fun proceedWithUrls(action: Action.ProceedWithURLs) {
        action.urlList.firstOrNull { isSpotifyUrl(it) }?.let { spotifyUrl ->
            fetchSpotify(Action.FetchSpotify(spotifyUrl))
            return
        }
        action.urlList.firstOrNull { isAudibleUrl(it) }?.let { audibleUrl ->
            fetchAudible(Action.FetchAudible(audibleUrl))
            return
        }
        refreshBasePreferences(selectedType = sheetTypeFor(action.urlList, null))
        galleryCandidateUrl(action.urlList)?.let { candidate ->
            probeGalleryOrConfigure(action.urlList, candidate)
            return
        }
        mSheetStateFlow.update { SheetState.Configure(action.urlList) }
    }

    private var playlistStream: Job? = null
    private var playlistStreamKey: String? = null

    private fun fetchPlaylist(action: Action.FetchPlaylist) {
        val (url, preferences) = action
        val taskKey = ResolveTaskKeys.fetchPlaylist(url)
        var shown = false
        // Rows show up as yt-dlp lists them; the sheet hands over to the
        // selection page on the first row instead of waiting for the end.
        fun showRows(result: PlaylistResult, loading: Boolean, stopped: Boolean = false) {
            // One row so far may still be a single item; a picker for it would only flash.
            if (!shown && action.formatChosen && loading && result.entries.orEmpty().size < 2) return
            mSelectionStateFlow.update {
                SelectionState.PlaylistSelection(
                    result,
                    preferences,
                    loading,
                    stopped,
                    retry = action,
                    formatChosen = action.formatChosen,
                )
            }
            if (!shown) {
                shown = true
                mSheetStateFlow.update { SheetState.InputUrl }
                hideDialog()
            }
        }

        val job =
            viewModelScope.launch(Dispatchers.IO) {
                App.enginesReady.await()
                val result =
                    listLink.list(
                        url = url,
                        preferences = preferences,
                        processId = taskKey,
                        onRows = { rows ->
                            viewModelScope.launch(Dispatchers.Main) {
                                if (playlistStream?.isActive == true) showRows(rows, true)
                            }
                        },
                        noPlaylist = action.noPlaylist,
                    )
                withContext(Dispatchers.Main) {
                    result
                        .onSuccess { info ->
                            when {
                                action.formatChosen && !shown && info.isSingleItem() -> {
                                    queueSingle(url, info, preferences)
                                    hideDialog()
                                }
                                info is PlaylistResult -> showRows(info, false)
                                info is VideoInfo -> {
                                    mSelectionStateFlow.update {
                                        SelectionState.FormatSelection(
                                            info = info,
                                            audioOnly = preferences.extractAudio,
                                            splitByChapter = preferences.splitByChapter,
                                            convertAudio =
                                                preferences.extractAudio &&
                                                    preferences.convertAudio,
                                            preferences = preferences,
                                        )
                                    }
                                    hideDialog()
                                }
                            }
                        }
                        .onFailure { th ->
                            if (th is ListingStoppedException) {
                                showRows(th.rows, loading = false, stopped = true)
                                return@onFailure
                            }
                            if (shown) return@onFailure
                            if (action.formatChosen && th !is YoutubeDL.CanceledException) {
                                // The queue has more ways in than a flat listing: client
                                // rotation, direct links, cookies. It owns the error if any.
                                downloader.enqueue(Task(url = url, preferences = preferences))
                                hideDialog()
                                return@onFailure
                            }
                            mSheetStateFlow.update {
                                SheetState.Error(
                                    action = action,
                                    throwable = th,
                                    message = th.message.orEmpty(),
                                )
                            }
                        }
                }
            }
        playlistStream = job
        playlistStreamKey = taskKey
        mSheetStateFlow.update { SheetState.Loading(taskKey = taskKey, job = job) }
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
                        flatList = true,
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
                            if (th is PlaylistUrlException) {
                                // Whatever type was picked, a list URL opens the
                                // playlist picker; the type applies to every track.
                                fetchPlaylist(playlistActionFor(action))
                                return@withContext
                            }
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
        val links = urlList.distinct()
        val single = links.singleOrNull()
        if (single != null && resolvesBeforeQueue(single)) {
            // Ask yt-dlp what the link is first: one item queues one job, a list opens the
            // picker and queues one job per picked entry, all in the chosen format.
            fetchPlaylist(
                Action.FetchPlaylist(
                    single,
                    preferences,
                    noPlaylist = !preferences.downloadPlaylist,
                    formatChosen = true,
                )
            )
            return
        }
        // Several links at once: each is one job, and the queue splits any that is a list.
        links.forEach { downloader.enqueue(Task(url = it, preferences = preferences)) }
        hideDialog()
    }

    /** One job for a link that resolved to one item, the entry's own page when it has one. */
    private fun queueSingle(
        url: String,
        info: YoutubeDLInfo,
        preferences: DownloadUtil.DownloadPreferences,
    ) {
        val result = info as? PlaylistResult
        if (result == null) {
            downloader.enqueue(Task(url = url, preferences = preferences))
            return
        }
        TaskFactory.createWithPlaylistResult(url, listOf(1), result, preferences)
            .forEach(downloader::enqueue)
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
        refreshBasePreferences(selectedType = sheetTypeFor(action.urlList, action.preferredType))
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
        val pictureUrl =
            if (action.pictures) urlList?.firstOrNull() else urlList?.firstOrNull(::isDirectImageUrl)
        if (pictureUrl != null) {
            routeToGallery(urlList.orEmpty(), pictureUrl)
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

    private fun routeToGallery(urlList: List<String>, url: String) {
        mSheetValueFlow.update { SheetValue.Expanded }
        if (!NetworkPolicy.canStartDownloads()) {
            mSheetStateFlow.update { SheetState.Configure(urlList) }
        }
        mPendingGalleryFlow.value = Action.FetchGallery(url)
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
                        if (galleryMissFallsBackToVideo(action.url, message)) {
                            // No pictures here, but yt-dlp knows the page (a video post):
                            // hand it to the normal sheet instead of a dead end.
                            withContext(Dispatchers.Main) {
                                mSheetStateFlow.update { SheetState.Configure(listOf(action.url)) }
                            }
                            return@onFailure
                        }
                        val friendly =
                            if (isGalleryAuthError(message)) {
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
                    .onSuccess { resolved ->
                        withContext(Dispatchers.Main) {
                            pickOrQueueTracks(
                                "Spotify",
                                resolved.title,
                                resolved.tracks,
                                totalTracks = resolved.totalTracks,
                                truncated = resolved.truncated,
                            )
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

    /** Same rule as a yt-dlp list: one track queues at once, several open the picker. */
    private fun pickOrQueueTracks(
        provider: String,
        title: String,
        allTracks: List<SpotifyTrack>,
        totalTracks: Int = allTracks.size,
        truncated: Boolean = false,
    ) {
        // Unresolvable rows would arrive pre-checked and inflate the count of what will download.
        val (tracks, skipped) = partitionSelectableTracks(allTracks)
        if (tracks.size == 1) {
            downloadMetadataTracks(Action.DownloadMetadataTracks(provider, title, tracks))
            return
        }
        mSelectionStateFlow.update {
            SelectionState.MetadataTracks(
                provider = provider,
                playlistTitle = title,
                tracks = tracks,
                skipped = skipped,
                totalTracks = maxOf(totalTracks, allTracks.size),
                truncated = truncated,
            )
        }
        hideDialog()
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
                    isrc = track.isrc,
                    cover = track.cover,
                    trackNumber = track.trackNumber,
                    trackId = track.trackId,
                    deezerDurationMs = track.deezerDurationMs,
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
                            pickOrQueueTracks("Audible", bookTitle, tracks)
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
        stopPlaylistStream()
        mSelectionStateFlow.update { SelectionState.Idle }
    }

    /** Leaving the selection page stops a listing that is still running. */
    private fun stopPlaylistStream() {
        val job = playlistStream ?: return
        playlistStream = null
        if (job.isActive) {
            playlistStreamKey?.let { YoutubeDL.destroyProcessById(id = it) }
            job.cancel()
        }
        playlistStreamKey = null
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
        copy(sessionPreferences = sessionPreferences.withSubtitleState(downloadSubtitle = enabled))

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
        val subtitleEnabled =
            if (sessionPreferences.downloadSubtitle != basePreferences.downloadSubtitle) {
                sessionPreferences.downloadSubtitle
            } else {
                newBasePreferences.downloadSubtitle
            }
        val mergedSession =
            newBasePreferences
                .copy(
                    cookies =
                        if (sessionPreferences.cookies != basePreferences.cookies) {
                            sessionPreferences.cookies
                        } else {
                            newBasePreferences.cookies
                        },
                    createThumbnail =
                        if (sessionPreferences.createThumbnail != basePreferences.createThumbnail) {
                            sessionPreferences.createThumbnail
                        } else {
                            newBasePreferences.createThumbnail
                        },
                    embedThumbnail =
                        if (sessionPreferences.embedThumbnail != basePreferences.embedThumbnail) {
                            sessionPreferences.embedThumbnail
                        } else {
                            newBasePreferences.embedThumbnail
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
                .withSubtitleState(downloadSubtitle = subtitleEnabled)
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
private val IMAGE_EXTENSIONS = setOf("jpg", "jpeg", "png", "webp", "gif", "avif")

/** A link straight to an image file. A plain string check, so the video path pays nothing. */
internal fun isDirectImageUrl(url: String): Boolean {
    val path = url.substringBefore('#').substringBefore('?')
    if (!path.startsWith("http://") && !path.startsWith("https://")) return false
    val name = path.substringAfter("://").substringAfter('/', "")
    return name.substringAfterLast('.', "").lowercase() in IMAGE_EXTENSIONS
}

/** Paste from the Pictures tab: a link in the clipboard skips the video sheet. */
internal fun picturesPasteAction(clip: String?): DownloadDialogViewModel.Action.ShowSheet {
    val url = findURLsFromString(clip.orEmpty(), firstMatchOnly = true).firstOrNull()
    return DownloadDialogViewModel.Action.ShowSheet(urlList = url?.let(::listOf), pictures = url != null)
}

private val GALLERY_AUTH_ERROR =
    Regex("401|403|429|login required|login page|redirect to login|rate.?limit", RegexOption.IGNORE_CASE)

internal fun isGalleryAuthError(message: String): Boolean = GALLERY_AUTH_ERROR.containsMatchIn(message)

/**
 * A pictures lookup that found nothing goes to the normal video sheet when yt-dlp has an
 * extractor for the page. A login wall keeps its own message.
 */
internal fun galleryMissFallsBackToVideo(
    url: String,
    message: String,
    hasExtractor: (String) -> Boolean = PageIdentity::hasExtractor,
): Boolean = !isGalleryAuthError(message) && hasExtractor(url)

internal fun galleryCandidateUrl(urlList: List<String>?): String? =
    urlList?.firstOrNull { !isVideoFirstHost(it) }

/** The playlist fetch a format fetch turns into when its URL is a list. */
internal fun playlistActionFor(
    action: DownloadDialogViewModel.Action.FetchFormats
): DownloadDialogViewModel.Action.FetchPlaylist =
    DownloadDialogViewModel.Action.FetchPlaylist(
        url = action.url,
        preferences =
            action.preferences.copy(
                extractAudio = action.audioOnly,
                convertAudio = action.audioOnly && action.preferences.convertAudio,
            ),
        noPlaylist = true,
        formatChosen = true,
    )

/**
 * True when yt-dlp should be asked what the link is before anything is queued: a site it has an
 * extractor for. Unknown hosts and direct files go straight to the queue, which probes them and
 * splits any that turns out to be a list.
 */
internal fun resolvesBeforeQueue(url: String): Boolean {
    val web = url.startsWith("https://", ignoreCase = true) || url.startsWith("http://", ignoreCase = true)
    if (!web || DownloadUtil.isDirectMediaUrl(url)) return false
    return PageIdentity.hasExtractor(url) || !StreamClassifier.shouldPreflightUrl(url)
}

/** A single video, or a list yt-dlp answered with exactly one entry. */
internal fun YoutubeDLInfo.isSingleItem(): Boolean =
    this is VideoInfo || (this as? PlaylistResult)?.entries?.size == 1
