package com.junkfood.seal.ui.page.downloadv2

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material.icons.Icons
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
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.junkfood.seal.R
import com.junkfood.seal.download.BatchInfo
import com.junkfood.seal.download.BatchOps
import com.junkfood.seal.download.MatchOps
import com.junkfood.seal.download.MatchPhase
import com.junkfood.seal.download.Task
import com.junkfood.seal.download.Task.DownloadState.Completed
import com.junkfood.seal.download.Task.DownloadState.ReadyWithInfo
import com.junkfood.seal.download.Task.DownloadState.Running
import com.junkfood.seal.download.isOpen
import com.junkfood.seal.download.phase
import com.junkfood.seal.ui.common.LocalDarkTheme
import com.junkfood.seal.util.NetworkPolicy
import com.kyant.monet.TonalPalettes.Companion.toTonalPalettes
import java.net.URLEncoder

/**
 * Amber warning pair for the low-confidence badge. Green is reserved for the
 * completed pill, so a flagged pick can never read as success.
 */
private val MatchWarnPalettes = Color(0xFFFFA000).toTonalPalettes()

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
    onToggleExpanded: () -> Unit,
    onStop: () -> Unit,
    onResume: () -> Unit,
    onDismiss: () -> Unit,
    onReview: () -> Unit,
    onAllowMetered: (Set<String>) -> Unit = {},
    onSongClick: (Task) -> Unit,
    onSongAction: (Task, UiAction) -> Unit,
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
                        MatchStatusBadge(phase = phase)
                    } else if (warning.isNotBlank()) {
                        IncompleteBadge()
                    } else {
                        CardStateIndicator(
                            downloadState = state.downloadState,
                            matchPhase = phase,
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
                            TextButton(onClick = onStop) { Text(stringResource(R.string.stop)) }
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
                                matchPhase = phase,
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

            Row(
                modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                // Independent conditions: a batch can be partly stopped and
                // partly failed, so both actions may be visible at once.
                if (summary.unfinished > 0) {
                    TextButton(onClick = onStop) { Text(stringResource(R.string.stop)) }
                }
                if (canResume) {
                    TextButton(onClick = onResume) {
                        Text(stringResource(if (useRetryLabel) R.string.retry else R.string.resume))
                    }
                }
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

            AnimatedVisibility(visible = expanded) {
                Column {
                    entries.forEach { (task, state) ->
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
                }
            }
        }
    }
}

@Composable
private fun MatchStatusBadge(phase: MatchPhase, modifier: Modifier = Modifier) {
    val isDarkTheme = LocalDarkTheme.current.isDarkTheme()
    val pending = phase == MatchPhase.SwapPending
    Surface(
        color =
            if (pending) MaterialTheme.colorScheme.primaryContainer
            else MatchWarnPalettes.accent1(if (isDarkTheme) 30.0 else 90.0),
        contentColor =
            if (pending) MaterialTheme.colorScheme.onPrimaryContainer
            else MatchWarnPalettes.accent1(if (isDarkTheme) 90.0 else 30.0),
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
                    stringResource(
                        when {
                            pending -> R.string.match_pending
                            phase == MatchPhase.Held -> R.string.match_held_badge
                            else -> R.string.match_badge_short
                        }
                    ),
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
    Row(
        modifier =
            Modifier.fillMaxWidth()
                .clickable(onClick = onClick)
                .padding(horizontal = 16.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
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
                MatchStatusBadge(phase = phase, modifier = Modifier.padding(top = 4.dp))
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
                matchPhase = phase,
            )
        }
        if (shouldShowRowActionButton(state.downloadState, phase)) {
            ActionButton(
                modifier = Modifier,
                downloadState = state.downloadState,
                matchPhase = phase,
                compact = true,
                onActionPost = onAction,
            )
        }
    }
}
