package com.sleeve.app.download.engine

import com.sleeve.app.ghostengine.GhostEngine
import com.sleeve.app.ghostengine.GhostEngine.TaskState
import java.io.File
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test

class GhostCheckpointSweeperTest {

    private val dayMs = 24L * 60L * 60L * 1000L
    private val nowMs = 1_750_000_000_000L

    private fun tryCreateSymlink(link: File, target: File): Boolean =
        runCatching {
            Files.createSymbolicLink(link.toPath(), target.toPath())
            true
        }.getOrDefault(false)

    @Test
    fun `sweepStaleGhostArtifacts keeps fresh artifacts under 7 days intact`() {
        val dir = Files.createTempDirectory("sleeve-ghost-fresh").toFile()
        try {
            val sixDaysAgo = nowMs - 6L * dayMs

            val freshMeta = File(dir, "clip.mp4.sleeve.meta.json").apply {
                writeText("""{"version":1}""")
                setLastModified(sixDaysAgo)
            }
            val freshMetaTmp = File(dir, "clip.mp4.sleeve.meta.json.tmp").apply {
                writeText("""{"version":1}""")
                setLastModified(sixDaysAgo)
            }
            val freshTmp = File(dir, "clip.mp4.tmp").apply {
                writeText("staging")
                setLastModified(sixDaysAgo)
            }
            val freshParts = File(dir, "clip.mp4.parts-a1b2c3d4").apply { mkdirs() }
            val freshPartFile = File(freshParts, "part0.part").apply {
                writeText("chunk")
                setLastModified(sixDaysAgo)
            }
            freshParts.setLastModified(sixDaysAgo)

            val deleted = GhostHttpTransferEngine.sweepStaleGhostArtifacts(dir, nowMs = nowMs)

            assertEquals(0, deleted)
            assertTrue(freshMeta.isFile)
            assertTrue(freshMetaTmp.isFile)
            assertTrue(freshTmp.isFile)
            assertTrue(freshParts.isDirectory)
            assertTrue(freshPartFile.isFile)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `sweepStaleGhostArtifacts deletes stale meta tmp and parts artifacts past 7 days`() {
        val dir = Files.createTempDirectory("sleeve-ghost-stale").toFile()
        try {
            val eightDaysAgo = nowMs - 8L * dayMs
            val exactBoundary = nowMs - GHOST_ORPHAN_MAX_AGE_MS

            val staleMeta = File(dir, "old.mp4.sleeve.meta.json").apply {
                writeText("""{"version":1}""")
                setLastModified(eightDaysAgo)
            }
            val staleMetaTmp = File(dir, "old.mp4.sleeve.meta.json.tmp").apply {
                writeText("""{"version":1}""")
                setLastModified(eightDaysAgo)
            }
            val staleTmp = File(dir, "old.mp4.tmp").apply {
                writeText("staging")
                setLastModified(exactBoundary)
            }
            val stalePartsDir = File(dir, "old.mp4.parts-deadbeef").apply { mkdirs() }
            val nestedSubdir = File(stalePartsDir, "nested").apply { mkdirs() }
            File(stalePartsDir, "0.part").apply {
                writeText("chunk0")
                setLastModified(eightDaysAgo)
            }
            File(nestedSubdir, "1.part").apply {
                writeText("chunk1")
                setLastModified(eightDaysAgo)
            }
            nestedSubdir.setLastModified(eightDaysAgo)
            stalePartsDir.setLastModified(eightDaysAgo)

            val deleted = GhostHttpTransferEngine.sweepStaleGhostArtifacts(dir, nowMs = nowMs)

            assertEquals(4, deleted)
            assertFalse(staleMeta.exists())
            assertFalse(staleMetaTmp.exists())
            assertFalse(staleTmp.exists())
            assertFalse(stalePartsDir.exists())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `sweepStaleGhostArtifacts never deletes old regular media files or unrelated directories`() {
        val dir = Files.createTempDirectory("sleeve-ghost-media").toFile()
        try {
            val thirtyDaysAgo = nowMs - 30L * dayMs

            val mp4 = File(dir, "movie.mp4").apply {
                writeText("video-bytes")
                setLastModified(thirtyDaysAgo)
            }
            val m4a = File(dir, "podcast.m4a").apply {
                writeText("audio-bytes")
                setLastModified(thirtyDaysAgo)
            }
            val mkv = File(dir, "capture.mkv").apply {
                writeText("mkv-bytes")
                setLastModified(thirtyDaysAgo)
            }
            val mp3 = File(dir, "track.mp3").apply {
                writeText("mp3-bytes")
                setLastModified(thirtyDaysAgo)
            }
            val unrelatedDir = File(dir, "Audio").apply {
                mkdirs()
                File(this, "keep.mp3").apply {
                    writeText("keep")
                    setLastModified(thirtyDaysAgo)
                }
                setLastModified(thirtyDaysAgo)
            }
            val unrelatedTmpDir = File(dir, "folder.tmp").apply {
                mkdirs()
                File(this, "keep.txt").apply {
                    writeText("keep")
                    setLastModified(thirtyDaysAgo)
                }
                setLastModified(thirtyDaysAgo)
            }

            val deleted = GhostHttpTransferEngine.sweepStaleGhostArtifacts(dir, nowMs = nowMs)

            assertEquals(0, deleted)
            assertTrue(mp4.isFile)
            assertTrue(m4a.isFile)
            assertTrue(mkv.isFile)
            assertTrue(mp3.isFile)
            assertTrue(unrelatedDir.isDirectory)
            assertTrue(File(unrelatedDir, "keep.mp3").isFile)
            assertTrue(unrelatedTmpDir.isDirectory)
            assertTrue(File(unrelatedTmpDir, "keep.txt").isFile)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `sweepStaleGhostArtifacts preserves old parts dir when nested part file was recently resumed`() {
        val dir = Files.createTempDirectory("sleeve-ghost-resumed").toFile()
        try {
            val eightDaysAgo = nowMs - 8L * dayMs
            val twoDaysAgo = nowMs - 2L * dayMs

            val partsDir = File(dir, "resumed.mp4.parts-11223344").apply { mkdirs() }
            val oldPart = File(partsDir, "0.part").apply {
                writeText("old-chunk")
                setLastModified(eightDaysAgo)
            }
            val recentPart = File(partsDir, "1.part").apply {
                writeText("recent-chunk")
                setLastModified(twoDaysAgo)
            }
            // Explicitly backdate the parent directory after writing nested files.
            partsDir.setLastModified(eightDaysAgo)

            assertTrue(nowMs - partsDir.lastModified() >= GHOST_ORPHAN_MAX_AGE_MS)
            assertTrue(nowMs - recentPart.lastModified() < GHOST_ORPHAN_MAX_AGE_MS)

            val deleted = GhostHttpTransferEngine.sweepStaleGhostArtifacts(dir, nowMs = nowMs)

            assertEquals(0, deleted)
            assertTrue(partsDir.isDirectory)
            assertTrue(oldPart.isFile)
            assertTrue(recentPart.isFile)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `sweepStaleGhostArtifacts safely handles missing directory and negative maxAgeMs`() {
        val missing = File(System.getProperty("java.io.tmpdir"), "sleeve-ghost-missing-${System.nanoTime()}")
        assertEquals(0, GhostHttpTransferEngine.sweepStaleGhostArtifacts(missing, nowMs = nowMs))

        val dir = Files.createTempDirectory("sleeve-ghost-negage").toFile()
        try {
            val staleTmp = File(dir, "x.mp4.tmp").apply {
                writeText("tmp")
                setLastModified(nowMs - 10L * dayMs)
            }
            assertEquals(
                0,
                GhostHttpTransferEngine.sweepStaleGhostArtifacts(dir, nowMs = nowMs, maxAgeMs = -1L),
            )
            assertTrue(staleTmp.isFile)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `sweepStaleGhostArtifacts never follows top-level symlinks escaping download dir`() {
        val dir = Files.createTempDirectory("sleeve-ghost-symlink-dir").toFile()
        val outside = Files.createTempDirectory("sleeve-ghost-outside").toFile()
        val metaLink = File(dir, "escape.mp4.sleeve.meta.json")
        val partsLink = File(dir, "escape.mp4.parts-1234")
        try {
            val tenDaysAgo = nowMs - 10L * dayMs
            val outsideFile = File(outside, "precious.txt").apply {
                writeText("do-not-delete")
                setLastModified(tenDaysAgo)
            }
            val outsideDir = File(outside, "precious_dir").apply { mkdirs() }
            val outsideNested = File(outsideDir, "important.mp4").apply {
                writeText("keep-me")
                setLastModified(tenDaysAgo)
            }
            outsideDir.setLastModified(tenDaysAgo)

            val createdMetaLink = tryCreateSymlink(metaLink, outsideFile)
            val createdPartsLink = tryCreateSymlink(partsLink, outsideDir)
            assumeTrue("Host does not permit creating symbolic links", createdMetaLink && createdPartsLink)

            val deleted = GhostHttpTransferEngine.sweepStaleGhostArtifacts(dir, nowMs = nowMs)

            assertEquals(0, deleted)
            assertTrue(outsideFile.isFile)
            assertEquals("do-not-delete", outsideFile.readText())
            assertTrue(outsideDir.isDirectory)
            assertTrue(outsideNested.isFile)
            assertEquals("keep-me", outsideNested.readText())
        } finally {
            runCatching { Files.deleteIfExists(metaLink.toPath()) }
            runCatching { Files.deleteIfExists(partsLink.toPath()) }
            dir.deleteRecursively()
            outside.deleteRecursively()
        }
    }

    @Test
    fun `sweepStaleGhostArtifacts never deletes external target via symlink planted inside stale parts dir`() {
        val dir = Files.createTempDirectory("sleeve-ghost-nested-symlink").toFile()
        val outside = Files.createTempDirectory("sleeve-ghost-nested-outside").toFile()
        val partsDir = File(dir, "victim.mp4.parts-abcd")
        val plantedDirLink = File(partsDir, "escape_dir")
        val plantedFileLink = File(partsDir, "escape_file.part")
        try {
            val tenDaysAgo = nowMs - 10L * dayMs
            val outsideDir = File(outside, "secret_dir").apply { mkdirs() }
            val outsideSecret = File(outsideDir, "secret.txt").apply {
                writeText("untouched-secret")
                setLastModified(tenDaysAgo)
            }
            outsideDir.setLastModified(tenDaysAgo)
            val outsideSingle = File(outside, "single.txt").apply {
                writeText("untouched-single")
                setLastModified(tenDaysAgo)
            }

            partsDir.mkdirs()
            val normalPart = File(partsDir, "0.part").apply {
                writeText("stale-part")
                setLastModified(tenDaysAgo)
            }
            val createdDirLink = tryCreateSymlink(plantedDirLink, outsideDir)
            val createdFileLink = tryCreateSymlink(plantedFileLink, outsideSingle)
            assumeTrue("Host does not permit creating symbolic links", createdDirLink && createdFileLink)

            partsDir.setLastModified(tenDaysAgo)

            GhostHttpTransferEngine.sweepStaleGhostArtifacts(dir, nowMs = nowMs)

            assertFalse(normalPart.exists())
            assertTrue(outsideDir.isDirectory)
            assertTrue(outsideSecret.isFile)
            assertEquals("untouched-secret", outsideSecret.readText())
            assertTrue(outsideSingle.isFile)
            assertEquals("untouched-single", outsideSingle.readText())
        } finally {
            runCatching { Files.deleteIfExists(plantedDirLink.toPath()) }
            runCatching { Files.deleteIfExists(plantedFileLink.toPath()) }
            dir.deleteRecursively()
            outside.deleteRecursively()
        }
    }

    @Test
    fun `clearGhostArtifactsForFile removes only exact target artifacts and rejects traversal`() {
        val parent = Files.createTempDirectory("sleeve-ghost-clear-parent").toFile()
        val dir = File(parent, "downloads").apply { mkdirs() }
        try {
            val targetMedia = File(dir, "video.mp4").apply { writeText("completed-media") }
            val targetMeta = File(dir, "video.mp4.sleeve.meta.json").apply { writeText("meta") }
            val targetMetaTmp = File(dir, "video.mp4.sleeve.meta.json.tmp").apply { writeText("meta-tmp") }
            val targetTmp = File(dir, "video.mp4.tmp").apply { writeText("staging") }
            val targetParts = File(dir, "video.mp4.parts-a1b2c3d4").apply {
                mkdirs()
                File(this, "0.part").writeText("chunk")
            }

            val siblingMedia = File(dir, "other.mp4").apply { writeText("other-media") }
            val siblingMeta = File(dir, "other.mp4.sleeve.meta.json").apply { writeText("other-meta") }
            val siblingParts = File(dir, "other.mp4.parts-99887766").apply {
                mkdirs()
                File(this, "0.part").writeText("other-chunk")
            }
            val outsideEvilMeta = File(parent, "evil.sleeve.meta.json").apply { writeText("outside") }

            // Path traversal and invalid names must be rejected cleanly.
            assertEquals(0, GhostHttpTransferEngine.clearGhostArtifactsForFile(dir, "../evil"))
            assertEquals(0, GhostHttpTransferEngine.clearGhostArtifactsForFile(dir, "sub/video.mp4"))
            assertEquals(0, GhostHttpTransferEngine.clearGhostArtifactsForFile(dir, "sub\\video.mp4"))
            assertEquals(0, GhostHttpTransferEngine.clearGhostArtifactsForFile(dir, "   "))
            assertTrue(outsideEvilMeta.isFile)

            val deleted = GhostHttpTransferEngine.clearGhostArtifactsForFile(dir, "video.mp4")

            assertEquals(4, deleted)
            assertFalse(targetMeta.exists())
            assertFalse(targetMetaTmp.exists())
            assertFalse(targetTmp.exists())
            assertFalse(targetParts.exists())

            // Completed media and sibling checkpoints must remain intact.
            assertTrue(targetMedia.isFile)
            assertTrue(siblingMedia.isFile)
            assertTrue(siblingMeta.isFile)
            assertTrue(siblingParts.isDirectory)
            assertTrue(File(siblingParts, "0.part").isFile)
            assertTrue(outsideEvilMeta.isFile)
        } finally {
            parent.deleteRecursively()
        }
    }

    @Test
    fun `cancel wipes preserved checkpoint artifacts for a previously errored Ghost task`() {
        val dir = Files.createTempDirectory("sleeve-ghost-cancel").toFile()
        val taskId = "test-ghost-cancel-${System.nanoTime()}"
        try {
            val meta = File(dir, "episode.mp4.sleeve.meta.json").apply { writeText("meta") }
            val parts = File(dir, "episode.mp4.parts-cafe0001").apply {
                mkdirs()
                File(this, "0.part").writeText("chunk")
            }
            val siblingMeta = File(dir, "keep.mp4.sleeve.meta.json").apply { writeText("keep") }

            GhostHttpTransferEngine.recordTaskArtifact(taskId, dir.absolutePath, "episode.mp4")
            assertTrue(GhostHttpTransferEngine.cancel(taskId))

            assertFalse(meta.exists())
            assertFalse(parts.exists())
            assertTrue(siblingMeta.isFile)
            // Second cancel is a clean no-op.
            assertFalse(GhostHttpTransferEngine.cancel(taskId))
        } finally {
            GhostHttpTransferEngine.cancel(taskId)
            dir.deleteRecursively()
        }
    }

    @Test
    fun `discardCheckpoint removes preserved Ghost artifacts after a later lane succeeds`() {
        val dir = Files.createTempDirectory("sleeve-ghost-discard").toFile()
        val taskId = "test-ghost-discard-${System.nanoTime()}"
        try {
            val meta = File(dir, "episode.mp4.sleeve.meta.json").apply { writeText("meta") }
            val parts = File(dir, "episode.mp4.parts-cafe0002").apply {
                mkdirs()
                File(this, "data.part").writeText("chunk")
            }
            val sibling = File(dir, "other.mp4.sleeve.meta.json").apply { writeText("keep") }

            GhostHttpTransferEngine.recordTaskArtifact(taskId, dir.absolutePath, "episode.mp4")
            assertTrue(GhostHttpTransferEngine.discardCheckpoint(taskId))

            assertFalse(meta.exists())
            assertFalse(parts.exists())
            assertTrue(sibling.isFile)
            // Second discard is a clean no-op.
            assertFalse(GhostHttpTransferEngine.discardCheckpoint(taskId))
        } finally {
            GhostHttpTransferEngine.cancel(taskId)
            dir.deleteRecursively()
        }
    }

    @Test
    fun `pause on a task without a live engine reports false`() {
        assertFalse(GhostHttpTransferEngine.pause("no-such-task-${System.nanoTime()}"))
    }

    @Test
    fun `shouldPreserveCheckpointOnOutcome preserves only non-failover ERROR outcomes`() {
        fun progress(state: TaskState, error: String = "", failoverReason: String = "") =
            GhostEngine.EngineProgress(
                taskId = "t1",
                state = state,
                downloadedBytes = 1024L,
                totalBytes = 4096L,
                speedBps = 0L,
                error = error,
                failoverReason = failoverReason,
            )

        // Unexpected network drop / non-failover ERROR -> preserve checkpoint for Resume.
        val networkDrop = progress(TaskState.ERROR, error = "connection reset by peer")
        assertTrue(
            GhostHttpTransferEngine.shouldPreserveCheckpointOnOutcome(
                outcome = networkDrop,
                failoverReason = classifyFailoverReason(networkDrop),
            ),
        )

        // Failover errors (429 / 403 / 503 / throttled / Range ignored) -> do NOT preserve.
        val rateLimited = progress(TaskState.ERROR, error = "HTTP 429 Too Many Requests")
        assertFalse(
            GhostHttpTransferEngine.shouldPreserveCheckpointOnOutcome(
                outcome = rateLimited,
                failoverReason = classifyFailoverReason(rateLimited),
            ),
        )
        val forbidden = progress(TaskState.ERROR, error = "HTTP 403 Forbidden")
        assertFalse(
            GhostHttpTransferEngine.shouldPreserveCheckpointOnOutcome(
                outcome = forbidden,
                failoverReason = classifyFailoverReason(forbidden),
            ),
        )
        val throttled = progress(TaskState.ERROR, error = "sustained throttled transfer")
        assertFalse(
            GhostHttpTransferEngine.shouldPreserveCheckpointOnOutcome(
                outcome = throttled,
                failoverReason = classifyFailoverReason(throttled),
            ),
        )

        // CANCELLED, COMPLETED, non-terminal, and null -> never preserve.
        assertFalse(
            GhostHttpTransferEngine.shouldPreserveCheckpointOnOutcome(
                outcome = progress(TaskState.CANCELLED),
                failoverReason = null,
            ),
        )
        assertFalse(
            GhostHttpTransferEngine.shouldPreserveCheckpointOnOutcome(
                outcome = progress(TaskState.COMPLETED),
                failoverReason = null,
            ),
        )
        assertFalse(
            GhostHttpTransferEngine.shouldPreserveCheckpointOnOutcome(
                outcome = progress(TaskState.RUNNING),
                failoverReason = null,
            ),
        )
        assertFalse(
            GhostHttpTransferEngine.shouldPreserveCheckpointOnOutcome(
                outcome = progress(TaskState.WAITING),
                failoverReason = null,
            ),
        )
        assertFalse(
            GhostHttpTransferEngine.shouldPreserveCheckpointOnOutcome(
                outcome = null,
                failoverReason = null,
            ),
        )
    }

    @Test
    fun `sweepStaleGhostArtifacts preserves media files and unrelated dirs containing parts- while sweeping hex Ghost parts dirs`() {
        val dir = Files.createTempDirectory("sleeve-ghost-parts-regex").toFile()
        try {
            val tenDaysAgo = nowMs - 10L * dayMs

            val seriesMp4 = File(dir, "Series.parts-1-to-3.mp4").apply {
                writeText("completed-series")
                setLastModified(tenDaysAgo)
            }
            val courseMkv = File(dir, "Course.parts-abcd1234.mkv").apply {
                writeText("completed-course")
                setLastModified(tenDaysAgo)
            }
            val regularHexNamedFile = File(dir, "clip.mp4.parts-a1b2c3d4").apply {
                // Regular file (not a directory) should never be treated as a Ghost parts dir.
                writeText("not-a-parts-dir")
                setLastModified(tenDaysAgo)
            }
            val unrelatedPartsDir = File(dir, "Backup.parts-archive").apply {
                mkdirs()
                File(this, "keep.txt").apply {
                    writeText("archive-data")
                    setLastModified(tenDaysAgo)
                }
                setLastModified(tenDaysAgo)
            }
            val ghostPartsDir = File(dir, "clip2.mp4.parts-a1b2c3d4").apply {
                mkdirs()
                File(this, "0.part").apply {
                    writeText("stale-chunk")
                    setLastModified(tenDaysAgo)
                }
                setLastModified(tenDaysAgo)
            }

            val deleted = GhostHttpTransferEngine.sweepStaleGhostArtifacts(dir, nowMs = nowMs)

            assertEquals(1, deleted)
            assertFalse(ghostPartsDir.exists())
            assertTrue(seriesMp4.isFile)
            assertTrue(courseMkv.isFile)
            assertTrue(regularHexNamedFile.isFile)
            assertTrue(unrelatedPartsDir.isDirectory)
            assertTrue(File(unrelatedPartsDir, "keep.txt").isFile)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `clearGhostArtifactsForFile ignores non-dir parts files and non-hex parts dirs`() {
        val dir = Files.createTempDirectory("sleeve-ghost-clear-parts-regex").toFile()
        try {
            val ghostPartsDir = File(dir, "video.mp4.parts-a1b2c3d4").apply {
                mkdirs()
                File(this, "0.part").writeText("chunk")
            }
            val unrelatedFile = File(dir, "video.mp4.parts-something.mp4").apply {
                writeText("completed-media")
            }
            val unrelatedDir = File(dir, "video.mp4.parts-archive").apply {
                mkdirs()
                File(this, "keep.txt").writeText("keep")
            }

            val deleted = GhostHttpTransferEngine.clearGhostArtifactsForFile(dir, "video.mp4")

            assertEquals(1, deleted)
            assertFalse(ghostPartsDir.exists())
            assertTrue(unrelatedFile.isFile)
            assertTrue(unrelatedDir.isDirectory)
            assertTrue(File(unrelatedDir, "keep.txt").isFile)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `cancel for non-running task clears checkpoint artifacts without deleting existing completed file`() {
        val dir = Files.createTempDirectory("sleeve-ghost-cancel-keep-media").toFile()
        val taskId = "test-ghost-cancel-keep-${System.nanoTime()}"
        try {
            val completedMedia = File(dir, "episode.mp4").apply { writeText("completed-bytes") }
            val meta = File(dir, "episode.mp4.sleeve.meta.json").apply { writeText("meta") }
            val tmp = File(dir, "episode.mp4.tmp").apply { writeText("staging") }
            val parts = File(dir, "episode.mp4.parts-a1b2c3d4").apply {
                mkdirs()
                File(this, "0.part").writeText("chunk")
            }

            GhostHttpTransferEngine.recordTaskArtifact(taskId, dir.absolutePath, "episode.mp4")
            assertTrue(GhostHttpTransferEngine.cancel(taskId))

            assertFalse(meta.exists())
            assertFalse(tmp.exists())
            assertFalse(parts.exists())
            assertTrue(completedMedia.isFile)
            assertEquals("completed-bytes", completedMedia.readText())
        } finally {
            GhostHttpTransferEngine.cancel(taskId)
            dir.deleteRecursively()
        }
    }
}
