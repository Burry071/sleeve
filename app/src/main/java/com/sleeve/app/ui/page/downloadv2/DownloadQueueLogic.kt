package com.sleeve.app.ui.page.downloadv2

import com.sleeve.app.download.BatchGroup
import com.sleeve.app.download.BatchOps
import com.sleeve.app.download.MatchOps
import com.sleeve.app.download.MatchPhase
import com.sleeve.app.download.Task
import com.sleeve.app.download.TaskKind
import com.sleeve.app.download.phase

/**
 * Display order for the Downloads tab strip. Kept separate from [Filter]
 * declaration order so [Filter.entries] preserves its existing contract.
 */
internal val FILTER_DISPLAY_ORDER: List<Filter> =
    listOf(Filter.All, Filter.Downloading, Filter.Finished, Filter.Playlist)

/** Position on the tab axis; Pictures is the icon chip after the text tabs. */
internal fun tabAxisIndex(filter: Filter): Int =
    FILTER_DISPLAY_ORDER.indexOf(filter).takeIf { it >= 0 } ?: FILTER_DISPLAY_ORDER.size

/**
 * What a tab lists. Finished holds completed downloads and nothing else. A stopped or
 * failed download stays in All, and in Downloading while it can still be retried, so the
 * strip keeps four tabs and every item has one honest home.
 */
internal fun tabShows(filter: Filter, entry: Pair<Task, Task.State>): Boolean =
    when (filter) {
        Filter.Downloading -> filter.predict(entry) || isRetryableStop(entry)
        else -> filter.predict(entry)
    }

private fun isRetryableStop(entry: Pair<Task, Task.State>): Boolean =
    retryableCanceledTasks(mapOf(entry), ::shouldShowErrorRetry).isNotEmpty()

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
            Filter.Finished,
            Filter.Pictures -> 0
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
        if (task.batch != null) return@mapNotNull null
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

/**
 * The cards "Clear canceled" removes: top-level tasks the user or the system stopped. A failed
 * card is not canceled and keeps its own Retry, so it never makes the action appear.
 */
internal fun canceledTasksToClear(entries: Map<Task, Task.State>): List<Task> =
    entries.entries.mapNotNull { (task, state) ->
        task.takeIf { it.batch == null && state.downloadState is Task.DownloadState.Canceled }
    }

/** How long an empty list waits before drawing its empty view, so exiting cards finish first. */
internal const val EMPTY_STATE_SETTLE_MS = 220L

internal enum class EmptyStateKind {
    PLAYLIST_EMPTY,
    ALL_ONLY_PLAYLISTS,
    FIRST_TIME_EMPTY,
    DOWNLOADING_EMPTY,
    FINISHED_EMPTY,
    CANCELED_EMPTY,
    PICTURES_EMPTY,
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
        Filter.Pictures -> EmptyStateKind.PICTURES_EMPTY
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

/**
 * History rows for the Done tab: every saved download a task card does not already show.
 * History keeps the resolved link (watch?v= for a youtu.be share, the YouTube page for a
 * Spotify song), so rows match tasks by output file first and by link as a fallback.
 * Nothing is dropped from the database; a row only moves between the two lists.
 */
internal fun earlierDownloads(
    history: List<com.sleeve.app.database.objects.DownloadedVideoInfo>,
    shownTasks: Collection<com.sleeve.app.download.Task>,
    shownPaths: Set<String> = emptySet(),
): List<com.sleeve.app.database.objects.DownloadedVideoInfo> {
    val shownUrls = shownTasks.mapTo(HashSet()) { it.url }
    return history
        .filter { it.videoPath !in shownPaths && (it.videoUrl.isBlank() || it.videoUrl !in shownUrls) }
        .sortedByDescending { it.id }
}

/** Same, for the live queue: playlist songs stay under their playlist, never in this list. */
internal fun earlierDownloads(
    history: List<com.sleeve.app.database.objects.DownloadedVideoInfo>,
    queue: Map<com.sleeve.app.download.Task, com.sleeve.app.download.Task.State>,
    shownTasks: Collection<com.sleeve.app.download.Task>,
): List<com.sleeve.app.database.objects.DownloadedVideoInfo> {
    val covered = queue.filterKeys { it in shownTasks || it.batch != null }
    val paths =
        covered.values.mapNotNullTo(HashSet()) {
            (it.downloadState as? com.sleeve.app.download.Task.DownloadState.Completed)?.filePath
        }
    return earlierDownloads(history, covered.keys, paths)
}

/** How many of each kind a list holds, so the header says "30 images", not "30 videos". */
internal data class ContentCounts(val video: Int, val audio: Int, val image: Int)

internal fun contentCounts(entries: Map<Task, Task.State>): ContentCounts {
    var video = 0
    var audio = 0
    var image = 0
    entries.forEach { (task, state) ->
        when {
            TaskKind.isAudio(task, state) -> audio++
            TaskKind.isImage(task, state) -> image++
            else -> video++
        }
    }
    return ContentCounts(video = video, audio = audio, image = image)
}

/**
 * Tasks waiting only because the network is metered. The list shows one banner for all of
 * them instead of a button on every row.
 */
internal fun meteredParkedIds(
    entries: Map<Task, Task.State>,
    isParked: (Task, Task.State) -> Boolean,
): Set<String> =
    entries.entries.filter { (task, state) -> isParked(task, state) }.mapTo(LinkedHashSet()) { it.key.id }

/** Provider name of a group made from a picture album. */
internal const val GALLERY_BATCH_PROVIDER = "Gallery"

/** The group shown on the Pictures tab: albums only, playlists stay on their own tab. */
internal fun galleryGroups(groups: List<BatchGroup>): List<BatchGroup> =
    groups.filter { it.batch.provider == GALLERY_BATCH_PROVIDER }
