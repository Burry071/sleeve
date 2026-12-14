package com.sleeve.app.ui.page.downloadv2.configure

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.selection.selectable
import androidx.compose.material.ModalBottomSheetValue
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.PlaylistAdd
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material3.Checkbox
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.PlainTooltip
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TooltipBox
import androidx.compose.material3.TooltipDefaults
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.material3.rememberTooltipState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.toMutableStateList
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.sleeve.app.R
import com.sleeve.app.download.DownloaderV2
import com.sleeve.app.download.TaskFactory
import com.sleeve.app.ui.common.HapticFeedback.slightHapticFeedback
import com.sleeve.app.ui.component.PlaylistItem
import com.sleeve.app.ui.component.SealModalBottomSheet
import com.sleeve.app.ui.component.SealModalBottomSheetM2Variant
import com.sleeve.app.ui.page.download.PlaylistSelectionDialog
import com.sleeve.app.ui.page.downloadv2.configure.DownloadDialogViewModel.SelectionState
import com.sleeve.app.ui.page.settings.format.AudioQuickSettingsDialog
import com.sleeve.app.ui.page.settings.format.VideoQuickSettingsDialog
import com.sleeve.app.util.AUDIO_CONVERSION_FORMAT
import com.sleeve.app.util.AUDIO_CONVERT
import com.sleeve.app.util.AUDIO_FORMAT
import com.sleeve.app.util.AUDIO_QUALITY
import com.sleeve.app.util.DownloadType.Audio
import com.sleeve.app.util.DownloadType.Video
import com.sleeve.app.util.DownloadUtil
import com.sleeve.app.util.PLAYLIST_NUMBERING
import com.sleeve.app.util.PlaylistResult
import com.sleeve.app.util.PreferenceUtil.getBoolean
import com.sleeve.app.util.PreferenceUtil.updateBoolean
import com.sleeve.app.util.PreferenceUtil.updateInt
import com.sleeve.app.util.USE_CUSTOM_AUDIO_PRESET
import com.sleeve.app.util.VIDEO_FORMAT
import com.sleeve.app.util.VIDEO_QUALITY
import kotlinx.coroutines.launch
import org.koin.compose.koinInject

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun PlaylistSelectionPage(
    state: SelectionState.PlaylistSelection,
    downloader: DownloaderV2 = koinInject(),
    onRetry: (DownloadDialogViewModel.Action.FetchPlaylist) -> Unit = {},
    onDismissRequest: () -> Unit = {},
) {
    // Keyed on the listing, not the state: a new snapshot arrives every 250 ms while rows
    // stream in, and the user's choices must survive it.
    val listingKey = listingKey(state.result)
    var preferences by remember(listingKey) {
        mutableStateOf(
            if (state.preferences == DownloadUtil.DownloadPreferences.EMPTY) {
                DownloadUtil.DownloadPreferences.createFromPreferences()
            } else {
                state.preferences
            }
        )
    }
    var showVideoPresetDialog by remember { mutableStateOf(false) }
    var showAudioPresetDialog by remember { mutableStateOf(false) }
    val metered = remember { PendingMetered() }

    var taskList by remember { mutableStateOf(emptyList<TaskFactory.TaskWithState>()) }

    val sheetState =
        androidx.compose.material.rememberModalBottomSheetState(
            initialValue = ModalBottomSheetValue.Hidden,
            skipHalfExpanded = true,
        )

    LaunchedEffect(listingKey) { sheetState.show() }
    val scope = rememberCoroutineScope()
    val onBack: () -> Unit = {
        scope.launch { sheetState.hide() }.invokeOnCompletion { onDismissRequest() }
    }

    BackHandler(onBack = onBack)

    var showConfigurationSheet by remember { mutableStateOf(false) }

    val configureSheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)

    SealModalBottomSheetM2Variant(sheetState = sheetState, sheetGesturesEnabled = false) {
        PlaylistSelectionPageImpl(
            result = state.result,
            loading = state.loading,
            stopped = state.stopped,
            onRetry = state.retry?.let { retry -> { onRetry(retry) } },
            onDismissRequest = onBack,
        ) { picked ->
            if (state.formatChosen) {
                // Audio or Video was picked before the list loaded; every entry takes it.
                metered.postDownload {
                    TaskFactory.stampBatch(
                            tasks = picked,
                            preferences = preferences,
                            batch = TaskFactory.listBatch(state.result),
                            numbering = PLAYLIST_NUMBERING.getBoolean(),
                        )
                        .forEach(downloader::enqueue)
                    onBack()
                }
            } else {
                taskList = picked
                showConfigurationSheet = true
            }
        }
    }

    val onDismissConfigurationSheet: () -> Unit = {
        scope
            .launch { configureSheetState.hide() }
            .invokeOnCompletion { showConfigurationSheet = false }
    }

    if (showConfigurationSheet) {

        SealModalBottomSheet(
            sheetState = configureSheetState,
            contentPadding = PaddingValues(),
            onDismissRequest = onDismissConfigurationSheet,
        ) {
            ConfigurePagePlaylistVariant(
                modifier = Modifier,
                initialDownloadType = if (preferences.extractAudio) Audio else Video,
                initialSplitByChapter = preferences.splitByChapter,
                preferences = preferences,
                onPresetEdit = { type ->
                    when (type) {
                        Audio -> showAudioPresetDialog = true

                        Video -> showVideoPresetDialog = true

                        else -> {}
                    }
                },
                onDismissRequest = onDismissConfigurationSheet,
                onDownload = { downloadPreferences ->
                    metered.postDownload {
                        TaskFactory
                            .stampBatch(
                                tasks = taskList,
                                preferences = downloadPreferences,
                                batch = TaskFactory.listBatch(state.result),
                                numbering = PLAYLIST_NUMBERING.getBoolean(),
                            )
                            .forEach(downloader::enqueue)
                        onDismissConfigurationSheet()
                        onBack()
                    }
                },
            )
        }
    }

    PendingMeteredDialog(pending = metered)

    if (showVideoPresetDialog) {
        var res by remember(preferences) { mutableIntStateOf(preferences.videoResolution) }
        var format by remember(preferences) { mutableIntStateOf(preferences.videoFormat) }

        VideoQuickSettingsDialog(
            videoResolution = res,
            videoFormatPreference = format,
            onResolutionSelect = { res = it },
            onFormatSelect = { format = it },
            onDismissRequest = { showVideoPresetDialog = false },
            onSave = {
                VIDEO_FORMAT.updateInt(format)
                VIDEO_QUALITY.updateInt(res)
                preferences =
                    preferences.copy(videoFormat = format, videoResolution = res)
            },
        )
    }

    if (showAudioPresetDialog) {
        var quality by remember(preferences) { mutableIntStateOf(preferences.audioQuality) }
        var customPreset by
            remember(preferences) { mutableStateOf(preferences.useCustomAudioPreset) }
        var conversionFmt by
            remember(preferences) { mutableIntStateOf(preferences.audioConvertFormat) }
        var convertAudio by remember(preferences) { mutableStateOf(preferences.convertAudio) }
        var preferredFormat by remember(preferences) { mutableIntStateOf(preferences.audioFormat) }

        AudioQuickSettingsDialog(
            modifier = Modifier,
            preferences = preferences,
            audioQuality = quality,
            onQualitySelect = { quality = it },
            useCustomAudioPreset = customPreset,
            onCustomPresetToggle = { customPreset = it },
            convertAudio = convertAudio,
            onConvertToggled = { convertAudio = it },
            conversionFormat = conversionFmt,
            onConversionSelect = { conversionFmt = it },
            preferredFormat = preferredFormat,
            onPreferredSelect = { preferredFormat = it },
            onDismissRequest = { showAudioPresetDialog = false },
            onSave = {
                AUDIO_QUALITY.updateInt(quality)
                USE_CUSTOM_AUDIO_PRESET.updateBoolean(customPreset)
                AUDIO_CONVERSION_FORMAT.updateInt(conversionFmt)
                AUDIO_CONVERT.updateBoolean(convertAudio)
                AUDIO_FORMAT.updateInt(preferredFormat)
                preferences =
                    preferences.copy(
                        audioQuality = quality,
                        useCustomAudioPreset = customPreset,
                        audioConvertFormat = conversionFmt,
                        convertAudio = convertAudio,
                        audioFormat = preferredFormat,
                    )
            },
        )
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun PlaylistSelectionPageImpl(
    result: PlaylistResult,
    loading: Boolean = false,
    stopped: Boolean = false,
    onRetry: (() -> Unit)? = null,
    onDismissRequest: () -> Unit = {},
    onConfirmSelection: (List<TaskFactory.TaskWithState>) -> Unit,
) {
    val view = LocalView.current

    val selectedItems =
        rememberSaveable(
            saver =
                listSaver<MutableList<Int>, Int>(
                    save = {
                        if (it.isNotEmpty()) {
                            it.toList()
                        } else {
                            emptyList()
                        }
                    },
                    restore = { it.toMutableStateList() },
                )
        ) {
            mutableStateListOf()
        }
    val scrollBehavior = TopAppBarDefaults.pinnedScrollBehavior()
    var showDialog by remember { mutableStateOf(false) }
    val playlistCount = result.entries?.size ?: 0
    // Every song arrives ticked until the user clears the list with Select all.
    var allCleared by rememberSaveable { mutableStateOf(false) }
    var countSeen by rememberSaveable { mutableStateOf(0) }
    LaunchedEffect(playlistCount) {
        val ticked = ticksForNewRows(selectedItems.toList(), countSeen, playlistCount, allCleared)
        if (ticked.size != selectedItems.size) {
            selectedItems.clear()
            selectedItems.addAll(ticked)
        }
        countSeen = playlistCount
    }

    Scaffold(
        modifier = Modifier.fillMaxSize().nestedScroll(scrollBehavior.nestedScrollConnection),
        topBar = {
            TopAppBar(
                title = {
                    Text(
                        text =
                            if (selectedItems.isEmpty())
                                stringResource(id = R.string.download_playlist)
                            else
                                stringResource(id = R.string.selected_item_count)
                                    .format(selectedItems.size),
                        style = MaterialTheme.typography.titleMedium.copy(fontSize = 18.sp),
                    )
                },
                navigationIcon = {
                    IconButton(onClick = onDismissRequest) {
                        Icon(Icons.Outlined.Close, stringResource(R.string.close))
                    }
                },
                actions = {
                    TextButton(
                        modifier = Modifier.padding(end = 8.dp),
                        onClick = {
                            view.slightHapticFeedback()
                            onConfirmSelection(
                                TaskFactory.createWithPlaylistResult(
                                    playlistUrl =
                                        result.originalUrl ?: result.webpageUrl.toString(),
                                    indexList = selectedItems,
                                    playlistResult = result,
                                    preferences = DownloadUtil.DownloadPreferences.EMPTY,
                                )
                            )
                        },
                        // Downloading mid-listing would take only the rows seen so far.
                        enabled = !loading && selectedItems.isNotEmpty(),
                    ) {
                        Text(
                            text =
                                if (loading) stringResource(R.string.playlist_loading_count, playlistCount)
                                else stringResource(R.string.start_download)
                        )
                    }
                },
                scrollBehavior = scrollBehavior,
            )
        },
        bottomBar = {
            Column(
                modifier = Modifier.fillMaxWidth().padding(bottom = 4.dp).navigationBarsPadding(),
                verticalArrangement = Arrangement.Center,
            ) {
                HorizontalDivider(modifier = Modifier.fillMaxWidth())
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Row(
                        modifier =
                            Modifier.selectable(
                                selected =
                                    selectedItems.size == playlistCount && selectedItems.size != 0,
                                indication = null,
                                interactionSource = remember { MutableInteractionSource() },
                                onClick = {
                                    view.slightHapticFeedback()
                                    if (selectedItems.size == playlistCount) {
                                        selectedItems.clear()
                                        allCleared = true
                                    } else {
                                        selectedItems.clear()
                                        selectedItems.addAll(1..playlistCount)
                                        allCleared = false
                                    }
                                },
                            ),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Checkbox(
                            modifier = Modifier.padding(16.dp),
                            checked =
                                selectedItems.size == playlistCount && selectedItems.size != 0,
                            onCheckedChange = null,
                        )
                        Text(
                            text = stringResource(R.string.select_all),
                            style = MaterialTheme.typography.labelLarge,
                        )
                    }
                    Spacer(modifier = Modifier.weight(1f))
                    IconButton(
                        modifier = Modifier.padding(end = 4.dp),
                        onClick = {
                            view.slightHapticFeedback()

                            showDialog = true
                        },
                    ) {
                        Icon(
                            imageVector = Icons.AutoMirrored.Outlined.PlaylistAdd,
                            contentDescription = stringResource(R.string.download_range_selection),
                        )
                    }
                }
            }
        },
    ) { paddings ->
        Column(modifier = Modifier.padding(paddings)) {
            if (loading) {
                LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
            }
            if (stopped) {
                Surface(
                    color = MaterialTheme.colorScheme.errorContainer,
                    contentColor = MaterialTheme.colorScheme.onErrorContainer,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Row(
                        modifier = Modifier.padding(start = 16.dp, end = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = stringResource(R.string.playlist_listing_stopped, playlistCount),
                            style = MaterialTheme.typography.bodyMedium,
                            modifier = Modifier.weight(1f).padding(vertical = 12.dp),
                        )
                        if (onRetry != null) {
                            TextButton(onClick = onRetry) { Text(stringResource(R.string.retry)) }
                        }
                    }
                }
            }
            LazyColumn {
                item {
                    Text(
                        modifier = Modifier.padding(16.dp),
                        text =
                            stringResource(R.string.download_selection_desc).format(result.title),
                        style = MaterialTheme.typography.bodySmall,
                    )
                }

                itemsIndexed(items = result.entries ?: emptyList()) { indexFromZero, entry ->
                    val index = indexFromZero + 1
                    TooltipBox(
                        state = rememberTooltipState(),
                        positionProvider = TooltipDefaults.rememberTooltipPositionProvider(),
                        tooltip = { PlainTooltip { Text(text = entry.title ?: index.toString()) } },
                    ) {
                        PlaylistItem(
                            modifier = Modifier.padding(horizontal = 12.dp),
                            imageModel = entry.thumbnails?.lastOrNull()?.url ?: "",
                            title = entry.title ?: index.toString(),
                            author =
                                entry.channel
                                    ?: entry.uploader
                                    ?: result.channel
                                    ?: result.uploader,
                            selected = selectedItems.contains(index),
                            onClick = {
                                if (selectedItems.contains(index)) selectedItems.remove(index)
                                else selectedItems.add(index)
                            },
                        )
                    }
                }
            }
        }
    }
    if (showDialog) {
        PlaylistSelectionDialog(
            playlistInfo = result,
            onDismissRequest = { showDialog = false },
            onConfirm = {
                selectedItems.clear()
                selectedItems.addAll(it)
            },
        )
    }
}

/**
 * Selection after the listing grows from [oldCount] to [newCount] rows: new rows arrive ticked,
 * unless the user cleared the list with Select all.
 */
internal fun ticksForNewRows(selected: List<Int>, oldCount: Int, newCount: Int, allCleared: Boolean): List<Int> =
    if (allCleared || newCount <= oldCount) selected else selected + ((oldCount + 1)..newCount)

/** Stays the same for every snapshot of one listing. */
internal fun listingKey(result: PlaylistResult): String? = result.originalUrl ?: result.webpageUrl
