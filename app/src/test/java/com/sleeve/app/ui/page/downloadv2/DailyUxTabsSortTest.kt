package com.sleeve.app.ui.page.downloadv2

import com.sleeve.app.download.BatchGroup
import com.sleeve.app.download.BatchInfo
import com.sleeve.app.download.MatchResult
import com.sleeve.app.download.Task
import com.sleeve.app.download.Task.DownloadState.Canceled
import com.sleeve.app.download.Task.DownloadState.Completed
import com.sleeve.app.download.Task.DownloadState.Error
import com.sleeve.app.download.Task.DownloadState.FetchingInfo
import com.sleeve.app.download.Task.DownloadState.Idle
import com.sleeve.app.download.Task.DownloadState.ReadyWithInfo
import com.sleeve.app.download.Task.DownloadState.Running
import com.sleeve.app.download.Task.RestartableAction
import com.sleeve.app.util.DownloadUtil
import com.sleeve.app.util.NetworkPolicy
import kotlinx.coroutines.Job
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DailyUxTabsSortTest {

    private var lastTimestamp = 0L

    private fun taskWithDistinctTime(
        id: String,
        batch: BatchInfo? = null,
    ): Task {
        while (System.currentTimeMillis() <= lastTimestamp) {
            Thread.sleep(1)
        }
        val task =
            Task(
                url = "https://example.com/$id",
                preferences = DownloadUtil.DownloadPreferences.EMPTY,
                batch = batch,
                id = id,
            )
        lastTimestamp = task.timeCreated
        return task
    }

    private fun state(
        downloadState: Task.DownloadState,
        match: MatchResult? = null,
    ): Task.State =
        Task.State(
            downloadState = downloadState,
            videoInfo = null,
            viewState = Task.ViewState(),
            match = match,
        )

    @Test
    fun filterDisplayOrder_matchesActionableFirstLayout() {
        assertEquals(
            listOf(Filter.All, Filter.Downloading, Filter.Finished, Filter.Playlist),
            FILTER_DISPLAY_ORDER,
        )
    }

    @Test
    fun finishedTab_holdsOnlyCompletedDownloads() {
        val done = taskWithDistinctTime("done") to state(Completed("/tmp/done.mp4"))
        val stopped = taskWithDistinctTime("stopped") to state(Canceled(RestartableAction.Download))
        val failed =
            taskWithDistinctTime("failed") to
                state(Error(RuntimeException("boom"), RestartableAction.Download))
        val running = taskWithDistinctTime("running") to state(Running(Job(), "running", 0.4f))
        assertTrue(tabShows(Filter.Finished, done))
        assertFalse(tabShows(Filter.Downloading, done))
        for (entry in listOf(stopped, failed)) {
            assertFalse(tabShows(Filter.Finished, entry))
            assertTrue(tabShows(Filter.All, entry))
            // Retryable, so it waits in Downloading rather than vanishing.
            assertTrue(tabShows(Filter.Downloading, entry))
        }
        assertFalse(tabShows(Filter.Finished, running))
        assertTrue(tabShows(Filter.Downloading, running))
        assertFalse(tabShows(Filter.Canceled, done))
        assertTrue(tabShows(Filter.Canceled, stopped))
    }

    @Test
    fun finishedTab_neverShowsCanceledOrFailedWhenMixedInTheQueue() {
        val tasks =
            linkedMapOf(
                taskWithDistinctTime("a") to state(Completed("/tmp/a.mp4")),
                taskWithDistinctTime("b") to state(Canceled(RestartableAction.Download)),
                taskWithDistinctTime("c") to
                    state(Error(RuntimeException("boom"), RestartableAction.Download)),
                taskWithDistinctTime("d") to state(Completed("/tmp/d.mp4")),
            )
        val finished = tasks.filter { tabShows(Filter.Finished, it.toPair()) }
        assertEquals(listOf("a", "d"), finished.keys.map { it.id })
        assertEquals(4, tasks.filter { tabShows(Filter.All, it.toPair()) }.size)
    }

    @Test
    fun earlierDownloads_keepsAHistoryRowWhoseLinkWasLaterCanceled() {
        val canceled = taskWithDistinctTime("again")
        val history =
            listOf(
                com.sleeve.app.database.objects.DownloadedVideoInfo(
                    id = 1,
                    videoTitle = "Song",
                    videoAuthor = "Artist",
                    thumbnailUrl = "",
                    videoUrl = canceled.url,
                    videoPath = "/tmp/song.mp3",
                )
            )
        val queue = mapOf(canceled to state(Canceled(RestartableAction.Download)))
        val shownOnFinished = queue.filter { tabShows(Filter.Finished, it.toPair()) }.keys
        assertEquals(1, earlierDownloads(history, queue, shownOnFinished).size)
    }

    @Test
    fun computeTabCounts_countsNonBatchTasksByFilterAndActivePlaylists() {
        val batch = BatchInfo(id = "b1", title = "Mix", provider = "YouTube")
        val tasks =
            linkedMapOf(
                taskWithDistinctTime("run") to state(Running(Job(), "run", 0.4f)),
                taskWithDistinctTime("idle") to state(Idle),
                taskWithDistinctTime("done") to state(Completed("/tmp/done.mp4")),
                taskWithDistinctTime("err") to
                    state(Error(RuntimeException("boom"), RestartableAction.Download)),
                taskWithDistinctTime("cancel") to state(Canceled(RestartableAction.Download)),
                taskWithDistinctTime("batched-run", batch = batch) to
                    state(Running(Job(), "batched-run", 0.5f)),
                taskWithDistinctTime("batched-done", batch = batch) to
                    state(Completed("/tmp/batched.mp4")),
            )

        val counts = computeTabCounts(tasks = tasks, activePlaylistCount = 3)
        assertEquals(TabCounts(downloading = 2, playlist = 3, finished = 1, canceled = 2), counts)
    }

    @Test
    fun formatFilterChipLabel_badgesOnlyNonZeroActionableTabs() {
        val populated = TabCounts(downloading = 2, playlist = 3, finished = 7, canceled = 1)
        assertEquals("All", formatFilterChipLabel("All", Filter.All, populated))
        assertEquals(
            "Downloading · 2",
            formatFilterChipLabel("Downloading", Filter.Downloading, populated),
        )
        assertEquals("Finished", formatFilterChipLabel("Finished", Filter.Finished, populated))
        assertEquals("Playlist · 3", formatFilterChipLabel("Playlist", Filter.Playlist, populated))
        assertEquals("Canceled · 1", formatFilterChipLabel("Canceled", Filter.Canceled, populated))

        val empty = TabCounts(downloading = 0, playlist = 0, finished = 0, canceled = 0)
        assertEquals("All", formatFilterChipLabel("All", Filter.All, empty))
        assertEquals("Downloading", formatFilterChipLabel("Downloading", Filter.Downloading, empty))
        assertEquals("Finished", formatFilterChipLabel("Finished", Filter.Finished, empty))
        assertEquals("Playlist", formatFilterChipLabel("Playlist", Filter.Playlist, empty))
        assertEquals("Canceled", formatFilterChipLabel("Canceled", Filter.Canceled, empty))
    }

    @Test
    fun sortTasksByUrgency_ordersActiveThenNeedsActionThenFinishedThenCanceled() {
        val canceledOld = taskWithDistinctTime("canceled-old")
        val canceledNew = taskWithDistinctTime("canceled-new")
        val finishedOld = taskWithDistinctTime("finished-old")
        val finishedNew = taskWithDistinctTime("finished-new")
        val errorOld = taskWithDistinctTime("error-old")
        val meteredParked = taskWithDistinctTime("metered-parked")
        val heldMatch = taskWithDistinctTime("held-match")
        val flaggedMatch = taskWithDistinctTime("flagged-match")
        val idleActive = taskWithDistinctTime("idle-active")
        val readyActive = taskWithDistinctTime("ready-active")
        val fetchingActive = taskWithDistinctTime("fetching-active")
        val runningOld = taskWithDistinctTime("running-old")
        val runningNew = taskWithDistinctTime("running-new")

        val entries =
            listOf(
                canceledOld to state(Canceled(RestartableAction.Download)),
                finishedOld to state(Completed("/tmp/old.mp4")),
                idleActive to state(Idle),
                errorOld to state(Error(RuntimeException("net"), RestartableAction.Download)),
                runningOld to state(Running(Job(), "running-old", 0.2f)),
                canceledNew to state(Canceled(RestartableAction.Download)),
                meteredParked to state(ReadyWithInfo),
                readyActive to state(ReadyWithInfo),
                finishedNew to state(Completed("/tmp/new.mp4")),
                heldMatch to
                    state(
                        Canceled(RestartableAction.Download),
                        match = MatchResult(held = true),
                    ),
                fetchingActive to state(FetchingInfo(Job(), "fetching-active")),
                flaggedMatch to
                    state(
                        Completed("/tmp/flagged.mp4"),
                        match = MatchResult(flagged = true, acknowledged = false),
                    ),
                runningNew to state(Running(Job(), "running-new", 0.7f)),
            )

        val sorted =
            sortTasksByUrgency(entries) { task, _ -> task.id == "metered-parked" }
                .map { it.first.id }

        assertEquals(
            listOf(
                // Bucket 0 (Active): Running (newest first) < FetchingInfo < ReadyWithInfo < Idle
                "running-new",
                "running-old",
                "fetching-active",
                "ready-active",
                "idle-active",
                // Bucket 1 (Needs Action): newest first across Flagged, Held, Metered-parked, Error
                "flagged-match",
                "held-match",
                "metered-parked",
                "error-old",
                // Bucket 2 (Finished): newest first
                "finished-new",
                "finished-old",
                // Bucket 3 (Canceled): newest first
                "canceled-new",
                "canceled-old",
            ),
            sorted,
        )
    }

    @Test
    fun sortTasksByUrgency_tieBreaksDeterministicallyByTaskIdWhenSameTimestamp() {
        var taskB: Task
        var taskA: Task
        do {
            taskB =
                Task(
                    url = "https://example.com/b",
                    preferences = DownloadUtil.DownloadPreferences.EMPTY,
                    id = "task-b",
                )
            taskA =
                Task(
                    url = "https://example.com/a",
                    preferences = DownloadUtil.DownloadPreferences.EMPTY,
                    id = "task-a",
                )
        } while (taskB.timeCreated != taskA.timeCreated)

        val entries =
            listOf(
                taskB to state(Completed("/tmp/b.mp4")),
                taskA to state(Completed("/tmp/a.mp4")),
            )

        val sorted = sortTasksByUrgency(entries) { _, _ -> false }.map { it.first.id }
        assertEquals(listOf("task-a", "task-b"), sorted)
    }

    @Test
    fun retryableCanceledTasks_includesNormalCanceledAndRetryableErrorOnly() {
        val normalCanceled = taskWithDistinctTime("normal-canceled")
        val heldCanceled = taskWithDistinctTime("held-canceled")
        val retryableError = taskWithDistinctTime("retryable-error")
        val nonRetryableError = taskWithDistinctTime("drm-error")
        val completed = taskWithDistinctTime("completed")

        val entries =
            linkedMapOf(
                normalCanceled to state(Canceled(RestartableAction.Download)),
                heldCanceled to
                    state(
                        Canceled(RestartableAction.Download),
                        match = MatchResult(held = true),
                    ),
                retryableError to
                    state(Error(RuntimeException("timeout"), RestartableAction.Download)),
                nonRetryableError to
                    state(Error(RuntimeException("drm"), RestartableAction.Download)),
                completed to state(Completed("/tmp/ok.mp4")),
            )

        val retryable =
            retryableCanceledTasks(entries) { downloadState ->
                (downloadState as? Error)?.throwable?.message != "drm"
            }

        assertEquals(listOf(normalCanceled, retryableError), retryable)
    }

    @Test
    fun resolveEmptyState_coversAllSixEmptyStatesAndNonEmptyFilters() {
        // Playlist tab
        assertEquals(
            EmptyStateKind.PLAYLIST_EMPTY,
            resolveEmptyState(
                activeFilter = Filter.Playlist,
                filteredEmpty = true,
                hasAnySingleTasks = false,
                hasPlaylists = false,
            ),
        )
        assertNull(
            resolveEmptyState(
                activeFilter = Filter.Playlist,
                filteredEmpty = true,
                hasAnySingleTasks = false,
                hasPlaylists = true,
            )
        )

        // Non-empty single tabs return null
        assertNull(
            resolveEmptyState(
                activeFilter = Filter.All,
                filteredEmpty = false,
                hasAnySingleTasks = true,
                hasPlaylists = false,
            )
        )
        assertNull(
            resolveEmptyState(
                activeFilter = Filter.Downloading,
                filteredEmpty = false,
                hasAnySingleTasks = true,
                hasPlaylists = false,
            )
        )

        // All tab empty
        assertEquals(
            EmptyStateKind.FIRST_TIME_EMPTY,
            resolveEmptyState(
                activeFilter = Filter.All,
                filteredEmpty = true,
                hasAnySingleTasks = false,
                hasPlaylists = false,
            ),
        )
        assertEquals(
            EmptyStateKind.ALL_ONLY_PLAYLISTS,
            resolveEmptyState(
                activeFilter = Filter.All,
                filteredEmpty = true,
                hasAnySingleTasks = false,
                hasPlaylists = true,
            ),
        )

        // Downloading tab empty: first-time only when queue is completely empty,
        // otherwise DOWNLOADING_EMPTY when All already has items or playlists exist.
        assertEquals(
            EmptyStateKind.FIRST_TIME_EMPTY,
            resolveEmptyState(
                activeFilter = Filter.Downloading,
                filteredEmpty = true,
                hasAnySingleTasks = false,
                hasPlaylists = false,
            ),
        )
        assertEquals(
            EmptyStateKind.DOWNLOADING_EMPTY,
            resolveEmptyState(
                activeFilter = Filter.Downloading,
                filteredEmpty = true,
                hasAnySingleTasks = true,
                hasPlaylists = false,
            ),
        )
        assertEquals(
            EmptyStateKind.DOWNLOADING_EMPTY,
            resolveEmptyState(
                activeFilter = Filter.Downloading,
                filteredEmpty = true,
                hasAnySingleTasks = false,
                hasPlaylists = true,
            ),
        )

        // Finished and Canceled tabs empty
        assertEquals(
            EmptyStateKind.FINISHED_EMPTY,
            resolveEmptyState(
                activeFilter = Filter.Finished,
                filteredEmpty = true,
                hasAnySingleTasks = true,
                hasPlaylists = false,
            ),
        )
        assertEquals(
            EmptyStateKind.CANCELED_EMPTY,
            resolveEmptyState(
                activeFilter = Filter.Canceled,
                filteredEmpty = true,
                hasAnySingleTasks = true,
                hasPlaylists = false,
            ),
        )
    }

    @Test
    fun retryableCanceledTasks_excludesHeldErrorTasks() {
        val heldError = taskWithDistinctTime("held-error")
        val normalError = taskWithDistinctTime("normal-error")
        val entries =
            linkedMapOf(
                heldError to
                    state(
                        Error(RuntimeException("timeout"), RestartableAction.Download),
                        match = MatchResult(held = true),
                    ),
                normalError to
                    state(Error(RuntimeException("timeout"), RestartableAction.Download)),
            )

        assertEquals(listOf(normalError), retryableCanceledTasks(entries))
    }

    @Test
    fun networkPolicy_policyRevisionFlowAdvancesOnScopedPermitChangesWhileCanStartStaysTrue() {
        try {
            NetworkPolicy.resetForTest()
            NetworkPolicy.cellularAllowedProvider = { false }
            NetworkPolicy.clockMsProvider = { 10_000L }
            NetworkPolicy.setMeteredForTest(true)

            NetworkPolicy.allowMeteredOnce(setOf("a"))
            assertTrue(NetworkPolicy.canStartFlow.value)
            val revAfterA = NetworkPolicy.policyRevisionFlow.value

            NetworkPolicy.allowMeteredOnce(setOf("b"))
            assertTrue(NetworkPolicy.canStartFlow.value)
            val revAfterB = NetworkPolicy.policyRevisionFlow.value
            assertTrue(revAfterB > revAfterA)

            NetworkPolicy.allowMeteredOnce(setOf("a", "b"))
            assertTrue(NetworkPolicy.canStartFlow.value)
            val revAfterAB = NetworkPolicy.policyRevisionFlow.value
            assertTrue(revAfterAB > revAfterB)

            NetworkPolicy.revokeMetered(setOf("a"))
            assertTrue(NetworkPolicy.canStartFlow.value)
            val revAfterRevokeA = NetworkPolicy.policyRevisionFlow.value
            assertTrue(revAfterRevokeA > revAfterAB)
        } finally {
            NetworkPolicy.resetForTest()
        }
    }

    @Test
    fun inactivePlaylistBatchIds_selectsOnlyInactiveFailedCanceledOrUnmatchedBatches() {
        val activeBatch = BatchInfo(id = "b-active", title = "Active", provider = "Audible")
        val doneBatch = BatchInfo(id = "b-done", title = "Done", provider = "Audible")
        val failedBatch = BatchInfo(id = "b-err", title = "Errored", provider = "Audible")
        val heldBatch = BatchInfo(id = "b-held", title = "Unmatched", provider = "Audible")

        val groups =
            listOf(
                BatchGroup(
                    batch = activeBatch,
                    entries =
                        listOf(
                            taskWithDistinctTime("a1", batch = activeBatch) to
                                state(Running(Job(), "a1", 0.5f))
                        ),
                ),
                BatchGroup(
                    batch = doneBatch,
                    entries =
                        listOf(
                            taskWithDistinctTime("d1", batch = doneBatch) to
                                state(Completed("/tmp/d1.mp3"))
                        ),
                ),
                BatchGroup(
                    batch = failedBatch,
                    entries =
                        listOf(
                            taskWithDistinctTime("e1", batch = failedBatch) to
                                state(Error(RuntimeException("boom"), RestartableAction.Download))
                        ),
                ),
                BatchGroup(
                    batch = heldBatch,
                    entries =
                        listOf(
                            taskWithDistinctTime("h1", batch = heldBatch) to
                                state(
                                    Canceled(RestartableAction.Download),
                                    match = MatchResult(flagged = true, held = true),
                                )
                        ),
                ),
            )

        assertEquals(listOf("b-err", "b-held"), inactivePlaylistBatchIds(groups))
    }

    @Test
    fun batchResumeActionIsRetry_trueOnlyWhenAllResumableEntriesAreErrors() {
        val errorEntry =
            taskWithDistinctTime("e1") to
                state(Error(RuntimeException("fail"), RestartableAction.Download))
        val canceledEntry = taskWithDistinctTime("c1") to state(Canceled(RestartableAction.Download))
        val doneEntry = taskWithDistinctTime("d1") to state(Completed("/tmp/d1.mp3"))

        assertTrue(batchResumeActionIsRetry(listOf(errorEntry)))
        assertTrue(batchResumeActionIsRetry(listOf(errorEntry, doneEntry)))
        assertFalse(batchResumeActionIsRetry(listOf(canceledEntry)))
        assertFalse(batchResumeActionIsRetry(listOf(errorEntry, canceledEntry)))
        assertFalse(batchResumeActionIsRetry(listOf(doneEntry)))
    }

    @Test
    fun downloadingTabAndRetryableCanceledTasks_excludeBatchedCanceledAndErroredEntries() {
        val batch = BatchInfo(id = "b-mix", title = "Mix", provider = "YouTube")
        val topCanceled = taskWithDistinctTime("top-c")
        val batchCanceled = taskWithDistinctTime("batch-c", batch = batch)
        val batchError = taskWithDistinctTime("batch-e", batch = batch)

        val entries =
            linkedMapOf(
                topCanceled to state(Canceled(RestartableAction.Download)),
                batchCanceled to state(Canceled(RestartableAction.Download)),
                batchError to state(Error(RuntimeException("boom"), RestartableAction.Download)),
            )

        assertTrue(tabShows(Filter.Downloading, topCanceled to entries.getValue(topCanceled)))
        assertFalse(tabShows(Filter.Downloading, batchCanceled to entries.getValue(batchCanceled)))
        assertFalse(tabShows(Filter.Downloading, batchError to entries.getValue(batchError)))
        assertEquals(listOf(topCanceled), retryableCanceledTasks(entries))
    }
}
