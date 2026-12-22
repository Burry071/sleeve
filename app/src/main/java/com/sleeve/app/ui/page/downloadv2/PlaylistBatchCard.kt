package com.sleeve.app.ui.page.downloadv2

import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.automirrored.outlined.PlaylistPlay
import androidx.compose.material.icons.outlined.AutoStories
import androidx.compose.material.icons.outlined.ExpandLess
import androidx.compose.material.icons.outlined.ExpandMore
import androidx.compose.material.icons.outlined.MoreVert
import androidx.compose.material.icons.rounded.Warning
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.sleeve.app.R
import com.sleeve.app.download.BatchGroup
import com.sleeve.app.download.BatchInfo
import com.sleeve.app.download.BatchOps
import com.sleeve.app.download.MatchOps
import com.sleeve.app.download.MatchPhase
import com.sleeve.app.download.Task
import com.sleeve.app.download.Task.DownloadState.Completed
import com.sleeve.app.download.Task.DownloadState.ReadyWithInfo
import com.sleeve.app.download.Task.DownloadState.Running
import com.sleeve.app.download.isOpen
import com.sleeve.app.download.phase
import com.sleeve.app.ui.common.AsyncImageImpl
import com.sleeve.app.ui.common.LocalDarkTheme
import com.sleeve.app.ui.theme.StatusTone
import com.sleeve.app.ui.theme.container
import com.sleeve.app.ui.theme.onContainer
import com.sleeve.app.util.FileUtil
import com.sleeve.app.util.NetworkPolicy
import java.net.URLEncoder

/**
 * "Title — Author": the requested catalogue song, never the picked video's
 * title. `authors` outranks `artist` because an audiobook's artist field is the
 * narrator, which reads as the byline when shown first.
 */
internal fun metadataTitle(track: Task.TypeInfo.MetadataTrack): String =
    listOf(track.title, track.authors.ifBlank { track.artist })
        .map { it.trim() }
        .filter { it.isNotEmpty() }
        .joinToString(" — ")

/** The catalogue title for a metadata task, or null for ordinary URL shares. */
internal fun Task.metadataTitle(): String? =
    (type as? Task.TypeInfo.MetadataTrack)?.let(::metadataTitle)

/** The picker's pre-filled search terms: the catalogue title and byline. */
internal fun metadataQuery(track: Task.TypeInfo.MetadataTrack): String =
    listOf(track.title, track.authors.ifBlank { track.artist })
        .map { it.trim() }
        .filter { it.isNotEmpty() }
        .joinToString(" ")

/**
 * The catalogue page a book can be opened on, or null when the provider has
 * none. A search URL, not a product page: the task keeps no product id, so
 * this lands the user on the provider's own results for the same title.
 */
internal fun cataloguePageUrl(track: Task.TypeInfo.MetadataTrack): String? {
    if (!track.provider.equals("Audible", ignoreCase = true)) return null
    val terms = metadataQuery(track).takeIf { it.isNotBlank() } ?: return null
    return "https://www.audible.com/search?keywords=" +
        URLEncoder.encode(terms, "UTF-8").replace("+", "%20")
}

/** True when at least one row can actually resume (held books are excluded). */
internal fun hasResumableBatchEntries(entries: List<Pair<Task, Task.State>>): Boolean =
    BatchOps.resumeTargets(entries).isNotEmpty()

/**
 * True when every resumable entry in this batch is an [Task.DownloadState.Error],
 * so the primary recovery label reads "Retry" rather than "Resume".
 */
internal fun batchResumeActionIsRetry(entries: List<Pair<Task, Task.State>>): Boolean {
    val targetIds = BatchOps.resumeTargets(entries).mapTo(mutableSetOf()) { it.id }
    if (targetIds.isEmpty()) return false
    return entries
        .filter { (task, _) -> task.id in targetIds }
        .all { (_, state) -> state.downloadState is Task.DownloadState.Error }
}

/**
 * Single-book / single-track batches collapse into one unified card so the book
 * title and status badge are never repeated in both a header and a child row.
 */
internal fun shouldCollapseSingleEntryBatch(entries: List<Pair<Task, Task.State>>): Boolean =
    entries.size == 1

/**
 * Held matches cannot resume until a source is picked in the review sheet, so
 * suppress the disabled download circle beside the primary Pick match CTA.
 */
internal fun shouldShowRowActionButton(
    downloadState: Task.DownloadState,
    matchPhase: MatchPhase,
): Boolean = !(downloadState is Task.DownloadState.Canceled && matchPhase == MatchPhase.Held)

/**
 * A queued or running song shows only its status; the playlist card has the group actions.
 * Resume, retry and open stay on stopped, failed or finished songs.
 */
internal fun shouldShowRowCircle(
    downloadState: Task.DownloadState,
    matchPhase: MatchPhase,
): Boolean =
    shouldShowRowActionButton(downloadState, matchPhase) &&
        !BatchOps.isUnfinished(downloadState) &&
        // A paused song is resumed from the card's Resume, so its row keeps only the Paused chip.
        (downloadState as? Task.DownloadState.Canceled)?.paused != true

/**
 * One playlist download: a summary header with batch actions and compact song
 * rows that reuse the single-download card's state pill and action button, so
 * colours, animations, and typography stay identical.
 */
@Composable
fun PlaylistBatchCard(
    modifier: Modifier = Modifier,
    batch: BatchInfo,
    entries: List<Pair<Task, Task.State>>,
    expanded: Boolean,
    botCheckPaused: Boolean = false,
    onToggleExpanded: () -> Unit,
    onStop: () -> Unit,
    onResume: () -> Unit,
    onDismiss: () -> Unit,
    onReview: () -> Unit,
    onOpenCookies: () -> Unit = {},
    onAllowMetered: (Set<String>) -> Unit = {},
    onSongClick: (Task) -> Unit,
    onSongAction: (Task, UiAction) -> Unit,
    onOpen: (() -> Unit)? = null,
) {
    val summary = remember(entries) { BatchOps.summary(entries) }
    val canResume = remember(entries) { hasResumableBatchEntries(entries) }
    val useRetryLabel = remember(entries) { batchResumeActionIsRetry(entries) }
    val reviewCount = remember(entries) { MatchOps.reviewCount(entries) }
    val canStartDownloads by NetworkPolicy.canStartFlow.collectAsStateWithLifecycle()
    // Rows the metered gate parked (both Idle and ReadyWithInfo). Empty on Wi-Fi,
    // or once a permit covers them, so the one-tap rescue only appears when it
    // can actually help.
    val parkedIds =
        remember(entries, canStartDownloads) {
            entries
                .filter { (task, state) ->
                    NetworkPolicy.isMeteredParked(
                        state = state.downloadState,
                        canStart = canStartDownloads && NetworkPolicy.canStartTask(task.id),
                    )
                }
                .mapTo(mutableSetOf()) { it.first.id }
        }
    val singleEntry = remember(entries) { if (shouldCollapseSingleEntryBatch(entries)) entries.first() else null }
    val containerColor =
        MaterialTheme.colorScheme.run {
            if (LocalDarkTheme.current.isDarkTheme()) surfaceContainer else surfaceContainerLowest
        }
    var menuExpanded by remember { mutableStateOf(false) }

    if (singleEntry != null) {
        val (task, state) = singleEntry
        val phase = state.match.phase
        val skipped = state.match?.skipped == true
        val progress = (state.downloadState as? Running)?.progress?.takeIf { it >= 0f }
        val meteredParked = task.id in parkedIds
        val status = statusLine(state.downloadState)
        val statusCopy =
            if (meteredParked) stringResource(R.string.download_waiting_wifi)
            else statusText(state.downloadState)
        val warning = (state.downloadState as? Completed)?.warning.orEmpty()
        val reviewVisible = MatchOps.reviewVisible(entries)

        Card(
            modifier = modifier.fillMaxWidth(),
            shape = MaterialTheme.shapes.large,
            colors = CardDefaults.cardColors(containerColor = containerColor),
        ) {
            Column(
                modifier =
                    Modifier.fillMaxWidth()
                        .clickable { onSongClick(task) }
                        .padding(start = 16.dp, top = 14.dp, end = 8.dp, bottom = 14.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Box(
                        modifier =
                            Modifier.size(44.dp)
                                .clip(MaterialTheme.shapes.medium)
                                .background(MaterialTheme.colorScheme.surfaceContainerHigh),
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(
                            imageVector = Icons.Outlined.AutoStories,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.size(22.dp),
                        )
                    }
                    Column(modifier = Modifier.weight(1f).padding(start = 12.dp, end = 4.dp)) {
                        Text(
                            text =
                                task.metadataTitle()?.takeIf { it.isNotBlank() }
                                    ?: batch.title.ifBlank { stringResource(R.string.playlist) },
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                        )
                        if (statusCopy != null || status != null) {
                            Text(
                                text = statusCopy ?: stringResource(status!!),
                                modifier = Modifier.padding(top = 2.dp),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                    Box {
                        IconButton(onClick = { menuExpanded = true }) {
                            Icon(
                                imageVector = Icons.Outlined.MoreVert,
                                contentDescription = stringResource(R.string.show_more_actions),
                                modifier = Modifier.size(20.dp),
                            )
                        }
                        DropdownMenu(
                            expanded = menuExpanded,
                            onDismissRequest = { menuExpanded = false },
                        ) {
                            DropdownMenuItem(
                                text = { Text(stringResource(R.string.dismiss_playlist)) },
                                onClick = {
                                    menuExpanded = false
                                    onDismiss()
                                },
                            )
                        }
                    }
                }

                if (progress != null) {
                    LinearProgressIndicator(
                        progress = { progress },
                        modifier = Modifier.fillMaxWidth().padding(top = 10.dp, end = 8.dp),
                    )
                }

                Row(
                    modifier = Modifier.fillMaxWidth().padding(top = 10.dp, end = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    if (phase.isOpen) {
                        MatchStatusBadge(phase = phase, skipped = skipped)
                    } else if (warning.isNotBlank()) {
                        IncompleteBadge()
                    } else {
                        CardStateIndicator(
                            downloadState = state.downloadState,
                            match = state.match,
                            outerPadding = PaddingValues(0.dp),
                        )
                    }
                    Spacer(modifier = Modifier.weight(1f))
                    when {
                        reviewVisible -> {
                            FilledTonalButton(onClick = onReview) {
                                Text(
                                    stringResource(
                                        if (phase == MatchPhase.Held) R.string.pick_match
                                        else R.string.review_match
                                    )
                                )
                            }
                        }
                        parkedIds.isNotEmpty() -> {
                            FilledTonalButton(onClick = { onAllowMetered(parkedIds) }) {
                                Text(stringResource(R.string.download_anyway))
                            }
                        }
                        summary.unfinished > 0 -> {
                            TextButton(onClick = onStop) { Text(stringResource(R.string.pause)) }
                        }
                        canResume -> {
                            FilledTonalButton(onClick = onResume) {
                                Text(
                                    stringResource(
                                        if (useRetryLabel) R.string.retry else R.string.resume
                                    )
                                )
                            }
                        }
                        shouldShowRowActionButton(state.downloadState, phase) -> {
                            ActionButton(
                                downloadState = state.downloadState,
                                match = state.match,
                                compact = true,
                                onActionPost = { onSongAction(task, it) },
                            )
                        }
                    }
                }
            }
        }
        return
    }

    Card(
        modifier = modifier.fillMaxWidth(),
        shape = MaterialTheme.shapes.large,
        colors = CardDefaults.cardColors(containerColor = containerColor),
    ) {
        Column {
            Row(
                modifier =
                    Modifier.fillMaxWidth()
                        .clickable(onClick = onToggleExpanded)
                        .padding(horizontal = 16.dp, vertical = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(
                    imageVector = Icons.AutoMirrored.Outlined.PlaylistPlay,
                    contentDescription = null,
                    modifier = Modifier.size(20.dp),
                )
                Column(modifier = Modifier.weight(1f).padding(start = 12.dp)) {
                    Text(
                        text = batch.title.ifBlank { stringResource(R.string.playlist) },
                        style = MaterialTheme.typography.titleMedium,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                    // "Done" must not cover a row that shows Incomplete: a
                    // warning-completed song is counted, and named, apart.
                    Text(
                        text =
                            when {
                                summary.failed > 0 ->
                                    stringResource(
                                        R.string.playlist_progress_failed,
                                        summary.completed,
                                        summary.total,
                                        summary.failed,
                                    )
                                summary.warned > 0 ->
                                    stringResource(
                                        R.string.playlist_progress_warned,
                                        summary.completed,
                                        summary.total,
                                        summary.warned,
                                    )
                                else ->
                                    stringResource(
                                        R.string.playlist_progress,
                                        summary.completed,
                                        summary.total,
                                    )
                            },
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Icon(
                    imageVector =
                        if (expanded) Icons.Outlined.ExpandLess else Icons.Outlined.ExpandMore,
                    contentDescription = null,
                    modifier = Modifier.size(20.dp),
                )
                Box {
                    IconButton(onClick = { menuExpanded = true }) {
                        Icon(
                            imageVector = Icons.Outlined.MoreVert,
                            contentDescription = stringResource(R.string.show_more_actions),
                            modifier = Modifier.size(20.dp),
                        )
                    }
                    DropdownMenu(
                        expanded = menuExpanded,
                        onDismissRequest = { menuExpanded = false },
                    ) {
                        if (onOpen != null) {
                            DropdownMenuItem(
                                text = { Text(stringResource(R.string.open_playlist)) },
                                onClick = {
                                    menuExpanded = false
                                    onOpen()
                                },
                            )
                        }
                        DropdownMenuItem(
                            text = { Text(stringResource(R.string.dismiss_playlist)) },
                            onClick = {
                                menuExpanded = false
                                onDismiss()
                            },
                        )
                    }
                }
            }

            if (botCheckPaused) {
                PlaylistBotCheckBanner(
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 4.dp),
                    onOpenCookies = onOpenCookies,
                    onResume = onResume,
                )
            }

            val folder = remember(entries) { batchFolder(entries) }
            val primaryAction =
                if (botCheckPaused) BatchPrimaryAction.None
                else
                    batchPrimaryAction(
                        summary = summary,
                        canResume = canResume,
                        onlyFailuresLeft = useRetryLabel,
                        hasFolder = folder != null,
                    )
            if (
                primaryAction != BatchPrimaryAction.None ||
                    MatchOps.reviewVisible(entries) ||
                    parkedIds.isNotEmpty()
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    // One button that follows the batch: pause while it runs, then
                    // resume or retry what failed, then open the folder.
                    BatchActionButton(
                        action = primaryAction,
                        failed = summary.failed,
                        folder = folder,
                        onStop = onStop,
                        onResume = onResume,
                    )
                    // The single review entry: only after the batch finishes and
                    // only while at least one flagged pick is still unacknowledged.
                    if (MatchOps.reviewVisible(entries)) {
                        FilledTonalButton(onClick = onReview) {
                            Text(stringResource(R.string.review_matches, reviewCount))
                        }
                    }
                    // The batch is parked on a metered network: one tap approves
                    // exactly these songs, not whatever starts next.
                    if (parkedIds.isNotEmpty()) {
                        TextButton(onClick = { onAllowMetered(parkedIds) }) {
                            Text(stringResource(R.string.download_anyway))
                        }
                    }
                }
            }

            AnimatedVisibility(visible = expanded) {
                val window = remember(entries, onOpen) {
                    if (onOpen == null) entries else inlineSongWindow(entries)
                }
                Column {
                    window.forEach { (task, state) ->
                        key(task.uiKey) {
                            HorizontalDivider(
                                color = MaterialTheme.colorScheme.outlineVariant,
                                modifier = Modifier.padding(horizontal = 16.dp),
                            )
                            SongRow(
                                task = task,
                                state = state,
                                meteredParked =
                                    NetworkPolicy.isMeteredParked(
                                        state = state.downloadState,
                                        canStart =
                                            canStartDownloads && NetworkPolicy.canStartTask(task.id),
                                    ),
                                onClick = { onSongClick(task) },
                                onAction = { onSongAction(task, it) },
                            )
                        }
                    }
                    if (onOpen != null && window.size < entries.size) {
                        TextButton(
                            onClick = onOpen,
                            modifier = Modifier.padding(horizontal = 8.dp),
                        ) {
                            Text(stringResource(R.string.show_all_items, entries.size))
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun MatchStatusBadge(phase: MatchPhase, skipped: Boolean, modifier: Modifier = Modifier) {
    val pending = phase == MatchPhase.SwapPending
    Surface(
        color =
            if (pending) MaterialTheme.colorScheme.primaryContainer
            else StatusTone.Skipped.container(),
        contentColor =
            if (pending) MaterialTheme.colorScheme.onPrimaryContainer
            else StatusTone.Skipped.onContainer(),
        shape = MaterialTheme.shapes.small,
        modifier = modifier,
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (!pending) {
                Icon(
                    imageVector = Icons.Rounded.Warning,
                    contentDescription = null,
                    modifier = Modifier.size(13.dp),
                )
                Spacer(modifier = Modifier.width(4.dp))
            }
            Text(
                text =
                    stringResource(matchBadgeRes(phase, skipped)),
                style = MaterialTheme.typography.labelSmall,
                fontWeight = FontWeight.Medium,
            )
        }
    }
}

@Composable
private fun IncompleteBadge(modifier: Modifier = Modifier) {
    Surface(
        color = MaterialTheme.colorScheme.errorContainer,
        contentColor = MaterialTheme.colorScheme.onErrorContainer,
        shape = MaterialTheme.shapes.small,
        modifier = modifier,
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(
                imageVector = Icons.Rounded.Warning,
                contentDescription = null,
                modifier = Modifier.size(13.dp),
            )
            Spacer(modifier = Modifier.width(4.dp))
            Text(
                text = stringResource(R.string.status_incomplete),
                style = MaterialTheme.typography.labelSmall,
                fontWeight = FontWeight.Medium,
            )
        }
    }
}

@Composable
private fun SongRow(
    task: Task,
    state: Task.State,
    meteredParked: Boolean,
    onClick: () -> Unit,
    onAction: (UiAction) -> Unit,
) {
    val progress = (state.downloadState as? Running)?.progress?.takeIf { it >= 0f }
    val status = statusLine(state.downloadState)
    val statusText =
        if (meteredParked) stringResource(R.string.download_waiting_wifi)
        else statusText(state.downloadState)
    val phase = state.match.phase
    val skipped = state.match?.skipped == true
    Row(
        modifier =
            Modifier.fillMaxWidth()
                .clickable(onClick = onClick)
                .padding(horizontal = 16.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        // The song's album art, once the catalogue or the match has one.
        state.viewState.thumbnailUrl?.takeIf { it.isNotBlank() }?.let { cover ->
            AsyncImageImpl(
                model = cover,
                contentDescription = null,
                contentScale = ContentScale.Crop,
                modifier =
                    Modifier.padding(end = 12.dp).size(40.dp).clip(MaterialTheme.shapes.small),
            )
        }
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text =
                    task.metadataTitle()?.takeIf { it.isNotBlank() }
                        ?: state.viewState.title.ifBlank { task.url },
                style = MaterialTheme.typography.titleSmall,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            if (statusText != null || status != null) {
                Text(
                    text = statusText ?: stringResource(status!!),
                    modifier = Modifier.padding(top = 2.dp),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            if (phase.isOpen) {
                MatchStatusBadge(phase = phase, skipped = skipped, modifier = Modifier.padding(top = 4.dp))
            }
            val warning = (state.downloadState as? Completed)?.warning.orEmpty()
            if (warning.isNotBlank()) {
                IncompleteBadge(modifier = Modifier.padding(top = 4.dp))
            }
            if (progress != null) {
                LinearProgressIndicator(
                    progress = { progress },
                    modifier = Modifier.fillMaxWidth().padding(top = 6.dp),
                )
            }
        }
        // When the match badge is already shown on the left, omit the redundant
        // CardStateIndicator so "Needs a pick" never appears twice in one row.
        if (!phase.isOpen) {
            CardStateIndicator(
                modifier = Modifier,
                downloadState = state.downloadState,
                match = state.match,
            )
        }
        if (shouldShowRowCircle(state.downloadState, phase)) {
            ActionButton(
                modifier = Modifier,
                downloadState = state.downloadState,
                match = state.match,
                compact = true,
                onActionPost = onAction,
            )
        }
    }
}

/** Label for a song's match badge; a skipped song says why it was skipped. */
internal fun matchBadgeRes(phase: MatchPhase, skipped: Boolean): Int =
    when {
        phase == MatchPhase.SwapPending -> R.string.match_pending
        phase == MatchPhase.Held && skipped -> R.string.match_skipped_badge
        phase == MatchPhase.Held -> R.string.match_held_badge
        else -> R.string.match_badge_short
    }

internal enum class BatchPrimaryAction {
    Pause,
    Resume,
    RetryFailed,
    OpenFolder,
    None,
}

/** The batch card's single action, by priority: a running batch can only pause. */
internal fun batchPrimaryAction(
    summary: com.sleeve.app.download.BatchSummary,
    canResume: Boolean,
    onlyFailuresLeft: Boolean,
    hasFolder: Boolean,
): BatchPrimaryAction =
    when {
        summary.unfinished > 0 -> BatchPrimaryAction.Pause
        canResume && onlyFailuresLeft -> BatchPrimaryAction.RetryFailed
        canResume -> BatchPrimaryAction.Resume
        summary.completed > 0 && hasFolder -> BatchPrimaryAction.OpenFolder
        else -> BatchPrimaryAction.None
    }

/** The folder most of the batch's finished files landed in, or null. */
internal fun batchFolder(entries: List<Pair<Task, Task.State>>): String? =
    entries
        .mapNotNull { (it.second.downloadState as? Task.DownloadState.Completed)?.filePath }
        .mapNotNull { path -> path.substringBeforeLast('/', "").takeIf { it.isNotEmpty() } }
        .groupingBy { it }
        .eachCount()
        .maxByOrNull { it.value }
        ?.key

/** Batches with something still to do; these get a compact card in Active. */
internal fun activePlaylistGroups(groups: List<BatchGroup>): List<BatchGroup> =
    groups.filter { BatchOps.summary(it.entries).unfinished > 0 }

/** The first song with a thumbnail stands in as the playlist cover. */
internal fun playlistCover(entries: List<Pair<Task, Task.State>>): String? =
    entries.firstNotNullOfOrNull { it.second.viewState.thumbnailUrl?.takeIf(String::isNotBlank) }

/** One line in Active for a running playlist: cover, title, progress. Tapping opens it. */
@Composable
fun CompactPlaylistCard(
    batch: BatchInfo,
    entries: List<Pair<Task, Task.State>>,
    onOpen: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val summary = remember(entries) { BatchOps.summary(entries) }
    val fraction = if (summary.total == 0) 0f else summary.completed.toFloat() / summary.total
    val progress by animateFloatAsState(fraction, animationSpec = spring(stiffness = Spring.StiffnessLow))
    Card(
        onClick = onOpen,
        modifier = modifier.fillMaxWidth(),
        shape = MaterialTheme.shapes.large,
    ) {
        Row(
            modifier = Modifier.padding(12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            PlaylistCover(entries, Modifier.size(48.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = batch.title.ifBlank { stringResource(R.string.playlist) },
                    style = MaterialTheme.typography.titleSmall,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = stringResource(R.string.playlist_progress, summary.completed, summary.total),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                LinearProgressIndicator(
                    progress = { progress },
                    modifier = Modifier.fillMaxWidth().padding(top = 6.dp),
                )
            }
        }
    }
}

@Composable
private fun PlaylistCover(entries: List<Pair<Task, Task.State>>, modifier: Modifier) {
    val cover = remember(entries) { playlistCover(entries) }
    Surface(
        modifier = modifier.clip(MaterialTheme.shapes.medium),
        color = MaterialTheme.colorScheme.secondaryContainer,
    ) {
        if (cover != null) {
            AsyncImageImpl(
                model = cover,
                contentDescription = null,
                contentScale = ContentScale.Crop,
                modifier = Modifier.fillMaxSize(),
            )
        } else {
            Box(contentAlignment = Alignment.Center) {
                Icon(
                    imageVector = Icons.AutoMirrored.Outlined.PlaylistPlay,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSecondaryContainer,
                )
            }
        }
    }
}

/**
 * The full playlist: cover, title, counts, the one batch action, and every song with its own
 * state (queued, downloading, done, failed with retry, skipped).
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun PlaylistDetailPage(
    group: BatchGroup,
    botCheckPaused: Boolean = false,
    onBack: () -> Unit,
    onStop: () -> Unit,
    onResume: () -> Unit,
    onOpenCookies: () -> Unit = {},
    onSongClick: (Task) -> Unit,
    onSongAction: (Task, UiAction) -> Unit,
) {
    BackHandler(onBack = onBack)
    val entries = group.entries
    val summary = remember(entries) { BatchOps.summary(entries) }
    val canResume = remember(entries) { hasResumableBatchEntries(entries) }
    val onlyFailures = remember(entries) { batchResumeActionIsRetry(entries) }
    val folder = remember(entries) { batchFolder(entries) }
    val canStartDownloads by NetworkPolicy.canStartFlow.collectAsStateWithLifecycle()
    Scaffold(
        topBar = {
            TopAppBar(
                title = {},
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Outlined.ArrowBack, stringResource(R.string.back))
                    }
                },
            )
        }
    ) { padding ->
        LazyColumn(contentPadding = padding) {
            item(key = "header") {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
                    horizontalArrangement = Arrangement.spacedBy(16.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    PlaylistCover(entries, Modifier.size(96.dp))
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = group.batch.title.ifBlank { stringResource(R.string.playlist) },
                            style = MaterialTheme.typography.titleLarge,
                            maxLines = 3,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Text(
                            text = playlistCounts(summary),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Spacer(Modifier.size(8.dp))
                        if (!botCheckPaused) {
                            BatchActionButton(
                                action =
                                    batchPrimaryAction(
                                        summary = summary,
                                        canResume = canResume,
                                        onlyFailuresLeft = onlyFailures,
                                        hasFolder = folder != null,
                                    ),
                                failed = summary.failed,
                                folder = folder,
                                onStop = onStop,
                                onResume = onResume,
                            )
                        }
                    }
                }
                if (botCheckPaused) {
                    PlaylistBotCheckBanner(
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                        onOpenCookies = onOpenCookies,
                        onResume = onResume,
                    )
                }
            }
            items(items = entries, key = { it.first.uiKey }) { (task, state) ->
                HorizontalDivider(
                    color = MaterialTheme.colorScheme.outlineVariant,
                    modifier = Modifier.padding(horizontal = 16.dp),
                )
                SongRow(
                    task = task,
                    state = state,
                    meteredParked =
                        NetworkPolicy.isMeteredParked(
                            state = state.downloadState,
                            canStart = canStartDownloads && NetworkPolicy.canStartTask(task.id),
                        ),
                    onClick = { onSongClick(task) },
                    onAction = { onSongAction(task, it) },
                )
            }
        }
    }
}

@Composable
private fun playlistCounts(summary: com.sleeve.app.download.BatchSummary): String =
    when {
        summary.failed > 0 ->
            stringResource(R.string.playlist_progress_failed, summary.completed, summary.total, summary.failed)
        else -> stringResource(R.string.playlist_progress, summary.completed, summary.total)
    }

/** The batch's one primary button: pause, resume, retry what failed, or open the folder. */
@Composable
internal fun BatchActionButton(
    action: BatchPrimaryAction,
    failed: Int,
    folder: String?,
    onStop: () -> Unit,
    onResume: () -> Unit,
) {
    when (action) {
        BatchPrimaryAction.Pause ->
            FilledTonalButton(onClick = onStop) { Text(stringResource(R.string.pause)) }
        BatchPrimaryAction.Resume ->
            FilledTonalButton(onClick = onResume) { Text(stringResource(R.string.resume)) }
        BatchPrimaryAction.RetryFailed ->
            FilledTonalButton(onClick = onResume) {
                Text(stringResource(R.string.retry_failed_count, failed))
            }
        BatchPrimaryAction.OpenFolder ->
            FilledTonalButton(onClick = { folder?.let { FileUtil.openFolder(it) } }) {
                Text(stringResource(R.string.open_folder))
            }
        BatchPrimaryAction.None -> Unit
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun PlaylistBotCheckBanner(
    modifier: Modifier = Modifier,
    onOpenCookies: () -> Unit,
    onResume: () -> Unit,
) {
    Surface(
        modifier = modifier.fillMaxWidth(),
        shape = MaterialTheme.shapes.medium,
        color = MaterialTheme.colorScheme.errorContainer,
    ) {
        Column(
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Icon(
                    imageVector = Icons.Rounded.Warning,
                    contentDescription = null,
                    modifier = Modifier.size(18.dp),
                    tint = MaterialTheme.colorScheme.onErrorContainer,
                )
                Text(
                    text = stringResource(R.string.playlist_bot_check_paused_banner),
                    style = MaterialTheme.typography.bodySmall,
                    fontWeight = FontWeight.Medium,
                    color = MaterialTheme.colorScheme.onErrorContainer,
                )
            }
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                FilledTonalButton(onClick = onOpenCookies) {
                    Text(stringResource(R.string.cookies_and_profiles_action))
                }
                TextButton(onClick = onResume) {
                    Text(stringResource(R.string.resume_remaining))
                }
            }
        }
    }
}

/** Songs a card lists inline; the full list opens in the playlist page, which scrolls lazily. */
internal const val INLINE_SONG_ROWS = 6

/** The few rows shown in the card, starting at the first song not yet done. */
internal fun inlineSongWindow(
    entries: List<Pair<Task, Task.State>>,
    limit: Int = INLINE_SONG_ROWS,
): List<Pair<Task, Task.State>> {
    if (entries.size <= limit) return entries
    val first = entries.indexOfFirst { it.second.downloadState !is Task.DownloadState.Completed }
    val start = if (first < 0) entries.size - limit else first.coerceAtMost(entries.size - limit)
    return entries.subList(start, start + limit)
}
