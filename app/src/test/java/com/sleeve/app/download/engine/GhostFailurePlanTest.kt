package com.sleeve.app.download.engine

import com.sleeve.app.ghostengine.GhostEngine.EngineProgress
import com.sleeve.app.ghostengine.GhostEngine.TaskState
import com.yausername.youtubedl_android.YoutubeDLException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class GhostFailurePlanTest {

    private fun failed(
        error: String,
        failoverReason: String = "",
        ssrfBlocked: Boolean = false,
        dnsUnresolved: Boolean = false,
    ) =
        EngineProgress(
            taskId = "t",
            state = TaskState.ERROR,
            downloadedBytes = 1024,
            totalBytes = 4096,
            speedBps = 0,
            error = error,
            failoverReason = failoverReason,
            ssrfBlocked = ssrfBlocked,
            dnsUnresolved = dnsUnresolved,
        )

    @Test
    fun `a dns miss keeps its checkpoint and stays terminal even with a failover reason`() {
        val plan =
            GhostHttpTransferEngine.planGhostFailure(
                failed("Unable to resolve host cdn.example", failoverReason = "HTTP 403", dnsUnresolved = true)
            )
        assertTrue(plan.keepCheckpoint)
        assertTrue(plan.error is GhostUnresolvedHostException)
    }

    @Test
    fun `a 403 that ended the run is a plain failover once the dns flag is cleared`() {
        // Python now reports dnsUnresolved only when DNS ended the run, so a
        // swallowed lookup miss earlier in step-down no longer relabels this.
        val plan = GhostHttpTransferEngine.planGhostFailure(failed("HTTP 403 for range 0-1023"))
        val error = plan.error
        assertTrue(error is GhostFailoverException)
        assertEquals("HTTP 403", (error as GhostFailoverException).failoverReason)
        assertFalse(plan.keepCheckpoint)
    }

    @Test
    fun `an ssrf block wipes the checkpoint and is terminal`() {
        val plan =
            GhostHttpTransferEngine.planGhostFailure(
                failed("ssrf blocked: x resolved to non-public 127.0.0.1", "HTTP 403", ssrfBlocked = true)
            )
        assertFalse(plan.keepCheckpoint)
        assertTrue(plan.error is GhostSsrfBlockedException)
    }

    @Test
    fun `a plain transfer error keeps its checkpoint for resume`() {
        val plan = GhostHttpTransferEngine.planGhostFailure(failed("connection reset"))
        assertTrue(plan.keepCheckpoint)
        assertTrue(plan.error is YoutubeDLException)
    }
}
