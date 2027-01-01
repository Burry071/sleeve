package com.sleeve.app.download.engine

import com.sleeve.app.ghostengine.GhostEngine
import com.sleeve.app.util.ProcessCompat
import java.io.File
import java.util.concurrent.atomic.AtomicLong
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class Nm3u8ProgressAndCancelTest {

    /** A real JVM child process: short-lived, cross-platform, no test fixtures. */
    private fun spawnJdkChild(): Process {
        val javaBin =
            listOf(System.getProperty("java.home"), "bin", "java").joinToString(File.separator)
        return ProcessBuilder(javaBin, "-version").start()
    }

    @Test
    fun `parseNm3u8LineProgress reads a real NRE status line with percent bytes and speed`() {
        val progress =
            Nm3u8TransferEngine.parseNm3u8LineProgress(
                taskId = "task-1",
                line = " 40.2% 249.9MB/621.2MB 1.31MB/s 00:04:39",
                percent = 40.2f,
            )

        assertEquals("task-1", progress.taskId)
        assertEquals(GhostEngine.TaskState.RUNNING, progress.state)
        assertEquals(Nm3u8TransferEngine.ENGINE_NAME, progress.engineName)
        assertEquals(249_900_000L, progress.downloadedBytes)
        assertEquals(621_200_000L, progress.totalBytes)
        assertEquals(1_310_000L, progress.speedBps)
    }

    @Test
    fun `parseNm3u8LineProgress still reads the legacy bracketed percent shape`() {
        val progress =
            Nm3u8TransferEngine.parseNm3u8LineProgress(
                taskId = "task-2",
                line = "[40.2%] 249.9MB/621.2MB 1.31MB/s",
                percent = 40.2f,
            )

        assertEquals(249_900_000L, progress.downloadedBytes)
        assertEquals(621_200_000L, progress.totalBytes)
        assertEquals(1_310_000L, progress.speedBps)
    }

    @Test
    fun `parseNm3u8LineProgress handles MiB units and a missing speed reading`() {
        val progress =
            Nm3u8TransferEngine.parseNm3u8LineProgress(
                taskId = "task-3",
                line = "66.5% 120.5MiB/240.0MiB",
                percent = 66.5f,
            )

        assertEquals((120.5 * 1024 * 1024).toLong(), progress.downloadedBytes)
        assertEquals((240.0 * 1024 * 1024).toLong(), progress.totalBytes)
        assertEquals(0L, progress.speedBps)
    }

    @Test
    fun `parseNm3u8LineProgress keeps unknown totals at minus one and zeroes bytes`() {
        val progress =
            Nm3u8TransferEngine.parseNm3u8LineProgress(
                taskId = "task-4",
                line = "12.0% fetching manifest",
                percent = 12.0f,
            )

        assertEquals(0L, progress.downloadedBytes)
        assertEquals(-1L, progress.totalBytes)
        assertEquals(0L, progress.speedBps)
    }

    @Test
    fun `percent regex matches plain bracketed and integer percents`() {
        assertEquals(
            "40.2",
            Nm3u8TransferEngine.NM3U8_PERCENT_REGEX.find(" 40.2% 249.9MB/621.2MB")?.groupValues?.get(1),
        )
        assertEquals(
            "66.5",
            Nm3u8TransferEngine.NM3U8_PERCENT_REGEX.find("[66.5%]")?.groupValues?.get(1),
        )
        assertEquals(
            "100",
            Nm3u8TransferEngine.NM3U8_PERCENT_REGEX.find("100%")?.groupValues?.get(1),
        )
        assertNull(Nm3u8TransferEngine.NM3U8_PERCENT_REGEX.find("no percent marker here"))
        assertNull(Nm3u8TransferEngine.NM3U8_PERCENT_REGEX.find("HTTP 200 delivered"))
    }

    @Test
    fun `stall watchdog constants match the brief`() {
        assertEquals(25_000L, Nm3u8TransferEngine.STALL_WATCHDOG_MS)
        assertEquals(3_000L, Nm3u8TransferEngine.STALL_DESTROY_GRACE_MS)
        assertEquals(3_000L, Nm3u8TransferEngine.CANCEL_DESTROY_GRACE_MS)
    }

    @Test
    fun `cancelProcess terminates a live process and escalates destroy`() {
        val process = spawnJdkChild()
        try {
            assertTrue(ProcessCompat.isAlive(process))
            assertTrue(Nm3u8TransferEngine.cancelProcess("task-cancel", process))
            process.waitFor(5, java.util.concurrent.TimeUnit.SECONDS)
            assertFalse(ProcessCompat.isAlive(process))
        } finally {
            process.destroyForcibly()
        }
    }

    @Test
    fun `cancelProcess reports nothing to terminate for an unknown task`() {
        assertFalse(Nm3u8TransferEngine.cancelProcess("no-such-task", null))
    }

    @Test
    fun `stall watchdog kills a silent process and reports the stall`() {
        val process = spawnJdkChild()
        val stalled = java.util.concurrent.atomic.AtomicBoolean(false)
        try {
            val watchdog =
                Nm3u8TransferEngine.startStallWatchdog(
                    process = process,
                    // Long in the past so the first poll sees a huge idle time.
                    lastActivityMs = AtomicLong(0L),
                    stallThresholdMs = 10L,
                    stallGraceMs = 250L,
                    onStall = { stalled.set(true) },
                )
            watchdog.start()
            watchdog.join(5_000L)

            assertTrue(stalled.get())
            process.waitFor(5, java.util.concurrent.TimeUnit.SECONDS)
            assertFalse(ProcessCompat.isAlive(process))
        } finally {
            process.destroyForcibly()
        }
    }

    @Test
    fun `stall watchdog leaves an active process alone until it exits`() {
        val process = spawnJdkChild()
        val stalled = java.util.concurrent.atomic.AtomicBoolean(false)
        try {
            val watchdog =
                Nm3u8TransferEngine.startStallWatchdog(
                    process = process,
                    lastActivityMs = AtomicLong(System.currentTimeMillis()),
                    // Far beyond the child's lifetime: it must exit on its own.
                    stallThresholdMs = 60_000L,
                    stallGraceMs = 250L,
                    onStall = { stalled.set(true) },
                )
            watchdog.start()
            watchdog.join(30_000L)

            assertFalse(stalled.get())
            assertFalse(watchdog.isAlive)
            // The child exits by itself; the watchdog never had to kill it.
            process.waitFor(10, java.util.concurrent.TimeUnit.SECONDS)
        } finally {
            process.destroyForcibly()
        }
    }
}
