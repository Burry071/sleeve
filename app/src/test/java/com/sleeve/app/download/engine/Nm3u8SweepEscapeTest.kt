package com.sleeve.app.download.engine

import java.io.File
import java.nio.file.Files
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test

/**
 * A timed live recording (30m, 1h, 2h) leaves a scratch directory behind when it is stopped.
 * The sweep that removes stale ones must never follow a link out of the cache directory.
 */
class Nm3u8SweepEscapeTest {
    private val dayMs = 24L * 60L * 60L * 1000L
    private val nowMs = 1_750_000_000_000L
    private lateinit var cache: File
    private lateinit var outside: File

    @Before
    fun setUp() {
        cache = Files.createTempDirectory("nm3re-cache").toFile()
        outside = Files.createTempDirectory("nm3re-outside").toFile()
    }

    @After
    fun tearDown() {
        cache.deleteRecursively()
        outside.deleteRecursively()
    }

    private fun link(name: String, target: File): File? =
        runCatching {
                val link = File(cache, name)
                Files.createSymbolicLink(link.toPath(), target.toPath())
                link
            }
            .getOrNull()

    @Test
    fun `a stale scratch link pointing outside the cache is skipped and its target kept`() {
        val precious = File(outside, "keep.ts").apply { writeText("not ours") }
        outside.setLastModified(nowMs - 3 * dayMs)
        val link = link("nm3re_escape", outside)
        assumeTrue("symbolic links are not available here", link != null)

        val deleted = Nm3u8TransferEngine.sweepStaleWorkDirs(cache, nowMs = nowMs)

        assertEquals(0, deleted)
        assertTrue(precious.exists())
        assertTrue(outside.exists())
    }

    @Test
    fun `a real stale scratch directory beside the link is still removed`() {
        val stale =
            File(cache, "nm3re_stale").apply {
                mkdirs()
                File(this, "seg.ts").writeText("partial")
                setLastModified(nowMs - 3 * dayMs)
            }
        outside.setLastModified(nowMs - 3 * dayMs)
        assumeTrue("symbolic links are not available here", link("nm3re_escape", outside) != null)

        val deleted = Nm3u8TransferEngine.sweepStaleWorkDirs(cache, nowMs = nowMs)

        assertEquals(1, deleted)
        assertTrue(!stale.exists())
        assertTrue(outside.exists())
    }

    @Test
    fun `the three recording presets stay distinct, positive and bounded`() {
        val limits = listOf(1800, 3600, 7200)
        val flags = limits.map { Nm3u8TransferEngine.buildLiveDvrArgs(it) }
        assertEquals(3, flags.map { it[1] }.distinct().size)
        assertTrue(flags.all { it.size == 3 && it[0] == "--live-record-limit" })
        assertEquals(listOf("00:30:00", "01:00:00", "02:00:00"), flags.map { it[1] })
    }
}
