package com.junkfood.seal.ui.page.downloadv2

import com.junkfood.seal.download.BatchGroup
import com.junkfood.seal.download.BatchOps
import com.junkfood.seal.download.MatchOps
import com.junkfood.seal.download.MatchPhase
import com.junkfood.seal.download.Task
import com.junkfood.seal.download.phase

/**
 * Display order for the Downloads tab strip. Kept separate from [Filter]
 * declaration order so [Filter.entries] preserves its existing contract.
 */
internal val FILTER_DISPLAY_ORDER: List<Filter> =
    listOf(Filter.All, Filter.Downloading, Filter.Finished, Filter.Playlist, Filter.Canceled)

internal data class TabCounts(
    val downloading: Int,
    val playlist: Int,
    val finished: Int,
    val canceled: Int,
)

internal fun computeTabCounts(
    tasks: Map<Task, Task.State>,
    activePlaylistCount: Int,
): TabCounts {
    var downloading = 0
    var finished = 0
    var canceled = 0
    tasks.forEach { (task, state) ->
        if (task.batch != null) return@forEach
        val entry = task to state
        when {
            Filter.Downloading.predict(entry) -> downloading++
            Filter.Finished.predict(entry) -> finished++
            Filter.Canceled.predict(entry) -> canceled++
        }
    }
    return TabCounts(
        downloading = downloading,
        playlist = activePlaylistCount.coerceAtLeast(0),
        finished = finished,
        canceled = canceled,
    )
}

internal fun formatFilterChipLabel(
    baseLabel: String,
    filter: Filter,
    counts: TabCounts,
): String {
    val count =
        when (filter) {
            Filter.Downloading -> counts.downloading
            Filter.Playlist -> counts.playlist
            Filter.Canceled -> counts.canceled
            Filter.All,
            Filter.Finished -> 0
        }
    return if (count > 0) "$baseLabel · $count" else baseLabel
}

/**
 * Urgency bucket for Downloads queue ordering:
 * - `0` (Active): running, fetching info, or unblocked queued/ready tasks
 * - `1` (Needs Action): errors, metered-parked tasks, or held/needs-review matches
 * - `2` (Finished): completed tasks not requiring match review
 * - `3` (Canceled): canceled tasks not held for match selection
 */
internal fun urgencyBucket(state: Task.State, meteredParked: Boolean): Int {
    val matchNeedsAction =
        state.match.phase == MatchPhase.Held || state.match.phase == MatchPhase.NeedsReview
    return when (state.downloadState) {
        is Task.DownloadState.Running,
        is Task.DownloadState.FetchingInfo -> 0
        Task.DownloadState.ReadyWithInfo,
        Task.DownloadState.Idle -> if (meteredParked || matchNeedsAction) 1 else 0
        is Task.DownloadState.Error -> 1
        is Task.DownloadState.Completed -> if (matchNeedsAction) 1 else 2
        is Task.DownloadState.Canceled -> if (matchNeedsAction) 1 else 3
    }
}

private fun activeSubRank(downloadState: Task.DownloadState): Int =
    when (downloadState) {
        is Task.DownloadState.Running -> 0
        is Task.DownloadState.FetchingInfo -> 1
        Task.DownloadState.ReadyWithInfo -> 2
        Task.DownloadState.Idle -> 3
        else -> 4
    }

private data class UrgencyKeyedEntry(
    val entry: Pair<Task, Task.State>,
    val bucket: Int,
    val subRank: Int,
)

internal fun sortTasksByUrgency(
    entries: List<Pair<Task, Task.State>>,
    isMeteredParked: (Task, Task.State) -> Boolean,
): List<Pair<Task, Task.State>> {
    if (entries.size <= 1) return entries
    return entries
        .map { entry ->
            val (task, state) = entry
            val bucket = urgencyBucket(state, isMeteredParked(task, state))
            val subRank = if (bucket == 0) activeSubRank(state.downloadState) else 0
            UrgencyKeyedEntry(entry = entry, bucket = bucket, subRank = subRank)
        }
        .sortedWith(
            compareBy<UrgencyKeyedEntry> { it.bucket }
                .thenBy { it.subRank }
                .thenByDescending { it.entry.first.timeCreated }
                .thenBy { it.entry.first.id }
        )
        .map { it.entry }
}

internal fun retryableCanceledTasks(
    entries: Map<Task, Task.State>,
    canRetryError: (Task.DownloadState) -> Boolean = { true },
): List<Task> =
    entries.entries.mapNotNull { (task, state) ->
        when (state.downloadState) {
            is Task.DownloadState.Canceled ->
                task.takeIf { state.match.phase != MatchPhase.Held }
            is Task.DownloadState.Error ->
                task.takeIf {
                    state.match.phase != MatchPhase.Held && canRetryError(state.downloadState)
                }
            else -> null
        }
    }

internal enum class EmptyStateKind {
    PLAYLIST_EMPTY,
    ALL_ONLY_PLAYLISTS,
    FIRST_TIME_EMPTY,
    DOWNLOADING_EMPTY,
    FINISHED_EMPTY,
    CANCELED_EMPTY,
}

internal fun resolveEmptyState(
    activeFilter: Filter,
    filteredEmpty: Boolean,
    hasAnySingleTasks: Boolean,
    hasPlaylists: Boolean,
): EmptyStateKind? {
    if (activeFilter == Filter.Playlist) {
        return if (!hasPlaylists) EmptyStateKind.PLAYLIST_EMPTY else null
    }
    if (!filteredEmpty) return null
    return when (activeFilter) {
        Filter.All ->
            if (hasPlaylists) EmptyStateKind.ALL_ONLY_PLAYLISTS
            else EmptyStateKind.FIRST_TIME_EMPTY
        Filter.Downloading ->
            if (hasAnySingleTasks || hasPlaylists) EmptyStateKind.DOWNLOADING_EMPTY
            else EmptyStateKind.FIRST_TIME_EMPTY
        Filter.Finished -> EmptyStateKind.FINISHED_EMPTY
        Filter.Canceled -> EmptyStateKind.CANCELED_EMPTY
        Filter.Playlist -> null
    }
}

/**
 * Returns batch ids eligible for one-tap "Clear inactive" in the Playlist tab:
 * batches with zero active/queued work that hold failed, canceled, or unmatched
 * review entries. Active downloads and clean finished playlists are untouched.
 */
internal fun inactivePlaylistBatchIds(groups: List<BatchGroup>): List<String> =
    groups.mapNotNull { group ->
        val summary = BatchOps.summary(group.entries)
        val hasInactiveEntries =
            summary.failed > 0 || summary.canceled > 0 || MatchOps.reviewVisible(group.entries)
        group.batch.id.takeIf { summary.unfinished == 0 && hasInactiveEntries }
    }
