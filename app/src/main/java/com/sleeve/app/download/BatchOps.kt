package com.sleeve.app.download

import com.sleeve.app.download.Task.DownloadState
import com.sleeve.app.download.Task.DownloadState.Canceled
import com.sleeve.app.download.Task.DownloadState.Completed
import com.sleeve.app.download.Task.DownloadState.Error
import com.sleeve.app.download.Task.DownloadState.FetchingInfo
import com.sleeve.app.download.Task.DownloadState.Idle
import com.sleeve.app.download.Task.DownloadState.ReadyWithInfo
import com.sleeve.app.download.Task.DownloadState.Running

data class BatchSummary(
    val total: Int = 0,
    val completed: Int = 0,
    /** Completed songs whose file succeeded but carries a warning. */
    val warned: Int = 0,
    val failed: Int = 0,
    val canceled: Int = 0,
    val unfinished: Int = 0,
    val active: Int = 0,
)

data class BatchGroup(
    val batch: BatchInfo,
    val entries: List<Pair<Task, Task.State>>,
) {
    val summary: BatchSummary
        get() = BatchOps.summary(entries)
}

/** What the single batch notification should show, or null when nothing is active. */
data class BatchNotificationState(
    val completed: Int,
    val total: Int,
    val progress: Int,
)

data class DismissPlan(
    /** Unfinished songs to stop before removal; a subset of [remove], not disjoint. */
    val cancel: List<Task>,
    /** Every song not in a `Completed` state. */
    val remove: List<Task>,
    /** Completed songs to keep, re-keyed with a null batch. */
    val completed: List<Pair<Task, Task.State>>,
)

object BatchOps {

    fun isUnfinished(state: DownloadState): Boolean =
        state is Idle || state is ReadyWithInfo || state is FetchingInfo || state is Running

    fun isResumable(state: DownloadState): Boolean = state is Canceled || state is Error

    fun isActive(state: DownloadState): Boolean = state is FetchingInfo || state is Running

    fun entries(
        map: Map<Task, Task.State>,
        batchId: String,
    ): List<Pair<Task, Task.State>> =
        map.entries
            .filter { it.key.batch?.id == batchId }
            .sortedWith(compareBy(TASK_QUEUE_ORDER) { it.key })
            .map { it.toPair() }

    fun stopTargets(map: Map<Task, Task.State>, batchId: String): List<Task> =
        entries(map, batchId).filter { isUnfinished(it.second.downloadState) }.map { it.first }

    fun resumeTargets(map: Map<Task, Task.State>, batchId: String): List<Task> =
        resumeTargets(entries(map, batchId))

    /**
     * A held pick is `Canceled` so the batch can finish and show review, but
     * resuming it would start the download the gate refused. It leaves this
     * list only through the review sheet's explicit swap.
     */
    fun resumeTargets(entries: List<Pair<Task, Task.State>>): List<Task> =
        entries
            .filter { isResumable(it.second.downloadState) && !MatchOps.held(it.second) }
            .map { it.first }

    fun summary(entries: List<Pair<Task, Task.State>>): BatchSummary =
        BatchSummary(
            total = entries.size,
            completed = entries.count { it.second.downloadState is Completed },
            warned =
                entries.count {
                    (it.second.downloadState as? Completed)?.warning?.isNotBlank() == true
                },
            failed = entries.count { it.second.downloadState is Error },
            canceled = entries.count { it.second.downloadState is Canceled },
            unfinished = entries.count { isUnfinished(it.second.downloadState) },
            active = entries.count { isActive(it.second.downloadState) },
        )

    fun summary(map: Map<Task, Task.State>, batchId: String): BatchSummary =
        summary(entries(map, batchId))

    /** Null means the aggregate notification must be cancelled, not re-posted. */
    fun notificationState(summary: BatchSummary): BatchNotificationState? =
        if (summary.active == 0) {
            null
        } else {
            BatchNotificationState(
                completed = summary.completed,
                total = summary.total,
                progress = if (summary.total == 0) 0 else summary.completed * 100 / summary.total,
            )
        }

    /** One group per batch, in the order they were queued; dismissed batches are hidden. */
    fun groups(
        map: Map<Task, Task.State>,
        dismissed: Set<String> = emptySet(),
    ): List<BatchGroup> =
        map.keys
            .sortedWith(TASK_QUEUE_ORDER)
            .mapNotNull { it.batch }
            .distinctBy { it.id }
            .filter { it.id !in dismissed }
            .map { batch -> BatchGroup(batch, entries(map, batch.id)) }

    /**
     * Batches with work left first, so the Playlist tab opens on what is moving.
     * The sort is stable, so batches in the same band keep insertion order.
     */
    fun activityOrder(groups: List<BatchGroup>): List<BatchGroup> =
        groups.sortedBy { group ->
            val summary = group.summary
            when {
                summary.active > 0 -> 0
                summary.failed > 0 || summary.canceled > 0 -> 1
                summary.unfinished > 0 -> 2
                else -> 3
            }
        }

    fun dismissPlan(map: Map<Task, Task.State>, batchId: String): DismissPlan {
        val all = entries(map, batchId)
        return DismissPlan(
            cancel = all.filter { isUnfinished(it.second.downloadState) }.map { it.first },
            remove = all.filter { it.second.downloadState !is Completed }.map { it.first },
            completed = all.filter { it.second.downloadState is Completed },
        )
    }
}
