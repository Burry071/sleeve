package com.sleeve.app.download

import com.sleeve.app.download.Task.DownloadState
import com.sleeve.app.download.Task.DownloadState.Canceled
import com.sleeve.app.download.Task.DownloadState.Completed
import com.sleeve.app.download.Task.DownloadState.Error
import com.sleeve.app.download.Task.DownloadState.Idle
import com.sleeve.app.download.Task.DownloadState.ReadyWithInfo
import com.sleeve.app.download.Task.RestartableAction
import com.sleeve.app.ui.page.downloadv2.CardErrorCategory
import com.sleeve.app.ui.page.downloadv2.classifyCardError
import com.sleeve.app.ui.page.downloadv2.errorCardActions
import com.sleeve.app.ui.page.downloadv2.hasCookieAction
import com.sleeve.app.util.DownloadErrorMessages
import com.sleeve.app.util.DownloadErrorMessages.ErrorFamily
import com.sleeve.app.download.model.DownloadPreferences
import com.sleeve.app.download.model.DownloadPreferencesFactory
import java.io.IOException
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BatchCircuitBreakerTest {

    private val json = Json { ignoreUnknownKeys = true }

    private fun batchTask(
        batchId: String?,
        index: Int,
        preferences: DownloadPreferences = DownloadPreferencesFactory.EMPTY,
    ): Task {
        val batch = batchId?.let { BatchInfo(id = it, title = "Playlist $it", provider = "Spotify") }
        return Task(
            url = if (batchId != null) "metadata://Spotify/$batchId/$index" else "https://example.com/$index",
            type =
                if (batchId != null) Task.TypeInfo.MetadataTrack(index = index, title = "Song $index")
                else Task.TypeInfo.URL,
            preferences = preferences,
            batch = batch,
            id = "${batchId ?: "single"}-$index",
        )
    }

    private fun taskState(downloadState: DownloadState): Task.State =
        Task.State(downloadState = downloadState, videoInfo = null, viewState = Task.ViewState())

    @Test
    fun `1 and 2 consecutive BOT_CHECK errors do not trip the breaker`() {
        val breaker = BatchCircuitBreaker()

        assertFalse(breaker.recordFailure("batch-1", ErrorReason.BOT_CHECK))
        assertEquals(1, breaker.currentStreak("batch-1"))
        assertFalse(breaker.isTripped("batch-1"))

        assertFalse(breaker.recordFailure("batch-1", ErrorReason.BOT_CHECK))
        assertEquals(2, breaker.currentStreak("batch-1"))
        assertFalse(breaker.isTripped("batch-1"))
    }

    @Test
    fun `a completed track resets the consecutive counter to 0`() {
        val breaker = BatchCircuitBreaker()

        assertFalse(breaker.recordFailure("batch-1", ErrorReason.BOT_CHECK))
        assertFalse(breaker.recordFailure("batch-1", ErrorReason.BOT_CHECK))
        assertEquals(2, breaker.currentStreak("batch-1"))

        breaker.recordCompleted("batch-1")
        assertEquals(0, breaker.currentStreak("batch-1"))
        assertFalse(breaker.isTripped("batch-1"))

        assertFalse(breaker.recordFailure("batch-1", ErrorReason.BOT_CHECK))
        assertFalse(breaker.recordFailure("batch-1", ErrorReason.BOT_CHECK))
        assertEquals(2, breaker.currentStreak("batch-1"))
        assertFalse(breaker.isTripped("batch-1"))

        // Only a 3rd consecutive failure after reset trips the breaker.
        assertTrue(breaker.recordFailure("batch-1", ErrorReason.BOT_CHECK))
        assertTrue(breaker.isTripped("batch-1"))
    }

    @Test
    fun `non-BOT_CHECK errors never increment or trip the breaker`() {
        val breaker = BatchCircuitBreaker()

        assertFalse(breaker.recordFailure("batch-1", ErrorReason.LOGIN_REQUIRED))
        assertFalse(breaker.recordFailure("batch-1", ErrorReason.PLAYLIST_SHIFTED))
        assertFalse(breaker.recordFailure("batch-1", ErrorReason.ALREADY_DOWNLOADED))
        assertFalse(breaker.recordFailure("batch-1", ErrorReason.STREAM_ENDED))
        assertFalse(breaker.recordFailure("batch-1", null))
        assertEquals(0, breaker.currentStreak("batch-1"))
        assertFalse(breaker.isTripped("batch-1"))

        val notFound = DownloadErrorMessages.classify("HTTP Error 404: Not Found")
        val timeout = DownloadErrorMessages.classify("timed out")
        val login = DownloadErrorMessages.classify("Sign in to confirm your age")
        assertEquals(ErrorFamily.NOT_FOUND, notFound)
        assertEquals(ErrorFamily.TIMEOUT, timeout)
        assertEquals(ErrorFamily.LOGIN_REQUIRED, login)
    }

    @Test
    fun `rate limit failures count toward the breaker and trip at three`() {
        val breaker = BatchCircuitBreaker()

        assertFalse(breaker.recordFailure("batch-1", ErrorReason.RATE_LIMIT))
        assertFalse(breaker.recordFailure("batch-1", ErrorReason.RATE_LIMIT))
        assertEquals(2, breaker.currentStreak("batch-1"))
        assertTrue(breaker.recordFailure("batch-1", ErrorReason.RATE_LIMIT))
        assertTrue(breaker.isTripped("batch-1"))
    }

    @Test
    fun `a completion resets a rate limit streak`() {
        val breaker = BatchCircuitBreaker()

        assertFalse(breaker.recordFailure("batch-1", ErrorReason.RATE_LIMIT))
        assertFalse(breaker.recordFailure("batch-1", ErrorReason.RATE_LIMIT))
        breaker.recordCompleted("batch-1")
        assertEquals(0, breaker.currentStreak("batch-1"))
        assertFalse(breaker.recordFailure("batch-1", ErrorReason.RATE_LIMIT))
        assertFalse(breaker.isTripped("batch-1"))
    }

    @Test
    fun `single-item BOT_CHECK with null batchId never trips the breaker`() {
        val breaker = BatchCircuitBreaker()

        repeat(5) {
            assertFalse(breaker.recordFailure(null, ErrorReason.BOT_CHECK))
        }
        assertEquals(0, breaker.currentStreak(null))
        assertFalse(breaker.isTripped(null))
    }

    @Test
    fun `3 consecutive BOT_CHECK errors trip once and pause only remaining items in that batch`() {
        val breaker = BatchCircuitBreaker()
        val tasks = mutableMapOf<Task, Task.State>()

        val b1t0Done = batchTask("b1", 0)
        val b1t1Bot = batchTask("b1", 1)
        val b1t2Bot = batchTask("b1", 2)
        val b1t3Bot = batchTask("b1", 3)
        val b1t4Idle = batchTask("b1", 4)
        val b1t5Ready = batchTask("b1", 5)

        val b2t0Idle = batchTask("b2", 0)
        val singleIdle = batchTask(null, 0)

        tasks[b1t0Done] = taskState(Completed("/tmp/done.m4a"))
        tasks[b1t1Bot] = taskState(Error(Throwable(), RestartableAction.FetchInfo, reason = ErrorReason.BOT_CHECK))
        tasks[b1t2Bot] = taskState(Error(Throwable(), RestartableAction.FetchInfo, reason = ErrorReason.BOT_CHECK))
        tasks[b1t3Bot] = taskState(Error(Throwable(), RestartableAction.Download, reason = ErrorReason.BOT_CHECK))
        tasks[b1t4Idle] = taskState(Idle)
        tasks[b1t5Ready] = taskState(ReadyWithInfo)
        tasks[b2t0Idle] = taskState(Idle)
        tasks[singleIdle] = taskState(Idle)

        assertFalse(breaker.recordFailure(b1t1Bot.batch?.id, (tasks[b1t1Bot]!!.downloadState as Error).reason))
        assertFalse(breaker.recordFailure(b1t2Bot.batch?.id, (tasks[b1t2Bot]!!.downloadState as Error).reason))
        assertTrue(breaker.recordFailure(b1t3Bot.batch?.id, (tasks[b1t3Bot]!!.downloadState as Error).reason))
        // Duplicate 4th concurrent failure does not re-trip.
        assertFalse(breaker.recordFailure("b1", ErrorReason.BOT_CHECK))

        val stopTargets = BatchOps.stopTargets(tasks, "b1")
        stopTargets.forEach { target ->
            val prev = tasks[target]!!
            val next = TaskTransitions.cancelTarget(prev.downloadState, paused = true)!!
            tasks[target] = prev.copy(downloadState = next)
        }

        // Remaining b1 items paused cleanly; completed item, b2, and single item untouched.
        assertTrue(tasks[b1t0Done]!!.downloadState is Completed)
        assertTrue((tasks[b1t4Idle]!!.downloadState as Canceled).paused)
        assertTrue((tasks[b1t5Ready]!!.downloadState as Canceled).paused)
        assertEquals(Idle, tasks[b2t0Idle]!!.downloadState)
        assertEquals(Idle, tasks[singleIdle]!!.downloadState)

        assertTrue(
            isBotCheckPausedBatch(
                batchId = "b1",
                trippedBatches = setOf("b1"),
                entries = BatchOps.entries(tasks, "b1"),
            )
        )
        assertFalse(
            isBotCheckPausedBatch(
                batchId = "b2",
                trippedBatches = setOf("b1"),
                entries = BatchOps.entries(tasks, "b2"),
            )
        )

        // Manual resume resets breaker and restarts only Canceled + Error tracks while keeping Completed.
        breaker.reset("b1")
        assertFalse(breaker.isTripped("b1"))
        assertEquals(0, breaker.currentStreak("b1"))

        val resumeTargets = BatchOps.resumeTargets(tasks, "b1")
        assertFalse(b1t0Done in resumeTargets)
        assertTrue(b1t1Bot in resumeTargets)
        assertTrue(b1t2Bot in resumeTargets)
        assertTrue(b1t3Bot in resumeTargets)
        assertTrue(b1t4Idle in resumeTargets)
        assertTrue(b1t5Ready in resumeTargets)

        resumeTargets.forEach { target ->
            val prev = tasks[target]!!
            val next =
                TaskTransitions.restartTarget(
                    prev.downloadState,
                    isCustomCommand = target.type is Task.TypeInfo.CustomCommand,
                )!!
            tasks[target] = prev.copy(downloadState = next)
        }
        assertTrue(tasks[b1t0Done]!!.downloadState is Completed)
        assertEquals(Idle, tasks[b1t4Idle]!!.downloadState)
        assertEquals(ReadyWithInfo, tasks[b1t5Ready]!!.downloadState)
        assertFalse(
            isBotCheckPausedBatch(
                batchId = "b1",
                trippedBatches = emptySet(),
                entries = BatchOps.entries(tasks, "b1"),
            )
        )
    }

    @Test
    fun `persisted ErrorReason BOT_CHECK and confirm you are a person copy stay BOT_CHECK across reload`() {
        val raw = IOException("Sign in to confirm you're not a bot. Use --cookies for the authentication.")
        val mapped = DownloadErrorMessages.BotCheckError(
            "The site wants to confirm you are a person. Sign in to it in Settings -> Cookies & profiles, enable Cookies for the download, and retry.",
            raw,
        )
        assertEquals(ErrorReason.BOT_CHECK, DownloadErrorMessages.errorReasonOf(mapped))
        assertTrue(DownloadErrorMessages.LoginRequiredError::class.java.isInstance(mapped))

        val live =
            Error(
                throwable = mapped,
                action = RestartableAction.Download,
                message = mapped.message.orEmpty(),
                reason = DownloadErrorMessages.errorReasonOf(mapped),
            )
        val encoded = json.encodeToString(DownloadState.serializer(), live)
        val restored = json.decodeFromString(DownloadState.serializer(), encoded) as Error

        assertEquals(ErrorReason.BOT_CHECK, restored.reason)
        assertEquals(CardErrorCategory.BOT_CHECK, classifyCardError(restored))
        assertEquals(ErrorFamily.BOT_CHECK, DownloadErrorMessages.classify(restored.message))
        assertTrue(hasCookieAction(restored))
        val actions = errorCardActions(restored)
        assertTrue(actions.showCookies)
        assertTrue(actions.cookiesPrimary)
        assertTrue(actions.showRetry)
    }
}
