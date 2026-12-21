package com.sleeve.app.download.engine

import com.sleeve.app.ghostengine.GhostEngine.EngineProgress
import com.sleeve.app.ghostengine.GhostEngine.TaskState
import com.yausername.youtubedl_android.YoutubeDLException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Inputs the failure plan must refuse to treat as a failover, or must not leak. */
class GhostFailoverCounterexamplesTest {
    private fun outcome(
        error: String,
        state: TaskState = TaskState.ERROR,
        failoverReason: String = "",
        ssrfBlocked: Boolean = false,
    ) =
        EngineProgress(
            taskId = "t",
            state = state,
            downloadedBytes = 1024,
            totalBytes = 4096,
            speedBps = 0,
            error = error,
            failoverReason = failoverReason,
            ssrfBlocked = ssrfBlocked,
        )

    @Test
    fun `every recognised trigger hands over to yt-dlp and drops the checkpoint`() {
        val triggers =
            mapOf(
                "HTTP 403 for range 0-1023" to "HTTP 403",
                "HTTP 429 for range 0-1023" to "HTTP 429",
                "HTTP 503 for range 0-1023" to "HTTP 503",
                "range throttled below the floor" to "throttled",
                "server ignored Range header" to "Range ignored",
            )
        for ((error, reason) in triggers) {
            val plan = GhostHttpTransferEngine.planGhostFailure(outcome(error))
            val failure = plan.error as? GhostFailoverException
            assertEquals(error, reason, failure?.failoverReason)
            assertFalse(error, plan.keepCheckpoint)
        }
    }

    @Test
    fun `an error that names no trigger is not a failover and keeps its checkpoint`() {
        val plan = GhostHttpTransferEngine.planGhostFailure(outcome("connection reset by peer"))
        assertFalse(plan.error is GhostFailoverException)
        assertTrue(plan.error is YoutubeDLException)
        assertTrue(plan.keepCheckpoint)
    }

    @Test
    fun `a finished or canceled transfer is never classified as a failover`() {
        for (state in listOf(TaskState.COMPLETED, TaskState.CANCELLED)) {
            assertNull(
                state.name,
                classifyFailoverReason(outcome("HTTP 429", state = state, failoverReason = "HTTP 429")),
            )
        }
        assertNull(classifyFailoverReason(null))
    }

    @Test
    fun `an ssrf block wins over a failover reason and is not retryable through yt-dlp`() {
        val plan =
            GhostHttpTransferEngine.planGhostFailure(
                outcome("HTTP 403", failoverReason = "HTTP 403", ssrfBlocked = true)
            )
        assertTrue(plan.error is GhostSsrfBlockedException)
        assertFalse(plan.keepCheckpoint)
    }

    @Test
    fun `no failure message carries the url query or a header value the engine saw`() {
        val leaky =
            listOf(
                "ssrf blocked redirect to non-public host: https://10.0.0.1/v.mp4?token=secret123&sig=xyz",
                "HTTP 403 for https://cdn.example/v.mp4?token=secret123&sig=xyz",
                "HTTP 429 fetching https://user:pw@cdn.example/v.mp4?token=secret123",
            )
        for (error in leaky) {
            for (blocked in listOf(true, false)) {
                val message =
                    GhostHttpTransferEngine.planGhostFailure(outcome(error, ssrfBlocked = blocked))
                        .error
                        .message
                        .orEmpty()
                for (secret in listOf("secret123", "sig=xyz", "user:pw", "/v.mp4")) {
                    assertFalse("$secret leaked in: $message", message.contains(secret))
                }
            }
        }
    }
}
