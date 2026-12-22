package com.sleeve.app.ui.page.downloadv2

import android.Manifest
import android.content.ClipboardManager
import android.content.Intent
import android.os.Build
import android.util.Log
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.ExperimentalSharedTransitionApi
import androidx.compose.animation.SharedTransitionLayout
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.AnimationState
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateTo
import androidx.compose.animation.core.spring
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.rememberSplineBasedDecay
import androidx.compose.foundation.LocalOverscrollFactory
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.calculateEndPadding
import androidx.compose.foundation.layout.calculateStartPadding
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.material.icons.automirrored.outlined.List
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.material3.windowsizeclass.WindowWidthSizeClass
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.snapshots.SnapshotStateMap
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.google.accompanist.permissions.ExperimentalPermissionsApi
import com.google.accompanist.permissions.isGranted
import com.google.accompanist.permissions.rememberPermissionState
import com.sleeve.app.App
import com.sleeve.app.R
import com.sleeve.app.download.BatchInfo
import com.sleeve.app.download.BatchOps
import com.sleeve.app.download.DownloaderV2
import com.sleeve.app.download.MatchCandidate
import com.sleeve.app.download.MatchOps
import com.sleeve.app.download.PostProcessing
import com.sleeve.app.download.SwapResult
import com.sleeve.app.download.Task
import com.sleeve.app.download.Task.DownloadState.Error
import com.sleeve.app.download.Task.DownloadState.Running
import com.sleeve.app.download.TaskKind
import com.sleeve.app.download.isBotCheckPausedBatch
import com.sleeve.app.ghostengine.GhostEngine
import com.sleeve.app.ui.common.HapticFeedback.slightHapticFeedback
import com.sleeve.app.ui.common.LocalWindowWidthState
import com.sleeve.app.ui.component.MediaListItem
import com.sleeve.app.ui.component.SealModalBottomSheet
import com.sleeve.app.ui.component.UpdateBanner
import com.sleeve.app.ui.page.download.NotificationPermissionDialog
import com.sleeve.app.ui.page.downloadv2.configure.Config
import com.sleeve.app.ui.page.downloadv2.configure.DialogScreen
import com.sleeve.app.ui.page.downloadv2.configure.DownloadDialog
import com.sleeve.app.ui.page.downloadv2.configure.DownloadDialogViewModel
import com.sleeve.app.ui.page.downloadv2.configure.DownloadDialogViewModel.Action
import com.sleeve.app.ui.page.downloadv2.configure.FormatPage
import com.sleeve.app.ui.page.downloadv2.configure.MetadataTracksPage
import com.sleeve.app.ui.page.downloadv2.configure.PendingMetered
import com.sleeve.app.ui.page.downloadv2.configure.PendingMeteredDialog
import com.sleeve.app.ui.page.downloadv2.configure.PlaylistSelectionPage
import com.sleeve.app.ui.page.downloadv2.configure.dialogScreen
import com.sleeve.app.ui.page.downloadv2.configure.picturesPasteAction
import com.sleeve.app.ui.page.downloadv2.configure.startsDownload
import com.sleeve.app.ui.svg.drawablevectors.download
import com.sleeve.app.util.DownloadType
import com.sleeve.app.util.DownloadUtil
import com.sleeve.app.util.FileUtil
import com.sleeve.app.util.NOTIFICATION
import com.sleeve.app.util.NetworkPolicy
import com.sleeve.app.util.PreferenceUtil
import com.sleeve.app.util.PreferenceUtil.getBoolean
import com.sleeve.app.util.PreferenceUtil.updateBoolean
import com.sleeve.app.util.ToastUtil
import com.sleeve.app.util.getErrorReport
import com.sleeve.app.util.isHttpOrSearchEntryUrl
import com.sleeve.app.util.makeToast
import kotlin.math.abs
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import org.koin.compose.koinInject

private const val TAG = "DownloadPageV2"

@OptIn(ExperimentalMaterial3Api::class, ExperimentalPermissionsApi::class)
@Composable
fun DownloadPageV2(
    modifier: Modifier = Modifier,
    onMenuOpen: (() -> Unit) = {},
    onOpenBrowser: () -> Unit = {},
    onOpenLibrary: () -> Unit = {},
    onOpenCookies: () -> Unit = {},
    dialogViewModel: DownloadDialogViewModel,
    downloader: DownloaderV2 = koinInject(),
) {
    val view = LocalView.current
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val clipboardManager = LocalClipboardManager.current
    val uriHandler = LocalUriHandler.current

    // Downloads notify progress/finish from DownloadService, but Android 13+
    // only shows those notifications after POST_NOTIFICATIONS is granted.
    // Nothing in the V2 flow ever asked for it, so the queue stayed silent.
    var showNotificationDialog by remember { mutableStateOf(false) }
    var logTask by remember { mutableStateOf<Task?>(null) }
    val reviewBatchId by dialogViewModel.matchReviewBatchFlow.collectAsStateWithLifecycle()
    val trippedBatches by downloader.trippedBatches.collectAsStateWithLifecycle()
    val notificationPermission =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            rememberPermissionState(permission = Manifest.permission.POST_NOTIFICATIONS) {
                    granted ->
                showNotificationDialog = false
                if (!granted) context.makeToast(R.string.permission_denied)
            }
        } else null

    var preferences by remember {
        mutableStateOf(DownloadUtil.DownloadPreferences.createFromPreferences())
    }

    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                NetworkPolicy.refreshCanStart()
                val latest = DownloadUtil.DownloadPreferences.createFromPreferences()
                preferences = latest
                dialogViewModel.updateConfigureSession { it.withBasePreferences(latest) }
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    val metered = remember { PendingMetered() }

    fun enqueueAction(action: Action) {
        if (
            action.startsDownload() &&
                NOTIFICATION.getBoolean() &&
                notificationPermission?.status?.isGranted == false
        ) {
            showNotificationDialog = true
        }
        dialogViewModel.postAction(action)
    }

    fun postAction(action: Action) {
        // One gate for both hosts: only actions that hand work to the pipeline
        // are parked, and "Don't allow" drops them without queueing.
        metered.post(action) { enqueueAction(action) }
    }

    val pendingGallery by dialogViewModel.pendingGalleryFlow.collectAsStateWithLifecycle()
    LaunchedEffect(pendingGallery) {
        val action = pendingGallery ?: return@LaunchedEffect
        dialogViewModel.consumePendingGallery()
        postAction(action)
    }

    DownloadPageImplV2(
        modifier = modifier,
        taskDownloadStateMap = downloader.getTaskStateMap(),
        downloadCallback = {
            view.slightHapticFeedback()
            preferences = DownloadUtil.DownloadPreferences.createFromPreferences()
            dialogViewModel.postAction(Action.ShowSheet())
        },
        onPastePlaylist = {
            view.slightHapticFeedback()
            preferences = DownloadUtil.DownloadPreferences.createFromPreferences()
            dialogViewModel.postAction(Action.ShowSheet(preferredType = DownloadType.Playlist))
        },
        onPastePictures = {
            view.slightHapticFeedback()
            preferences = DownloadUtil.DownloadPreferences.createFromPreferences()
            val clip =
                view.context.getSystemService(ClipboardManager::class.java)
                    ?.primaryClip
                    ?.takeIf { it.itemCount > 0 }
                    ?.getItemAt(0)
                    ?.coerceToText(view.context)
                    ?.toString()
            dialogViewModel.postAction(picturesPasteAction(clip))
        },
        onMenuOpen = onMenuOpen,
        onOpenBrowser = {
            view.slightHapticFeedback()
            onOpenBrowser()
        },
        onOpenLibrary = onOpenLibrary,
        onOpenCookies = onOpenCookies,
        trippedBatches = trippedBatches,
        onBatchStop = { batchId -> downloader.pauseBatch(batchId) },
        onBatchResume = { batchId -> downloader.resumeBatch(batchId) },
        onBatchAllowMetered = { taskIds -> downloader.allowMeteredOnce(taskIds) },
        onBatchDismiss = { batchId -> downloader.dismissBatch(batchId) },
        reviewBatchId = reviewBatchId,
        onReviewOpen = { batchId -> dialogViewModel.openMatchReview(batchId) },
        onReviewDismiss = { dialogViewModel.closeMatchReview() },
        onReviewAcceptAll = { batchId ->
            downloader.acknowledgeMatches(batchId)
            dialogViewModel.closeMatchReview()
        },
        onReviewSwap = { selections -> downloader.swapMatches(selections) },
        onReviewParts = { task, parts -> downloader.enqueueParts(task, parts) },
        onReviewSearchAgain = { task, query -> downloader.searchAgain(task, query) },
        onReviewOpenUrl = { url -> uriHandler.openUri(url) },
        showInterruptedRestore = downloader.interruptedRestore,
        onDismissInterruptedRestore = downloader::dismissInterruptedRestore,
    ) { task, action ->
        view.slightHapticFeedback()
        when (action) {
            UiAction.Cancel -> downloader.cancel(task)
            UiAction.Delete -> downloader.remove(task)
            UiAction.Resume -> downloader.restart(task)
            UiAction.Redownload -> downloader.redownload(task)
            is UiAction.CopyErrorReport -> {
                clipboardManager.setText(
                    AnnotatedString(getErrorReport(action.throwable, task.url, action.message))
                )
                context.makeToast(R.string.error_copied)
            }
            is UiAction.CopyVideoURL -> {
                clipboardManager.setText(AnnotatedString(action.url))
                context.makeToast(R.string.link_copied)
            }
            is UiAction.OpenFile -> {
                action.filePath?.let {
                    scope.launch {
                        FileUtil.openFile(path = it) {
                            context.makeToast(R.string.file_unavailable)
                        }
                    }
                }
            }
            is UiAction.RetryWithCookies -> {
                // A task's URL is replayed here, so search pseudo-URLs stay valid;
                // any other scheme never becomes a new task.
                if (isHttpOrSearchEntryUrl(action.url)) {
                    dialogViewModel.postAction(Action.ShowSheet(listOf(action.url)))
                } else {
                    Log.w(TAG, "ignored a retry whose URL is not http(s)")
                }
            }
            is UiAction.OpenThumbnailURL -> {
                uriHandler.openUri(action.url)
            }
            is UiAction.OpenVideoURL -> {
                uriHandler.openUri(action.url)
            }
            is UiAction.ShareFile -> {
                val shareTitle = context.getString(R.string.share)
                scope.launch {
                    FileUtil.createIntentForSharingFile(action.filePath)?.let {
                        context.startActivity(Intent.createChooser(it, shareTitle))
                    } ?: context.makeToast(R.string.file_unavailable)
                }
            }
            is UiAction.ShareRetainedFile -> {
                val shareTitle = context.getString(R.string.share)
                scope.launch {
                    FileUtil.createIntentForSharingFile(action.path)?.let {
                        context.startActivity(Intent.createChooser(it, shareTitle))
                    } ?: context.makeToast(R.string.file_unavailable)
                }
            }
            UiAction.ShowLogs -> logTask = task
            is UiAction.AllowMetered -> downloader.allowMeteredOnce(action.taskIds)
        }
    }

    logTask?.let { TaskLogDialog(task = it, onDismissRequest = { logTask = null }) }

    val sheetValue by dialogViewModel.sheetValueFlow.collectAsStateWithLifecycle()
    val state by dialogViewModel.sheetStateFlow.collectAsStateWithLifecycle()
    val configureSession by dialogViewModel.configureSessionFlow.collectAsStateWithLifecycle()

    val selectionState = dialogViewModel.selectionStateFlow.collectAsStateWithLifecycle().value

    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)

    // Composition has to outlive the hide animation, so it cannot simply follow
    // the flow value. A latch used to do that and could stay composed forever if
    // a hide completion was missed; this is an observation of what the sheet
    // actually is: shown while the flow is expanded, then until it is gone.
    val showDialog =
        sheetValue == DownloadDialogViewModel.SheetValue.Expanded || sheetState.isVisible

    LaunchedEffect(sheetValue) {
        if (sheetValue == DownloadDialogViewModel.SheetValue.Expanded) {
            preferences = DownloadUtil.DownloadPreferences.createFromPreferences()
        } else if (sheetValue == DownloadDialogViewModel.SheetValue.Hidden) {
            sheetState.hide()
        }
    }

    if (showNotificationDialog) {
        NotificationPermissionDialog(
            onDismissRequest = {
                showNotificationDialog = false
                NOTIFICATION.updateBoolean(false)
            },
            onPermissionGranted = { notificationPermission?.launchPermissionRequest() },
        )
    }

    PendingMeteredDialog(pending = metered)

    val screen = dialogScreen(sheetValue, state, selectionState)

    if (showDialog) {

        DownloadDialog(
            state = state,
            sheetState = sheetState,
            config = Config(),
            preferences = preferences,
            onPreferencesUpdate = { updated ->
                preferences = updated
                dialogViewModel.updateConfigureSession { it.withBasePreferences(updated) }
            },
            configureSession = configureSession,
            onConfigureSessionUpdate = dialogViewModel::updateConfigureSession,
            onActionPost = { postAction(it) },
        )
    }
    when (screen) {
        DialogScreen.Hidden, is DialogScreen.Sheet -> {}

        is DialogScreen.Format ->
            FormatPage(
                state = screen.state,
                onDismissRequest = { dialogViewModel.postAction(Action.Reset) },
            )

        is DialogScreen.Metadata ->
            MetadataTracksPage(
                state = screen.state,
                onDismissRequest = { dialogViewModel.postAction(Action.Reset) },
                onActionPost = { postAction(it) },
            )

        is DialogScreen.Playlist ->
            PlaylistSelectionPage(
                state = screen.state,
                onRetry = { dialogViewModel.postAction(it) },
                onDismissRequest = { dialogViewModel.postAction(Action.Reset) },
            )
    }
}

@Composable
private operator fun PaddingValues.plus(other: PaddingValues): PaddingValues {
    val layoutDirection = LocalLayoutDirection.current
    return PaddingValues(
        top = calculateTopPadding() + other.calculateTopPadding(),
        bottom = calculateBottomPadding() + other.calculateBottomPadding(),
        start =
            calculateStartPadding(layoutDirection) + other.calculateStartPadding(layoutDirection),
        end = calculateEndPadding(layoutDirection) + other.calculateEndPadding(layoutDirection),
    )
}

private const val HeaderSpacingDp = 28

@OptIn(ExperimentalMaterial3Api::class, ExperimentalSharedTransitionApi::class)
@Composable
fun DownloadPageImplV2(
    modifier: Modifier = Modifier,
    taskDownloadStateMap: SnapshotStateMap<Task, Task.State>,
    downloadCallback: () -> Unit = {},
    onPastePlaylist: () -> Unit = downloadCallback,
    onPastePictures: () -> Unit = downloadCallback,
    onMenuOpen: () -> Unit = {},
    onOpenBrowser: () -> Unit = {},
    onOpenLibrary: () -> Unit = {},
    onOpenCookies: () -> Unit = {},
    trippedBatches: Set<String> = emptySet(),
    onBatchStop: (String) -> Unit = {},
    onBatchResume: (String) -> Unit = {},
    onBatchAllowMetered: (Set<String>) -> Unit = {},
    onBatchDismiss: (String) -> Unit = {},
    reviewBatchId: String? = null,
    onReviewOpen: (String) -> Unit = {},
    onReviewDismiss: () -> Unit = {},
    onReviewAcceptAll: (String) -> Unit = {},
    onReviewSwap: suspend (List<Pair<Task, MatchCandidate>>) -> List<SwapResult> = { emptyList() },
    onReviewParts: suspend (Task, List<MatchCandidate>) -> Int = { _, _ -> 0 },
    onReviewSearchAgain: suspend (Task, String) -> Boolean = { _, _ -> false },
    onReviewOpenUrl: (String) -> Unit = {},
    showInterruptedRestore: Boolean = false,
    onDismissInterruptedRestore: () -> Unit = {},
    onActionPost: (Task, UiAction) -> Unit,
) {
    var activeFilter by remember { mutableStateOf(Filter.All) }
    var dismissedBatches by remember { mutableStateOf(PreferenceUtil.getDismissedBatches()) }
    var dismissTarget by remember { mutableStateOf<BatchInfo?>(null) }
    // Only collapsed ids are stored: a new batch opens expanded, and removing
    // an id is the same operation as expanding it, so "never touched" and
    // "expanded again" are one state.
    var collapsedBatches by remember { mutableStateOf(emptySet<String>()) }
    val liveBatchIds by
        remember {
            derivedStateOf {
                taskDownloadStateMap.keys.mapNotNullTo(mutableSetOf()) { it.batch?.id }
            }
        }
    // A tombstone only hides a batch while its songs are still in the queue;
    // once they are gone it is dead weight, so every membership change prunes.
    LaunchedEffect(liveBatchIds) {
        PreferenceUtil.pruneDismissedBatches(liveBatchIds)
        dismissedBatches = PreferenceUtil.getDismissedBatches()
    }
    val playlists by
        remember(activeFilter, dismissedBatches) {
            derivedStateOf {
                BatchOps.activityOrder(BatchOps.groups(taskDownloadStateMap, dismissedBatches))
            }
        }
    val hasAnySingleTasks by
        remember(taskDownloadStateMap) {
            derivedStateOf { taskDownloadStateMap.keys.any { it.batch == null } }
        }
    val tabCounts by
        remember(taskDownloadStateMap, playlists) {
            derivedStateOf { computeTabCounts(taskDownloadStateMap, playlists.size) }
        }
    val filteredMap by
        remember(activeFilter, taskDownloadStateMap) {
            derivedStateOf { taskDownloadStateMap.filter { tabShows(activeFilter, it.toPair()) } }
        }
    val canStartDownloads by NetworkPolicy.canStartFlow.collectAsStateWithLifecycle()
    val policyRevision by NetworkPolicy.policyRevisionFlow.collectAsStateWithLifecycle()
    val reducedMotion = rememberReducedMotion()
    // Shared X axis between tabs: the list slides in from the side of the tab it came from.
    val tabShift = remember { Animatable(0f) }
    var lastTabIndex by remember { mutableIntStateOf(tabAxisIndex(activeFilter)) }
    LaunchedEffect(activeFilter) {
        val index = tabAxisIndex(activeFilter)
        val direction = index.compareTo(lastTabIndex)
        lastTabIndex = index
        if (direction == 0 || reducedMotion) return@LaunchedEffect
        tabShift.snapTo(direction.toFloat())
        tabShift.animateTo(0f, spring(dampingRatio = 1f, stiffness = Spring.StiffnessMediumLow))
    }
    // Done also lists everything downloaded before the current queue, so the
    // old Library screen is only the full view (search, export, delete).
    // Read only while Done is open; the view model keeps one query alive across redraws.
    val historyViewModel: DownloadHistoryViewModel = viewModel()
    val history =
        if (activeFilter == Filter.Finished) {
            historyViewModel.history.collectAsStateWithLifecycle().value
        } else {
            emptyList()
        }
    val earlier =
        remember(history, filteredMap) {
            earlierDownloads(history, taskDownloadStateMap.toMap(), filteredMap.keys)
        }
    var openPlaylistId by rememberSaveable { mutableStateOf<String?>(null) }
    val sortedTasks by
        remember(activeFilter, taskDownloadStateMap, canStartDownloads, policyRevision) {
            derivedStateOf {
                sortTasksByUrgency(
                    entries = filteredMap.entries.map { it.key to it.value },
                    isMeteredParked = { task, state ->
                        NetworkPolicy.isMeteredParked(
                            state = state.downloadState,
                            canStart =
                                canStartDownloads && NetworkPolicy.canStartTask(task.id),
                        )
                    },
                )
            }
        }
    val counts by
        remember(activeFilter, taskDownloadStateMap) {
            derivedStateOf { contentCounts(filteredMap) }
        }
    val parkedIds by
        remember(taskDownloadStateMap, canStartDownloads, policyRevision) {
            derivedStateOf {
                meteredParkedIds(taskDownloadStateMap) { task, state ->
                    NetworkPolicy.isMeteredParked(
                        state = state.downloadState,
                        canStart = canStartDownloads && NetworkPolicy.canStartTask(task.id),
                    )
                }
            }
        }
    // Playlists live on their tab, picture albums on Pictures; both reuse the same card.
    val batchCards =
        when (activeFilter) {
            Filter.Playlist -> playlists
            Filter.Pictures -> galleryGroups(playlists)
            else -> emptyList()
        }
    val scope = rememberCoroutineScope()

    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = false)
    var selectedTask by remember { mutableStateOf<Task?>(null) }
    val view = LocalView.current

    fun showActionSheet(task: Task) {
        view.slightHapticFeedback()
        scope.launch {
            selectedTask = task
            delay(50)
            sheetState.show()
        }
    }

    // The sheet must close when its task leaves the queue. Watching the map's
    // size missed a remove-then-add that kept the count, which left the sheet
    // open on a task that no longer existed.
    LaunchedEffect(selectedTask) {
        val task = selectedTask ?: return@LaunchedEffect
        snapshotFlow { taskDownloadStateMap.containsKey(task) }.first { present -> !present }
        selectedTask = null
    }

    Scaffold(
        modifier = modifier.fillMaxSize().statusBarsPadding(),
        containerColor = MaterialTheme.colorScheme.surface,
        floatingActionButton = {
            FABs(
                modifier = Modifier,
                downloadCallback = downloadCallback,
            )
        },
    ) { windowInsetsPadding ->
        SharedTransitionLayout(modifier = Modifier.fillMaxSize()) {
            CompositionLocalProvider(LocalPlaylistTransition provides this) {
                val lazyListState = rememberLazyGridState()
                val isScrolling by remember { derivedStateOf { lazyListState.isScrollInProgress } }
                val windowWidthSizeClass = LocalWindowWidthState.current
                val spacerHeight =
                    with(LocalDensity.current) {
                        if (windowWidthSizeClass != WindowWidthSizeClass.Compact) 0f
                        else HeaderSpacingDp.dp.toPx()
                    }
                var headerOffset by remember { mutableFloatStateOf(spacerHeight) }
                var isGridView by rememberSaveable { mutableStateOf(true) }

                Column(
                    modifier =
                        Modifier.fillMaxSize()
                            .then(
                                if (windowWidthSizeClass != WindowWidthSizeClass.Compact) Modifier
                                else
                                    Modifier.nestedScroll(
                                        connection =
                                            TopBarNestedScrollConnection(
                                                maxOffset = spacerHeight,
                                                flingAnimationSpec = rememberSplineBasedDecay(),
                                                offset = { headerOffset },
                                                onOffsetUpdate = { headerOffset = it },
                                            )
                                    )
                            )
                ) {
                    CompositionLocalProvider(LocalOverscrollFactory provides null) {
                        Column(modifier = Modifier.fillMaxWidth()) {
                            Spacer(Modifier.height(with(LocalDensity.current) { headerOffset.toDp() }))
                            UpdateBanner(
                                modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
                                showFailure = false,
                            )
                            Header(
                                onMenuOpen = onMenuOpen,
                                onOpenBrowser = onOpenBrowser,
                                modifier = Modifier.padding(horizontal = 16.dp),
                            )
                            DownloadTabRow(
                                activeFilter = activeFilter,
                                tabCounts = tabCounts,
                                onSelect = { activeFilter = it },
                                onReselect = {
                                    scope.launch { lazyListState.animateScrollToItem(0) }
                                    scope.launch {
                                        AnimationState(initialValue = headerOffset).animateTo(spacerHeight) {
                                            headerOffset = value
                                        }
                                    }
                                },
                            )
                            Spacer(Modifier.height(8.dp))
                            // The slot is always 1.dp tall so the line appearing never nudges the list.
                            val listScrolled by remember {
                                derivedStateOf { lazyListState.canScrollBackward }
                            }
                            Box(Modifier.fillMaxWidth().height(1.dp)) {
                                if (listScrolled || (headerOffset <= 0.1f && spacerHeight > 0f)) {
                                    HorizontalDivider(thickness = 1.dp)
                                }
                            }
                        }

                        LazyVerticalGrid(
                            modifier =
                                Modifier.graphicsLayer {
                                    translationX = tabShift.value * 32.dp.toPx()
                                    alpha = 1f - abs(tabShift.value) * 0.5f
                                },
                            state = lazyListState,
                            columns = GridCells.Adaptive(240.dp),
                            contentPadding =
                                windowInsetsPadding +
                                    PaddingValues(start = 20.dp, end = 20.dp, bottom = 132.dp),
                            horizontalArrangement = Arrangement.spacedBy(24.dp),
                        ) {
                            // Restored as cancelled, not by the user: something stopped
                            // the service, and the exemption is the likely fix.
                            if (showInterruptedRestore) {
                                item(span = { GridItemSpan(maxLineSpan) }) {
                                    InterruptedRestoreHint(onDismiss = onDismissInterruptedRestore)
                                }
                            }

                            if (activeFilter == Filter.Playlist && playlists.isNotEmpty()) {
                                val inactiveBatchIds = inactivePlaylistBatchIds(playlists)
                                if (inactiveBatchIds.isNotEmpty()) {
                                    item(
                                        key = "playlist_clear_inactive_header",
                                        span = { GridItemSpan(maxLineSpan) },
                                    ) {
                                        Row(
                                            modifier =
                                                Modifier.fillMaxWidth().padding(top = 4.dp, bottom = 4.dp),
                                            horizontalArrangement = Arrangement.End,
                                            verticalAlignment = Alignment.CenterVertically,
                                        ) {
                                            TextButton(
                                                onClick = {
                                                    inactiveBatchIds.forEach { batchId ->
                                                        onBatchDismiss(batchId)
                                                        PreferenceUtil.dismissBatch(batchId, liveBatchIds)
                                                    }
                                                    dismissedBatches = dismissedBatches + inactiveBatchIds
                                                }
                                            ) {
                                                Text(stringResource(R.string.clear_inactive))
                                            }
                                        }
                                    }
                                }
                            }

                            if (parkedIds.isNotEmpty() && activeFilter != Filter.Finished) {
                                item(
                                    key = "metered_banner",
                                    span = { GridItemSpan(maxLineSpan) },
                                ) {
                                    MeteredBanner(
                                        waiting = parkedIds.size,
                                        onDownloadAnyway = { onBatchAllowMetered(parkedIds) },
                                    )
                                }
                            }

                            if (activeFilter.showsTaskCards && filteredMap.isNotEmpty()) {
                                item(span = { GridItemSpan(maxLineSpan) }) {
                                    val finishedTab = activeFilter == Filter.Finished
                                    val stoppedTab =
                                        activeFilter == Filter.All || activeFilter == Filter.Downloading
                                    val retryableCanceled =
                                        if (stoppedTab) {
                                            retryableCanceledTasks(filteredMap, ::shouldShowErrorRetry)
                                        } else {
                                            emptyList()
                                        }
                                    val clearableCanceled =
                                        if (stoppedTab) canceledTasksToClear(filteredMap)
                                        else emptyList()
                                    SubHeader(
                                        modifier = Modifier,
                                        videoCount = counts.video,
                                        audioCount = counts.audio,
                                        imageCount = counts.image,
                                        isGridView = isGridView,
                                        onToggleView = { isGridView = !isGridView },
                                        onClearFinished =
                                            if (finishedTab) {
                                                {
                                                    // Each removal mutates the state map
                                                    // this filter reads, so walk a copy.
                                                    filteredMap.entries
                                                        .filter { Filter.Finished.predict(it.toPair()) }
                                                        .forEach { onActionPost(it.key, UiAction.Delete) }
                                                }
                                            } else null,
                                        onRetryCanceled =
                                            if (
                                                stoppedTab && retryableCanceled.isNotEmpty()
                                            ) {
                                                {
                                                    retryableCanceled.forEach {
                                                        onActionPost(it, UiAction.Resume)
                                                    }
                                                }
                                            } else null,
                                        onClearCanceled =
                                            if (clearableCanceled.isNotEmpty()) {
                                                {
                                                    clearableCanceled.forEach {
                                                        onActionPost(it, UiAction.Delete)
                                                    }
                                                }
                                            } else null,
                                    )
                                }
                            }

                            if (activeFilter == Filter.Downloading) {
                                items(
                                    items = activePlaylistGroups(playlists),
                                    key = { "compact:${it.batch.id}" },
                                    span = { GridItemSpan(maxLineSpan) },
                                ) { group ->
                                    // Container transform: the card and the detail share bounds,
                                    // so opening grows this card into the screen and back.
                                    AnimatedVisibility(
                                        visible = openPlaylistId != group.batch.id,
                                        enter = fadeIn(),
                                        exit = fadeOut(),
                                        modifier = if (reducedMotion) Modifier else Modifier.animateItem(),
                                    ) {
                                        CompactPlaylistCard(
                                            batch = group.batch,
                                            entries = group.entries,
                                            onOpen = { openPlaylistId = group.batch.id },
                                            modifier =
                                                Modifier.padding(bottom = 12.dp)
                                                    .playlistBounds(group.batch.id, reducedMotion, this),
                                        )
                                    }
                                }
                            }
                            if (batchCards.isNotEmpty()) {
                                items(
                                    items = batchCards,
                                    key = { "batch:${it.batch.id}" },
                                    span = { GridItemSpan(maxLineSpan) },
                                ) { group ->
                                    val botCheckPaused =
                                        remember(group.batch.id, trippedBatches, group.entries) {
                                            isBotCheckPausedBatch(
                                                group.batch.id,
                                                trippedBatches,
                                                group.entries,
                                            )
                                        }
                                    PlaylistBatchCard(
                                        modifier =
                                            (if (reducedMotion) Modifier else Modifier.animateItem())
                                                .padding(bottom = 16.dp),
                                        batch = group.batch,
                                        entries = group.entries,
                                        expanded = group.batch.id !in collapsedBatches,
                                        botCheckPaused = botCheckPaused,
                                        onToggleExpanded = {
                                            collapsedBatches =
                                                if (group.batch.id in collapsedBatches)
                                                    collapsedBatches - group.batch.id
                                                else collapsedBatches + group.batch.id
                                        },
                                        onStop = { onBatchStop(group.batch.id) },
                                        onResume = { onBatchResume(group.batch.id) },
                                        onDismiss = { dismissTarget = group.batch },
                                        onReview = { onReviewOpen(group.batch.id) },
                                        onOpenCookies = onOpenCookies,
                                        onAllowMetered = onBatchAllowMetered,
                                        onSongClick = { showActionSheet(it) },
                                        onSongAction = { task, action -> onActionPost(task, action) },
                                        onOpen = { openPlaylistId = group.batch.id },
                                    )
                                }
                            }
                            if (activeFilter.showsTaskCards) {
                                if (isGridView) {
                                    items(
                                        items = sortedTasks,
                                        key = { (task, _) -> task.uiKey },
                                    ) { (task, state) ->
                                        val keptFile = retainedShareFile(state.downloadState)
                                        val running = state.downloadState as? Running
                                        // yt-dlp reports the merge/extract/tag steps as
                                        // log lines after the last byte arrived.
                                        val converting =
                                            running != null && PostProcessing.inProgress(running.progressText)
                                        val engineProgress =
                                            if (running != null && !converting) {
                                                val flow =
                                                    remember(task.id) {
                                                        GhostEngine.observeProgressFor(task.id)
                                                    }
                                                flow.collectAsStateWithLifecycle(initialValue = null).value
                                            } else null
                                        val liveTelemetry =
                                            if (running != null && !converting) {
                                                buildTransferTelemetryUi(
                                                    progress = engineProgress,
                                                    fallbackProgressText = running.progressText,
                                                    fallbackProgress = running.progress,
                                                )
                                            } else null
                                        val meteredParked =
                                            remember(
                                                task.id,
                                                state.downloadState,
                                                canStartDownloads,
                                                policyRevision,
                                            ) {
                                                NetworkPolicy.isMeteredParked(
                                                    state = state.downloadState,
                                                    canStart =
                                                        canStartDownloads &&
                                                            NetworkPolicy.canStartTask(task.id),
                                                )
                                            }
                                        val hasThumb = hasVisualThumbnail(state.viewState.thumbnailUrl)
                                        val omitStatePill =
                                            shouldOmitProgressPercentageInStatePill(
                                                downloadState = state.downloadState,
                                                hasLiveTelemetry = liveTelemetry != null,
                                            )
                                        with(TaskKind.cardViewState(task, state)) {
                                            VideoCardV2(
                                                modifier =
                                                    (if (reducedMotion) Modifier else Modifier.animateItem())
                                                        .padding(bottom = 16.dp),
                                                viewState = this,
                                                fallbackUrl = task.url,
                                                progress =
                                                    running
                                                        ?.progress
                                                        ?.takeIf { it >= 0f && !converting },
                                                postProcessing = converting,
                                                liveTelemetry = liveTelemetry,
                                                statusLine =
                                                    if (state.downloadState is Error) null
                                                    else statusLine(state.downloadState),
                                                statusText =
                                                    taskStatusText(
                                                        task = task,
                                                        state = state,
                                                        converting = converting,
                                                        meteredParked = meteredParked,
                                                        suppressTransferLine = liveTelemetry != null,
                                                    ),
                                                onStatusClick =
                                                    if (state.downloadState is Error) {
                                                        { showActionSheet(task) }
                                                    } else null,
                                                isAudio = TaskKind.isAudio(task, state),
                                                isImage = TaskKind.isImage(task, state),
                                                pauseMotion = isScrolling,
                                                footerContent =
                                                    taskFooterContent(
                                                        task = task,
                                                        state = state,
                                                        meteredParked = meteredParked,
                                                        keptFile = keptFile,
                                                        onActionPost = onActionPost,
                                                    ),
                                                actionButton = {
                                                    ActionButton(
                                                        modifier = Modifier,
                                                        downloadState = state.downloadState,
                                                        match = state.match,
                                                        compact = !hasThumb,
                                                        pauseMotion = isScrolling,
                                                        // The footer owns retry on a failed card.
                                                        showErrorRetry = false,
                                                    ) {
                                                        onActionPost(task, it)
                                                    }
                                                },
                                                stateIndicator =
                                                    if (omitStatePill) null
                                                    else {
                                                        {
                                                            CardStateIndicator(
                                                                modifier = Modifier,
                                                                downloadState = state.downloadState,
                                                                match = state.match,
                                                                outerPadding =
                                                                    if (hasThumb)
                                                                        PaddingValues(
                                                                            vertical = 12.dp,
                                                                            horizontal = 10.dp,
                                                                        )
                                                                    else PaddingValues(0.dp),
                                                            )
                                                        }
                                                    },
                                                onButtonClick = { showActionSheet(task) },
                                            )
                                        }
                                    }
                                } else {
                                    items(
                                        items = sortedTasks,
                                        key = { (task, _) -> task.uiKey },
                                        span = { GridItemSpan(maxLineSpan) },
                                    ) { (task, state) ->
                                        val keptFile = retainedShareFile(state.downloadState)
                                        val running = state.downloadState as? Running
                                        val converting =
                                            running != null && PostProcessing.inProgress(running.progressText)
                                        val engineProgress =
                                            if (running != null && !converting) {
                                                val flow =
                                                    remember(task.id) {
                                                        GhostEngine.observeProgressFor(task.id)
                                                    }
                                                flow.collectAsStateWithLifecycle(initialValue = null).value
                                            } else null
                                        val liveTelemetry =
                                            if (running != null && !converting) {
                                                buildTransferTelemetryUi(
                                                    progress = engineProgress,
                                                    fallbackProgressText = running.progressText,
                                                    fallbackProgress = running.progress,
                                                )
                                            } else null
                                        val meteredParked =
                                            remember(
                                                task.id,
                                                state.downloadState,
                                                canStartDownloads,
                                                policyRevision,
                                            ) {
                                                NetworkPolicy.isMeteredParked(
                                                    state = state.downloadState,
                                                    canStart =
                                                        canStartDownloads &&
                                                            NetworkPolicy.canStartTask(task.id),
                                                )
                                            }
                                        VideoListItem(
                                            modifier =
                                                (if (reducedMotion) Modifier else Modifier.animateItem())
                                                    .padding(bottom = 16.dp),
                                            viewState = TaskKind.cardViewState(task, state),
                                            fallbackUrl = task.url,
                                            stateIndicator = {
                                                ListItemStateText(
                                                    modifier = Modifier.padding(top = 3.dp),
                                                    downloadState = state.downloadState,
                                                    match = state.match,
                                                )
                                            },
                                            statusLine =
                                                if (state.downloadState is Error) null
                                                else statusLine(state.downloadState),
                                            statusText =
                                                taskStatusText(
                                                    task = task,
                                                    state = state,
                                                    converting = converting,
                                                    meteredParked = meteredParked,
                                                    suppressTransferLine = liveTelemetry != null,
                                                ),
                                            onStatusClick =
                                                if (state.downloadState is Error) {
                                                    { showActionSheet(task) }
                                                } else null,
                                            progress =
                                                running?.progress?.takeIf { it >= 0f && !converting },
                                            postProcessing = converting,
                                            liveTelemetry = liveTelemetry,
                                            isAudio = TaskKind.isAudio(task, state),
                                                isImage = TaskKind.isImage(task, state),
                                            pauseMotion = isScrolling,
                                            footerContent =
                                                taskFooterContent(
                                                    task = task,
                                                    state = state,
                                                    meteredParked = meteredParked,
                                                    keptFile = keptFile,
                                                    onActionPost = onActionPost,
                                                ),
                                            actionButton = {
                                                ActionButton(
                                                    modifier = Modifier,
                                                    downloadState = state.downloadState,
                                                    match = state.match,
                                                    compact = true,
                                                    pauseMotion = isScrolling,
                                                    // The footer owns retry on a failed card.
                                                    showErrorRetry = false,
                                                ) {
                                                    onActionPost(task, it)
                                                }
                                            },
                                            onButtonClick = { showActionSheet(task) },
                                        )
                                    }
                                }
                            }
                            if (activeFilter == Filter.Finished) {
                                if (earlier.isNotEmpty()) {
                                    item(key = "history_header", span = { GridItemSpan(maxLineSpan) }) {
                                        Row(
                                            modifier = Modifier.fillMaxWidth().padding(top = 8.dp),
                                            verticalAlignment = Alignment.CenterVertically,
                                        ) {
                                            Text(
                                                text = stringResource(R.string.earlier_downloads),
                                                style = MaterialTheme.typography.titleSmall,
                                                modifier = Modifier.weight(1f),
                                            )
                                            TextButton(onClick = onOpenLibrary) {
                                                Text(stringResource(R.string.see_all))
                                            }
                                        }
                                    }
                                    items(
                                        items = earlier,
                                        key = { "history_${it.id}" },
                                        span = { GridItemSpan(maxLineSpan) },
                                    ) { info ->
                                        MediaListItem(
                                            title = info.videoTitle,
                                            author = info.videoAuthor,
                                            thumbnailUrl = info.thumbnailUrl,
                                            videoPath = info.videoPath,
                                            videoUrl = info.videoUrl,
                                            onClick = {
                                                scope.launch {
                                                    FileUtil.openFile(path = info.videoPath) {
                                                        ToastUtil.makeToastSuspend(
                                                            App.context.getString(R.string.file_unavailable)
                                                        )
                                                    }
                                                }
                                            },
                                            onLongClick = onOpenLibrary,
                                            onShowContextMenu = onOpenLibrary,
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
                // Tabs never mix kinds: All is the single-download inbox, Playlist holds
                // playlists and books, state tabs filter singles. The empty states are the
                // only place a tab points at another one.
                val emptyState =
                    resolveEmptyState(
                        activeFilter = activeFilter,
                        filteredEmpty =
                            filteredMap.isEmpty() &&
                                !(activeFilter == Filter.Finished && earlier.isNotEmpty()) &&
                                !(activeFilter == Filter.Pictures && batchCards.isNotEmpty()),
                        hasAnySingleTasks = hasAnySingleTasks,
                        hasPlaylists = playlists.isNotEmpty(),
                    )
                // A card leaving the list is still fading out when the list reads empty, so the
                // empty view waits for it; it hides at once when content comes back.
                var settledEmptyState by remember { mutableStateOf(emptyState) }
                LaunchedEffect(emptyState, reducedMotion) {
                    if (emptyState != null && settledEmptyState == null && !reducedMotion) {
                        delay(EMPTY_STATE_SETTLE_MS)
                    }
                    settledEmptyState = emptyState
                }
                DownloadsEmptyState(
                    emptyState = settledEmptyState.takeIf { it == emptyState },
                    hasPlaylists = playlists.isNotEmpty(),
                    onPasteLink = downloadCallback,
                    onPastePlaylist = onPastePlaylist,
                    onPastePictures = onPastePictures,
                    onShowPlaylists = { activeFilter = Filter.Playlist },
                )
                val openGroup = playlists.firstOrNull { it.batch.id == openPlaylistId }
                PlaylistDetailOverlay(
                    openGroup = openGroup,
                    botCheckPaused =
                        openGroup?.let {
                            isBotCheckPausedBatch(it.batch.id, trippedBatches, it.entries)
                        } == true,
                    reducedMotion = reducedMotion,
                    onBack = { openPlaylistId = null },
                    onStop = onBatchStop,
                    onResume = onBatchResume,
                    onOpenCookies = onOpenCookies,
                    onSongClick = { showActionSheet(it) },
                    onSongAction = { task, action -> onActionPost(task, action) },
                )
            }
        }
    }
    // A nullable let, not an early return: a task removed while its sheet is
    // open must not stop the rest of the page (and its sheet state) composing.
    selectedTask?.let { task ->
        taskDownloadStateMap[task]?.let { taskState ->
            val (downloadState, _, viewState) = taskState
            SealModalBottomSheet(
                sheetState = sheetState,
                contentPadding = PaddingValues(),
                onDismissRequest = {
                    scope.launch { sheetState.hide() }.invokeOnCompletion { selectedTask = null }
                },
            ) {
                SheetContent(
                    task = task,
                    downloadState = downloadState,
                    viewState = viewState,
                    match = taskState.match,
                    onDismissRequest = {
                        scope.launch { sheetState.hide() }.invokeOnCompletion {
                            selectedTask = null
                        }
                    },
                    onActionPost = onActionPost,
                )
            }
        }
    }
    dismissTarget?.let { target ->
        AlertDialog(
            onDismissRequest = { dismissTarget = null },
            title = { Text(stringResource(R.string.dismiss_playlist)) },
            text = { Text(stringResource(R.string.dismiss_playlist_message)) },
            confirmButton = {
                TextButton(
                    onClick = {
                        onBatchDismiss(target.id)
                        PreferenceUtil.dismissBatch(target.id, liveBatchIds)
                        dismissedBatches = dismissedBatches + target.id
                        dismissTarget = null
                    }
                ) {
                    Text(stringResource(R.string.remove))
                }
            },
            dismissButton = {
                TextButton(onClick = { dismissTarget = null }) {
                    Text(stringResource(R.string.cancel))
                }
            },
        )
    }
    reviewBatchId?.let { batchId ->
        val group = playlists.firstOrNull { it.batch.id == batchId }
        val flagged = group?.let { MatchOps.flaggedEntries(it.entries) }.orEmpty()
        if (group == null || flagged.isEmpty()) {
            // Nothing left to review (acknowledged, dismissed, or swapped).
            LaunchedEffect(batchId) { onReviewDismiss() }
        } else {
            MatchReviewSheet(
                batch = group.batch,
                entries = group.entries,
                onDismissRequest = onReviewDismiss,
                onSwap = onReviewSwap,
                onDownloadParts = onReviewParts,
                onSearchAgain = onReviewSearchAgain,
                onOpenUrl = onReviewOpenUrl,
                onAcceptAll = { onReviewAcceptAll(batchId) },
            )
        }
    }
}
