package com.sleeve.app.download.engine

import com.sleeve.app.util.DownloadUtil
import com.sleeve.app.util.VideoInfo
import java.net.UnknownHostException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/** Drives the ladder policies with scripted rungs that mirror the production list. */
class TransferLadderTest {

    @Test
    fun `a declining rung is skipped and is not a failure`() = runBlocking {
        val job = sampleJob()
        val logs = mutableListOf<String>()
        val (nm3u8, nm3u8Engine) = scripted(PreferredEngine.NM3U8) { null }
        val (ghost, ghostEngine) = scripted(PreferredEngine.GHOST) { null }
        val (ytdlp, ytdlpEngine) =
            scripted(PreferredEngine.YTDLP) { Result.success(listOf("clip.mp4")) }

        val result = runLadder(job, listOf(nm3u8, ghost, ytdlp), logs)

        assertEquals(listOf("clip.mp4"), result.getOrThrow())
        assertEquals(listOf(job), nm3u8Engine.jobs)
        assertEquals(listOf(job), ghostEngine.jobs)
        assertSame(job, ytdlpEngine.jobs.single())
        assertEquals("", ytdlpEngine.jobs.single().failoverReason)
        assertTrue(logs.isEmpty())
    }

    @Test
    fun `a successful rung ends the ladder`() = runBlocking {
        val (ghost, _) = scripted(PreferredEngine.GHOST) { Result.success(listOf("clip.mp4")) }
        val (ytdlp, ytdlpEngine) =
            scripted(PreferredEngine.YTDLP) { Result.success(listOf("other.mp4")) }

        val result = runLadder(sampleJob(), listOf(ghost, ytdlp))

        assertEquals(listOf("clip.mp4"), result.getOrThrow())
        assertTrue(ytdlpEngine.jobs.isEmpty())
    }

    @Test
    fun `a terminal failure never reaches later rungs`() = runBlocking {
        val failure = IllegalStateException("nm3u8 broke")
        val (nm3u8, _) = scripted(PreferredEngine.NM3U8) { Result.failure(failure) }
        val (ghost, ghostEngine) =
            scripted(PreferredEngine.GHOST) { Result.success(listOf("ghost.mp4")) }
        val (ytdlp, ytdlpEngine) =
            scripted(PreferredEngine.YTDLP) { Result.success(listOf("yt.mp4")) }

        val result = runLadder(sampleJob(), listOf(nm3u8, ghost, ytdlp))

        assertSame(failure, result.exceptionOrNull())
        assertTrue(ghostEngine.jobs.isEmpty())
        assertTrue(ytdlpEngine.jobs.isEmpty())
    }

    @Test
    fun `a fall-through failure carries its reason to the next rung`() = runBlocking {
        val job = sampleJob(failoverReason = "earlier")
        val logs = mutableListOf<String>()
        val failure = GhostFailoverException("HTTP 403", "range GET refused")
        val (ghost, ghostEngine) = scripted(PreferredEngine.GHOST) { Result.failure(failure) }
        val (ytdlp, ytdlpEngine) =
            scripted(PreferredEngine.YTDLP) { Result.success(listOf("yt.mp4")) }

        val result = runLadder(job, listOf(ghost, ytdlp), logs)

        assertEquals(listOf("yt.mp4"), result.getOrThrow())
        assertSame(job, ghostEngine.jobs.single())
        assertEquals("HTTP 403", ytdlpEngine.jobs.single().failoverReason)
        assertEquals(job.taskId, ytdlpEngine.jobs.single().taskId)
        assertEquals(job.url, ytdlpEngine.jobs.single().url)
        assertEquals(listOf("Ghost handoff failed, retrying via yt-dlp: range GET refused"), logs)
    }

    @Test
    fun `a ghost failure without a failover reason keeps the reason already on the job`() =
        runBlocking {
            val job = sampleJob(failoverReason = "earlier")
            val logs = mutableListOf<String>()
            val (ghost, _) =
                scripted(PreferredEngine.GHOST) {
                    Result.failure(IllegalStateException("disk full"))
                }
            val (ytdlp, ytdlpEngine) =
                scripted(PreferredEngine.YTDLP) { Result.success(listOf("yt.mp4")) }

            val result = runLadder(job, listOf(ghost, ytdlp), logs)

            assertEquals(listOf("yt.mp4"), result.getOrThrow())
            assertSame(job, ytdlpEngine.jobs.single())
            assertEquals("earlier", ytdlpEngine.jobs.single().failoverReason)
            assertEquals(listOf("Ghost handoff failed, retrying via yt-dlp: disk full"), logs)
        }

    @Test
    fun `an SSRF block or a DNS miss from Ghost does not fall through`() = runBlocking {
        val failures =
            listOf(
                GhostSsrfBlockedException("Blocked unsafe direct URL (ssrf)"),
                GhostUnresolvedHostException("Unable to resolve host (dns)"),
            )
        for (failure in failures) {
            val logs = mutableListOf<String>()
            val (ghost, _) = scripted(PreferredEngine.GHOST) { Result.failure(failure) }
            val (ytdlp, ytdlpEngine) =
                scripted(PreferredEngine.YTDLP) { Result.success(listOf("yt.mp4")) }

            val result = runLadder(sampleJob(), listOf(ghost, ytdlp), logs)

            assertSame(failure, result.exceptionOrNull())
            assertTrue(ytdlpEngine.jobs.isEmpty())
            assertTrue(logs.isEmpty())
        }
    }

    @Test
    fun `a plain host error still falls through to the next rung`() = runBlocking {
        val failure = UnknownHostException("cdn.example")
        val (ghost, _) = scripted(PreferredEngine.GHOST) { Result.failure(failure) }
        val (ytdlp, ytdlpEngine) =
            scripted(PreferredEngine.YTDLP) { Result.success(listOf("yt.mp4")) }

        val result = runLadder(sampleJob(), listOf(ghost, ytdlp))

        assertEquals(listOf("yt.mp4"), result.getOrThrow())
        assertEquals(1, ytdlpEngine.jobs.size)
    }

    @Test
    fun `a claims-all rung that returns nothing fails the download`() = runBlocking {
        val (ytdlp, _) = scripted(PreferredEngine.YTDLP) { null }
        val (later, laterEngine) = scripted(PreferredEngine.GHOST) { Result.success(listOf("nope")) }

        val result = runLadder(sampleJob(), listOf(ytdlp, later))

        assertTrue(result.isFailure)
        val cause = result.exceptionOrNull()
        assertTrue(cause is IllegalStateException)
        assertEquals("download failed", cause?.message)
        assertTrue(laterEngine.jobs.isEmpty())
    }

    @Test
    fun `progress for the task is cleared after the ladder finishes or throws`() = runBlocking {
        val job = sampleJob(taskId = "task-9")
        val cleared = mutableListOf<String>()
        val (ytdlp, _) = scripted(PreferredEngine.YTDLP) { Result.success(listOf("a.mp4")) }

        runLadder(job, listOf(ytdlp), cleared = cleared)
        assertEquals(listOf("task-9"), cleared)

        val failure = IllegalStateException("no")
        val (nm3u8, _) = scripted(PreferredEngine.NM3U8) { Result.failure(failure) }
        val failed = runLadder(job, listOf(nm3u8), cleared = cleared)
        assertSame(failure, failed.exceptionOrNull())
        assertEquals(listOf("task-9", "task-9"), cleared)

        val throwing =
            TransferRung(
                engine = PreferredEngine.NM3U8,
                policy = RungPolicy.TERMINAL,
                transfer = TransferEngine { error("boom") },
            )
        try {
            runLadder(job, listOf(throwing), cleared = cleared)
            fail("expected the rung to throw")
        } catch (ex: IllegalStateException) {
            assertEquals("boom", ex.message)
        }
        assertEquals(listOf("task-9", "task-9", "task-9"), cleared)
    }

    @Test
    fun `a later rung success discards the checkpoint kept by a failed rung`() = runBlocking {
        val discarded = mutableListOf<String>()
        val (ghost, _) =
            scripted(PreferredEngine.GHOST) {
                Result.failure(IllegalStateException("connection reset"))
            }
        val withDiscard =
            ghost.copy(discardOnSupersededSuccess = { job -> discarded += job.taskId })
        val (ytdlp, _) = scripted(PreferredEngine.YTDLP) { Result.success(listOf("yt.mp4")) }

        val result = runLadder(sampleJob(taskId = "task-42"), listOf(withDiscard, ytdlp))

        assertEquals(listOf("yt.mp4"), result.getOrThrow())
        assertEquals(listOf("task-42"), discarded)
    }

    @Test
    fun `a terminal failure keeps the checkpoint for Resume`() = runBlocking {
        val discarded = mutableListOf<String>()
        val (ghost, _) =
            scripted(PreferredEngine.GHOST) {
                Result.failure(GhostSsrfBlockedException("Blocked unsafe direct URL (ssrf)"))
            }
        val withDiscard =
            ghost.copy(discardOnSupersededSuccess = { job -> discarded += job.taskId })
        val (ytdlp, ytdlpEngine) =
            scripted(PreferredEngine.YTDLP) { Result.success(listOf("yt.mp4")) }

        val result = runLadder(sampleJob(), listOf(withDiscard, ytdlp))

        assertTrue(result.isFailure)
        assertTrue(ytdlpEngine.jobs.isEmpty())
        assertTrue(discarded.isEmpty())
    }

    @Test
    fun `a failed download keeps the checkpoint for Resume`() = runBlocking {
        val discarded = mutableListOf<String>()
        val (ghost, _) =
            scripted(PreferredEngine.GHOST) {
                Result.failure(IllegalStateException("connection reset"))
            }
        val withDiscard =
            ghost.copy(discardOnSupersededSuccess = { job -> discarded += job.taskId })
        val (ytdlp, _) =
            scripted(PreferredEngine.YTDLP) {
                Result.failure(IllegalStateException("yt-dlp failed"))
            }

        val result = runLadder(sampleJob(), listOf(withDiscard, ytdlp))

        assertTrue(result.isFailure)
        assertTrue(discarded.isEmpty())
    }

    @Test
    fun `default rungs cover every routable engine exactly once`() {
        val routed =
            StreamKind.entries
                .flatMap { kind ->
                    listOf(false, true).map { acceptRanges ->
                        routeForClassification(
                            StreamClassification(
                                kind = kind,
                                finalUrl = "https://cdn.example/a",
                                acceptRanges = acceptRanges,
                            )
                        )
                    }
                }
                .toSet()

        assertTrue(PreferredEngine.REJECT_DRM in routed)
        val routable = routed - PreferredEngine.REJECT_DRM
        val engines = TransferLadder.rungs.map { it.engine }

        assertEquals(routable, engines.toSet())
        assertEquals(engines.distinct(), engines)
        assertFalse(PreferredEngine.REJECT_DRM in engines)
        assertTrue(engines.indexOf(PreferredEngine.NM3U8) < engines.indexOf(PreferredEngine.GHOST))
        assertTrue(engines.indexOf(PreferredEngine.GHOST) < engines.indexOf(PreferredEngine.YTDLP))

        fun policy(engine: PreferredEngine) =
            TransferLadder.rungs.single { it.engine == engine }.policy

        assertEquals(RungPolicy.TERMINAL, policy(PreferredEngine.NM3U8))
        assertEquals(RungPolicy.FALL_THROUGH_ON_FAILURE, policy(PreferredEngine.GHOST))
        assertEquals(RungPolicy.CLAIMS_ALL, policy(PreferredEngine.YTDLP))
    }

    private suspend fun runLadder(
        job: TransferJob,
        rungs: List<TransferRung>,
        logs: MutableList<String> = mutableListOf(),
        cleared: MutableList<String> = mutableListOf(),
    ): Result<List<String>> =
        TransferLadder.transfer(
            job = job,
            rungs = rungs,
            clearProgress = { cleared += it },
            logFallThrough = { logs += it },
        )

    private fun sampleJob(taskId: String = "task-1", failoverReason: String = "") =
        TransferJob(
            videoInfo = VideoInfo(id = "video-1"),
            settings =
                DownloadSettingsSnapshot(
                    preferences = DownloadUtil.DownloadPreferences.EMPTY,
                    engineEnabled = true,
                    preferMp4 = false,
                    mergeOutputMkv = false,
                    customUserAgentEnabled = false,
                ),
            url = "https://cdn.example/video.mp4",
            taskId = taskId,
            playlistUrl = "",
            playlistItem = 0,
            progressCallback = null,
            processIdFactory = { taskId },
            onProcessStarted = { _ -> },
            isActive = { true },
            m4bTagOverrides = null,
            onNote = { _ -> },
            onLocalDurationMs = { _ -> },
            failoverReason = failoverReason,
        )
}

private class ScriptedEngine(private val handle: (TransferJob) -> Result<List<String>>?) :
    TransferEngine {
    val jobs = mutableListOf<TransferJob>()

    override suspend fun transfer(job: TransferJob): Result<List<String>>? {
        jobs += job
        return handle(job)
    }
}

private fun scripted(
    engine: PreferredEngine,
    handle: (TransferJob) -> Result<List<String>>?,
): Pair<TransferRung, ScriptedEngine> {
    val scripted = ScriptedEngine(handle)
    return TransferLadder.rungs.first { it.engine == engine }.copy(transfer = scripted) to scripted
}
