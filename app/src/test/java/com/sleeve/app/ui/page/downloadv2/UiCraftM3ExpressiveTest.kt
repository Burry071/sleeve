package com.sleeve.app.ui.page.downloadv2

import com.sleeve.app.download.MatchPhase
import com.sleeve.app.download.Task
import com.sleeve.app.download.Task.DownloadState.Canceled
import com.sleeve.app.download.Task.DownloadState.Completed
import com.sleeve.app.download.Task.DownloadState.FetchingInfo
import com.sleeve.app.download.Task.DownloadState.ReadyWithInfo
import com.sleeve.app.download.Task.DownloadState.Idle
import com.sleeve.app.download.Task.DownloadState.Error
import com.sleeve.app.download.Task.DownloadState.Running
import com.sleeve.app.download.Task.RestartableAction
import com.sleeve.app.ui.page.videolist.formatExtractorChipLabel
import com.sleeve.app.util.DownloadUtil
import kotlinx.coroutines.Job
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class UiCraftM3ExpressiveTest {

    private fun sampleTask(id: String): Task =
        Task(
            url = "https://example.com/$id",
            preferences = DownloadUtil.DownloadPreferences.EMPTY,
        )

    private fun sampleState(downloadState: Task.DownloadState): Task.State =
        Task.State(
            downloadState = downloadState,
            videoInfo = null,
            viewState = Task.ViewState(),
        )

    @Test
    fun hasVisualThumbnail_rejectsNullAndBlankStrings() {
        assertFalse(hasVisualThumbnail(null))
        assertFalse(hasVisualThumbnail(""))
        assertFalse(hasVisualThumbnail("   "))
        assertTrue(hasVisualThumbnail("https://cdn.example.com/thumb.jpg"))
        assertTrue(hasVisualThumbnail(12345))
    }

    @Test
    fun shouldOmitProgressPercentageInStatePill_onlyOmitsWhenRunningWithLiveTelemetry() {
        val running = Running(Job(), "Ghost: 40%", 0.4f)
        assertTrue(shouldOmitProgressPercentageInStatePill(running, hasLiveTelemetry = true))
        assertFalse(shouldOmitProgressPercentageInStatePill(running, hasLiveTelemetry = false))
        assertFalse(
            shouldOmitProgressPercentageInStatePill(
                Completed("/sdcard/video.mp4"),
                hasLiveTelemetry = true,
            )
        )
        assertFalse(
            shouldOmitProgressPercentageInStatePill(
                Canceled(RestartableAction.Download),
                hasLiveTelemetry = true,
            )
        )
        assertFalse(
            shouldOmitProgressPercentageInStatePill(
                Error(RuntimeException("boom"), RestartableAction.Download),
                hasLiveTelemetry = true,
            )
        )
    }

    @Test
    fun shouldCollapseSingleEntryBatch_trueOnlyForSingleEntry() {
        val single = listOf(sampleTask("1") to sampleState(Canceled(RestartableAction.Download)))
        val pair =
            listOf(
                sampleTask("1") to sampleState(Canceled(RestartableAction.Download)),
                sampleTask("2") to sampleState(Completed(null)),
            )
        assertFalse(shouldCollapseSingleEntryBatch(emptyList()))
        assertTrue(shouldCollapseSingleEntryBatch(single))
        assertFalse(shouldCollapseSingleEntryBatch(pair))
    }

    @Test
    fun shouldShowRowActionButton_hidesDeadCircleOnHeldMatchOnly() {
        val canceled = Canceled(RestartableAction.Download)
        assertFalse(shouldShowRowActionButton(canceled, MatchPhase.Held))
        assertTrue(shouldShowRowActionButton(canceled, MatchPhase.None))
        assertTrue(shouldShowRowActionButton(canceled, MatchPhase.NeedsReview))
        assertTrue(shouldShowRowActionButton(Completed("/tmp/book.m4b"), MatchPhase.NeedsReview))
        assertTrue(shouldShowRowActionButton(Running(Job(), "", 0.5f), MatchPhase.SwapPending))
        assertTrue(
            shouldShowRowActionButton(
                Error(RuntimeException("err"), RestartableAction.Download),
                MatchPhase.None,
            )
        )
    }

    @Test
    fun songRow_showsOneStatusForQueuedAndMovingSongsAndKeepsRecoveryActions() {
        val queued = listOf(Idle, ReadyWithInfo, FetchingInfo(Job(), "id"), Running(Job(), "", 0.5f))
        queued.forEach { assertFalse(it.toString(), shouldShowRowCircle(it, MatchPhase.None)) }
        assertTrue(shouldShowRowCircle(Canceled(RestartableAction.Download), MatchPhase.None))
        assertTrue(shouldShowRowCircle(Completed("/tmp/a.mp3"), MatchPhase.None))
        assertTrue(
            shouldShowRowCircle(Error(RuntimeException("err"), RestartableAction.Download), MatchPhase.None)
        )
        assertFalse(shouldShowRowCircle(Canceled(RestartableAction.Download), MatchPhase.Held))
    }

    @Test
    fun matchReviewDeduplicationHelpers_suppressDuplicateSingleBookHeaderAndHint() {
        assertFalse(
            shouldShowInnerRowTitle(
                flaggedCount = 1,
                headerTitle = "Educated — Tara Westover",
                rowTitle = "Educated — Tara Westover",
            )
        )
        assertFalse(
            shouldShowInnerRowTitle(
                flaggedCount = 1,
                headerTitle = "  Educated — Tara Westover ",
                rowTitle = "educated — tara westover",
            )
        )
        assertTrue(
            shouldShowInnerRowTitle(
                flaggedCount = 2,
                headerTitle = "Educated — Tara Westover",
                rowTitle = "Educated — Tara Westover",
            )
        )
        assertTrue(
            shouldShowInnerRowTitle(
                flaggedCount = 1,
                headerTitle = "Audiobook playlist",
                rowTitle = "Educated — Tara Westover",
            )
        )

        assertFalse(shouldShowRowHeldHint(heldOnlyHeader = true, verifiedSplit = false))
        assertTrue(shouldShowRowHeldHint(heldOnlyHeader = true, verifiedSplit = true))
        assertTrue(shouldShowRowHeldHint(heldOnlyHeader = false, verifiedSplit = false))
    }

    @Test
    fun formatHumanDuration_formatsHoursMinutesAndSecondsReadably() {
        assertEquals("", formatHumanDuration(0L))
        assertEquals("", formatHumanDuration(-10L))
        assertEquals("25s", formatHumanDuration(25L))
        assertEquals("3m 45s", formatHumanDuration(225L))
        assertEquals("10m", formatHumanDuration(600L))
        assertEquals("42m", formatHumanDuration(2525L))
        assertEquals("1h", formatHumanDuration(3600L))
        assertEquals("9h 17m", formatHumanDuration(33_428L))
    }

    @Test
    fun formatHumanDurationDelta_formatsAudiobookPercentAndTrackSeconds() {
        // 557:08 (33428s) vs 12h 10m (43800s) -> 24% shorter
        assertEquals("24% shorter", formatHumanDurationDelta(33_428L, 43_800_000L))
        // 15% longer audiobook
        assertEquals("15% longer", formatHumanDurationDelta(50_370L, 43_800_000L))
        // Short music track delta
        assertEquals("+12s", formatHumanDurationDelta(225L, 213_000L))
        assertEquals("-1m 5s", formatHumanDurationDelta(180L, 245_000L))
        // Exact match or unknown side
        assertNull(formatHumanDurationDelta(225L, 225_000L))
        assertNull(formatHumanDurationDelta(0L, 225_000L))
        assertNull(formatHumanDurationDelta(225L, 0L))
    }

    @Test
    fun shouldPauseContinuousMotion_pausesWhenReducedOrScrolling() {
        assertFalse(shouldPauseContinuousMotion(reducedMotion = false, isScrolling = false))
        assertTrue(shouldPauseContinuousMotion(reducedMotion = true, isScrolling = false))
        assertTrue(shouldPauseContinuousMotion(reducedMotion = false, isScrolling = true))
        assertTrue(shouldPauseContinuousMotion(reducedMotion = true, isScrolling = true))
    }

    @Test
    fun formatExtractorChipLabel_mapsInternalNamesToUserFacingLabels() {
        assertEquals("Direct", formatExtractorChipLabel("SleeveDirect"))
        assertEquals("Direct", formatExtractorChipLabel("sleevedirect"))
        assertEquals("Local", formatExtractorChipLabel("file"))
        assertEquals("Local", formatExtractorChipLabel("FILE"))
        assertEquals("Other", formatExtractorChipLabel("   "))
        assertEquals("YouTube", formatExtractorChipLabel("YouTube"))
    }
}
