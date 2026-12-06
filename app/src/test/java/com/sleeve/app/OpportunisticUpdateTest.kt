package com.sleeve.app

import com.sleeve.app.util.LaunchResult
import com.sleeve.app.util.LaunchSkip
import com.sleeve.app.util.OpportunisticUpdate
import com.sleeve.app.util.UpdateOutcome
import com.sleeve.app.util.UpdaterPolicy
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The launch check's order of steps and its first-run and cooldown behaviour.
 * Every Android dependency is a lambda that appends to [log], so the order is
 * the thing under test.
 */
class OpportunisticUpdateTest {
    private val log = mutableListOf<String>()
    private val hour = 60 * 60 * 1000L
    private val day = 24 * hour

    private fun run(
        network: Boolean = true,
        due: Boolean = true,
        transfers: Int = 0,
        outcome: UpdateOutcome = UpdateOutcome.Succeeded("2026.12.06"),
    ): LaunchResult = runBlocking {
        OpportunisticUpdate.run(
            awaitFirstFrame = { log += "frame" },
            awaitEnginesReady = { log += "engines" },
            networkAllowed = {
                log += "network"
                network
            },
            isDue = {
                log += "due"
                due
            },
            activeTransfers = {
                log += "transfers"
                transfers
            },
            update = {
                log += "update"
                outcome
            },
        )
    }

    @Test
    fun `nothing is read before the first frame and the update is last`() {
        val result = run()
        assertEquals(
            listOf("frame", "network", "due", "engines", "transfers", "update"),
            log,
        )
        assertEquals(LaunchResult.Ran(UpdateOutcome.Succeeded("2026.12.06")), result)
    }

    @Test
    fun `a metered network skips before the schedule is even read`() {
        val result = run(network = false)
        assertEquals(LaunchResult.Skipped(LaunchSkip.Network), result)
        assertEquals(listOf("frame", "network"), log)
    }

    @Test
    fun `a check that is not due never waits for the engines`() {
        val result = run(due = false)
        assertEquals(LaunchResult.Skipped(LaunchSkip.NotDue), result)
        assertFalse("engines" in log)
        assertFalse("update" in log)
    }

    @Test
    fun `a running transfer defers the check without an update`() {
        val result = run(transfers = 1)
        assertEquals(LaunchResult.Skipped(LaunchSkip.Transfers), result)
        assertTrue("engines" in log)
        assertFalse("update" in log)
    }

    @Test
    fun `a gate that refuses the swap surfaces as Busy and is not retried here`() {
        val result = run(outcome = UpdateOutcome.Busy)
        assertEquals(LaunchResult.Ran(UpdateOutcome.Busy), result)
        assertEquals(1, log.count { it == "update" })
    }

    // First run and cooldown, through the real policy rather than a stub.

    @Test
    fun `a first launch with default preferences is due on any build`() {
        // Defaults: auto-update on, no success or failure recorded, stored build 0.
        for (sameBuild in listOf(true, false)) {
            assertTrue(
                UpdaterPolicy.isDue(
                    now = 1_000 * day,
                    lastSuccess = 0,
                    lastFailure = 0,
                    intervalMs = day,
                    failureCount = 0,
                    autoUpdate = true,
                    sameBuild = sameBuild,
                )
            )
        }
    }

    @Test
    fun `a first launch is due even if auto-update was switched off before any success`() {
        assertTrue(
            UpdaterPolicy.isDue(
                now = 1_000 * day,
                lastSuccess = 0,
                lastFailure = 0,
                intervalMs = day,
                failureCount = 0,
                autoUpdate = false,
                sameBuild = false,
            )
        )
    }

    @Test
    fun `after a success the check waits out the interval`() {
        val success = 1_000 * day
        fun due(now: Long) =
            UpdaterPolicy.isDue(now, success, 0, day, 0, autoUpdate = true, sameBuild = true)
        assertFalse(due(success + hour))
        assertFalse(due(success + day - 1))
        assertTrue(due(success + day))
    }

    @Test
    fun `after a failure the retry cooldown is six hours not the interval`() {
        val failure = 1_000 * day
        fun due(now: Long) =
            UpdaterPolicy.isDue(
                now = now,
                lastSuccess = failure - 3 * day,
                lastFailure = failure,
                intervalMs = 7 * day,
                failureCount = 1,
                autoUpdate = true,
                sameBuild = true,
            )
        assertFalse(due(failure + 5 * hour))
        assertTrue(due(failure + 6 * hour))
    }

    @Test
    fun `five failures stand the check down until the next build`() {
        fun due(sameBuild: Boolean, failures: Int) =
            UpdaterPolicy.isDue(
                now = 2_000 * day,
                lastSuccess = 0,
                lastFailure = 1_000 * day,
                intervalMs = day,
                failureCount = failures,
                autoUpdate = true,
                sameBuild = sameBuild,
            )
        assertFalse(due(sameBuild = true, failures = UpdaterPolicy.MAX_AUTO_FAILURES))
        // The caller zeroes the streak for a new build, which lifts the stand-down.
        assertTrue(due(sameBuild = false, failures = 0))
    }

    @Test
    fun `a busy outcome leaves the schedule untouched`() {
        assertTrue(UpdaterPolicy.bookkeeping(UpdateOutcome.Busy, 240, 1L).isEmpty())
    }
}
