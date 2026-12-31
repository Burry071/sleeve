package com.sleeve.app.ui.page.downloadv2

import com.sleeve.app.ghostengine.GhostEngine.EngineProgress
import com.sleeve.app.ghostengine.GhostEngine.SegmentProgress
import com.sleeve.app.ghostengine.GhostEngine.TaskState
import java.util.Locale
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LiveTransferTelemetryTest {

    @Test
    fun `shouldReduceMotion honors animator duration scale zero and low-RAM devices`() {
        assertFalse(shouldReduceMotion(animatorDurationScale = 1f, isLowRamDevice = false))
        assertFalse(shouldReduceMotion(animatorDurationScale = 0.5f, isLowRamDevice = false))
        assertTrue(shouldReduceMotion(animatorDurationScale = 0f, isLowRamDevice = false))
        assertTrue(shouldReduceMotion(animatorDurationScale = -1f, isLowRamDevice = false))
        assertTrue(shouldReduceMotion(animatorDurationScale = 1f, isLowRamDevice = true))
    }

    @Test
    fun `formatTransferSpeed formats bytes, KB, and MB cleanly and rejects non-positive speeds`() {
        assertNull(formatTransferSpeed(0L))
        assertNull(formatTransferSpeed(-500L))
        assertEquals("512 B/s", formatTransferSpeed(512L))
        assertEquals("500 KB/s", formatTransferSpeed(500L * 1_024L))
        assertEquals("12.5 MB/s", formatTransferSpeed((12.5 * 1_048_576.0).toLong()))
    }

    @Test
    fun `formatProgressPercent keeps a dot decimal under German locale`() {
        val previous = Locale.getDefault()
        try {
            Locale.setDefault(Locale.GERMAN)
            assertEquals("59.0%", formatProgressPercent(0.59f))
            assertEquals("100.0%", formatProgressPercent(1f))
        } finally {
            Locale.setDefault(previous)
        }
    }

    @Test
    fun `formatTransferEta computes seconds, minutes, and hours and hides invalid or absurd values`() {
        assertNull(formatTransferEta(downloadedBytes = 100L, totalBytes = -1L, speedBps = 100L))
        assertNull(formatTransferEta(downloadedBytes = 100L, totalBytes = 1_000L, speedBps = 0L))
        assertNull(formatTransferEta(downloadedBytes = 1_000L, totalBytes = 1_000L, speedBps = 100L))
        assertEquals("14s", formatTransferEta(downloadedBytes = 0L, totalBytes = 14_000L, speedBps = 1_000L))
        assertEquals("3m 05s", formatTransferEta(downloadedBytes = 0L, totalBytes = 185_000L, speedBps = 1_000L))
        assertEquals("2h 05m", formatTransferEta(downloadedBytes = 0L, totalBytes = 7_500_000L, speedBps = 1_000L))
        assertNull(formatTransferEta(downloadedBytes = 0L, totalBytes = 1_000_000_000L, speedBps = 1L))
    }

    @Test
    fun `buildTransferTelemetryUi builds 8-segment Ghost telemetry with sorted slots, speed, and ETA`() {
        val segments =
            listOf(
                SegmentProgress(index = 2, downloadedBytes = 500L, totalBytes = 1_000L, active = true),
                SegmentProgress(index = 0, downloadedBytes = 1_000L, totalBytes = 1_000L, active = false),
                SegmentProgress(index = 1, downloadedBytes = 250L, totalBytes = 1_000L, active = true),
                SegmentProgress(index = 3, downloadedBytes = 0L, totalBytes = 1_000L, active = false),
                SegmentProgress(index = 4, downloadedBytes = 1_000L, totalBytes = 1_000L, active = false),
                SegmentProgress(index = 5, downloadedBytes = 750L, totalBytes = 1_000L, active = true),
                SegmentProgress(index = 6, downloadedBytes = 500L, totalBytes = 1_000L, active = true),
                SegmentProgress(index = 7, downloadedBytes = 0L, totalBytes = 1_000L, active = false),
            )
        val snap =
            EngineProgress(
                taskId = "task-1",
                state = TaskState.RUNNING,
                downloadedBytes = 4L * 1_048_576L,
                totalBytes = 8L * 1_048_576L,
                speedBps = 2L * 1_048_576L,
                segments = segments,
                engineName = "Ghost 8x",
            )

        val ui = buildTransferTelemetryUi(snap)
        assertNotNull(ui)
        ui!!
        assertEquals("Ghost 8x", ui.engineLabel)
        assertEquals(EngineBadgeKind.GHOST, ui.badgeKind)
        assertEquals(8, ui.segments.size)
        assertEquals((0..7).toList(), ui.segments.map { it.index })
        assertTrue(ui.segments[0].completed)
        assertFalse(ui.segments[0].active)
        assertEquals(0.25f, ui.segments[1].fraction, 0.001f)
        assertTrue(ui.segments[1].active)
        assertEquals("2.0 MB/s", ui.speedText)
        assertEquals("2s", ui.etaText)
        assertEquals("2.0 MB/s · ETA 2s", ui.metricsLine)
        assertEquals("4.0 MB / 8.0 MB", ui.bytesText)
        assertEquals(0.5f, ui.overallFraction!!, 0.001f)
        assertNull(ui.failoverNotice)
    }

    @Test
    fun `buildTransferTelemetryUi classifies N_m3u8DL-RE and yt-dlp failover cleanly without fake segments`() {
        val hlsSnap =
            EngineProgress(
                taskId = "hls-1",
                state = TaskState.RUNNING,
                downloadedBytes = 10L * 1_048_576L,
                totalBytes = 40L * 1_048_576L,
                speedBps = 5L * 1_048_576L,
                engineName = "N_m3u8DL-RE",
            )
        val hlsUi = buildTransferTelemetryUi(hlsSnap)!!
        assertEquals("N_m3u8DL-RE", hlsUi.engineLabel)
        assertEquals(EngineBadgeKind.NM3U8, hlsUi.badgeKind)
        assertTrue(hlsUi.segments.isEmpty())
        assertEquals("5.0 MB/s · ETA 6s", hlsUi.metricsLine)

        val failoverSnap =
            EngineProgress(
                taskId = "yt-1",
                state = TaskState.RUNNING,
                downloadedBytes = 2L * 1_048_576L,
                totalBytes = 10L * 1_048_576L,
                speedBps = 1L * 1_048_576L,
                engineName = "yt-dlp",
                failoverReason = "HTTP 403",
            )
        val failoverUi = buildTransferTelemetryUi(failoverSnap)!!
        assertEquals("yt-dlp", failoverUi.engineLabel)
        assertEquals(EngineBadgeKind.YTDLP, failoverUi.badgeKind)
        assertEquals("Switched from Ghost (HTTP 403)", failoverUi.failoverNotice)
    }

    @Test
    fun `buildTransferTelemetryUi falls back to progressText engine detection and returns null on unknown chatter`() {
        val fallbackYt =
            buildTransferTelemetryUi(
                progress = null,
                fallbackProgressText = "[download] 30.0% of 50.00MiB at 2.00MiB/s ETA 00:17",
                fallbackProgress = 0.30f,
            )
        assertNotNull(fallbackYt)
        assertEquals("yt-dlp", fallbackYt!!.engineLabel)
        assertEquals(EngineBadgeKind.YTDLP, fallbackYt.badgeKind)
        assertEquals(0.30f, fallbackYt.overallFraction!!, 0.001f)

        assertNull(
            buildTransferTelemetryUi(
                progress = null,
                fallbackProgressText = "[Merger] Merging formats into output.mp4",
                fallbackProgress = 1.0f,
            )
        )
        assertNull(buildTransferTelemetryUi(progress = null, fallbackProgressText = ""))
    }

    @Test
    fun `buildTransferTelemetryUi formats unknown-total downloaded bytes without inventing ETA`() {
        val snap =
            EngineProgress(
                taskId = "live-1",
                state = TaskState.RUNNING,
                downloadedBytes = 12L * 1_048_576L,
                totalBytes = -1L,
                speedBps = 2L * 1_048_576L,
                engineName = "yt-dlp",
                failoverReason = "throttled",
            )
        val ui = buildTransferTelemetryUi(snap)!!
        assertEquals("yt-dlp", ui.engineLabel)
        assertEquals("12.0 MB", ui.bytesText)
        assertEquals("2.0 MB/s", ui.speedText)
        assertNull(ui.etaText)
        assertEquals("2.0 MB/s", ui.metricsLine)
        assertEquals("Switched from Ghost (throttled)", ui.failoverNotice)
        assertNull(ui.overallFraction)
    }
}
