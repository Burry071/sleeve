package com.sleeve.app

import com.sleeve.app.download.BatchInfo
import com.sleeve.app.download.BatchOps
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
import com.sleeve.app.download.TASK_QUEUE_ORDER
import com.sleeve.app.util.DownloadUtil.DownloadPreferences
import kotlinx.coroutines.Job
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class BatchOpsTest {

    private val batch = BatchInfo(id = "batch-1", title = "Mix", provider = "Spotify")
    private val otherBatch = BatchInfo(id = "batch-2", title = "Other", provider = "YouTube")

    private fun task(batch: BatchInfo?, index: Int = 0): Task =
        Task(
            url = "metadata://Spotify/${batch?.id}/$index",
            type = Task.TypeInfo.MetadataTrack(index = index, title = "Song $index"),
            preferences = DownloadPreferences.EMPTY,
            batch = batch,
        )

    private val single =
        Task(url = "https://youtu.be/single", preferences = DownloadPreferences.EMPTY)

    private fun state(downloadState: Task.DownloadState) =
        Task.State(downloadState, null, Task.ViewState(title = "Song"))

    private val map: Map<Task, Task.State> =
        linkedMapOf(
            task(batch, 0) to state(Idle),
            task(batch, 1) to state(ReadyWithInfo),
            task(batch, 2) to state(FetchingInfo(Job(), "id-2")),
            task(batch, 3) to state(Running(Job(), "id-3", 0.4f)),
            task(batch, 4) to state(Canceled(RestartableAction.Download, 0.2f)),
            task(batch, 5) to state(Error(Throwable("boom"), RestartableAction.FetchInfo)),
            task(batch, 6) to state(Completed("/tmp/song6.m4a")),
            task(otherBatch, 0) to state(Completed(null)),
            single to state(Completed(null)),
        )

    @Test
    fun `stop targets only unfinished songs`() {
        val targets = BatchOps.stopTargets(map, batch.id)
        assertEquals(
            listOf(0, 1, 2, 3),
            targets.map { (it.type as Task.TypeInfo.MetadataTrack).index },
        )
    }

    @Test
    fun `resume targets only canceled and failed songs`() {
        val targets = BatchOps.resumeTargets(map, batch.id)
        assertEquals(listOf(4, 5), targets.map { (it.type as Task.TypeInfo.MetadataTrack).index })
    }

    @Test
    fun `resume targets leave a held pick alone`() {
        // A held book is Canceled so the review entry appears, but it has no
        // verified source: resuming it would only re-download the refused
        // upload. Its exit is an explicit pick in the review sheet.
        val held = task(batch, 7)
        val withHeld =
            map +
                (held to
                    Task.State(
                        Canceled(RestartableAction.Download),
                        null,
                        Task.ViewState(title = "Held"),
                        MatchResult(held = true, gateReason = "no full-length candidate"),
                    ))
        assertEquals(
            listOf(4, 5),
            BatchOps.resumeTargets(withHeld, batch.id)
                .map { (it.type as Task.TypeInfo.MetadataTrack).index },
        )
        // The same rule without the map, for the batch card's own button.
        assertEquals(
            listOf(4, 5),
            BatchOps.resumeTargets(withHeld.toList()).map {
                (it.type as Task.TypeInfo.MetadataTrack).index
            },
        )
    }

    @Test
    fun `summary counts each state once and excludes other batches`() {
        val summary = BatchOps.summary(map, batch.id)
        assertEquals(7, summary.total)
        assertEquals(1, summary.completed)
        assertEquals(0, summary.warned)
        assertEquals(1, summary.failed)
        assertEquals(1, summary.canceled)
        assertEquals(4, summary.unfinished)
        assertEquals(2, summary.active)
    }

    @Test
    fun `groups contain one entry per batch and exclude singles`() {
        val groups = BatchOps.groups(map)
        assertEquals(listOf("batch-1", "batch-2"), groups.map { it.batch.id })
        assertTrue(groups.flatMap { it.entries }.none { it.first == single })
        assertEquals(7, groups.first().summary.total)
    }

    @Test
    fun `dismissed batches are filtered out`() {
        val groups = BatchOps.groups(map, dismissed = setOf("batch-1"))
        assertEquals(listOf("batch-2"), groups.map { it.batch.id })
    }

    @Test
    fun `activity order puts batches with work left first`() {
        val done = BatchInfo(id = "done", title = "Done", provider = "YouTube")
        val failed = BatchInfo(id = "failed", title = "Failed", provider = "YouTube")
        val active = BatchInfo(id = "active", title = "Active", provider = "YouTube")
        val map =
            linkedMapOf(
                task(done, 0) to state(Completed(null)),
                task(failed, 0) to state(Error(Throwable("boom"), RestartableAction.Download)),
                task(active, 0) to state(Running(Job(), "id", 0.5f)),
            )
        assertEquals(
            listOf("active", "failed", "done"),
            BatchOps.activityOrder(BatchOps.groups(map)).map { it.batch.id },
        )
    }

    @Test
    fun `a warned completion is counted apart from the clean ones`() {
        val entries =
            listOf(
                task(batch, 0) to state(Completed("/tmp/a.m4a")),
                task(batch, 1) to state(Completed("/tmp/b.m4a", warning = "kept previous file")),
                task(batch, 2) to state(Completed(null)),
            )

        val summary = BatchOps.summary(entries)

        assertEquals(3, summary.completed)
        assertEquals(1, summary.warned)
        assertEquals(0, summary.failed)
    }

    @Test
    fun `an empty batch has a zero summary`() {
        val summary = BatchOps.summary(emptyList())
        assertEquals(0, summary.total)
        assertEquals(0, summary.active)
    }

    @Test
    fun `songs list in playlist order however the map iterates`() {
        val songs = (0 until 12).map { task(batch, it) }
        // A hash map gives no order at all; feed it every song in a scrambled order.
        val scrambled = HashMap<Task, Task.State>()
        songs.shuffled(java.util.Random(7)).forEach { scrambled[it] = state(Idle) }
        val listed = BatchOps.entries(scrambled, batch.id).map { (it.first.type as Task.TypeInfo.MetadataTrack).index }
        assertEquals((0 until 12).toList(), listed)
    }

    @Test
    fun `playlists list in the order they were queued`() {
        val first = task(batch, 0)
        Thread.sleep(3)
        val second = task(otherBatch, 0)
        val scrambled = HashMap<Task, Task.State>()
        listOf(second, first).forEach { scrambled[it] = state(Idle) }
        assertEquals(listOf(batch.id, otherBatch.id), BatchOps.groups(scrambled).map { it.batch.id })
    }

    @Test
    fun `the queue order puts earlier work first and breaks ties by position`() {
        val songs = (0 until 5).map { task(batch, it) }
        val sorted = songs.shuffled(java.util.Random(3)).sortedWith(TASK_QUEUE_ORDER)
        assertEquals(songs.map { it.id }, sorted.map { it.id })
    }
}
