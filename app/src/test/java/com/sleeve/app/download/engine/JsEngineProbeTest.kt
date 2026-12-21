package com.sleeve.app.download.engine

import java.io.File
import java.io.IOException
import java.nio.file.Files
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class JsEngineProbeTest {
    private lateinit var dir: File

    @Before
    fun setUp() {
        dir = Files.createTempDirectory("qjs-probe").toFile()
    }

    @After
    fun tearDown() {
        dir.deleteRecursively()
    }

    private fun binary(executable: Boolean = true): File =
        File(dir, JsEngineProbe.BINARY_NAME).apply {
            writeText("#!/bin/sh\n")
            setExecutable(executable)
        }

    private val banner = "QuickJS version 2024-01-13\nusage: qjs [options] [file [args]]\n"

    @Test
    fun `quickjs and quickjs-ng banners are recognised`() {
        assertTrue(JsEngineProbe.parseVersion("QuickJS version 2024-01-13\nusage: qjs"))
        assertTrue(JsEngineProbe.parseVersion("QuickJS-ng version 0.8.0\nusage: qjs"))
        assertTrue(JsEngineProbe.parseVersion("warning: x\nQuickJS version 2025-04-26\n"))
    }

    @Test
    fun `output that merely mentions quickjs is not a banner`() {
        assertFalse(JsEngineProbe.parseVersion(""))
        assertFalse(JsEngineProbe.parseVersion("usage: qjs [options]"))
        assertFalse(JsEngineProbe.parseVersion("this is not QuickJS version 2024"))
        assertFalse(JsEngineProbe.parseVersion("QuickJS version"))
        assertFalse(JsEngineProbe.parseVersion("QuickJS-foo version 1.0"))
        assertFalse(JsEngineProbe.parseVersion("Error: cannot execute binary file: Exec format error"))
    }

    @Test
    fun `a missing binary is not bundled, which blames nothing`() {
        val status = JsEngineProbe.classify(File(dir, "libqjs.so")) { error("must not run") }
        assertEquals(JsRuntimeStatus.NotBundled, status)
        assertNull(JsEngineProbe.brokenReason(status))
        assertEquals(JsRuntimeStatus.NotBundled, JsEngineProbe.classify(null) { error("no") })
    }

    @Test
    fun `a directory where the binary should be is not bundled`() {
        File(dir, JsEngineProbe.BINARY_NAME).mkdirs()
        val status = JsEngineProbe.classify(File(dir, JsEngineProbe.BINARY_NAME)) { error("no") }
        assertEquals(JsRuntimeStatus.NotBundled, status)
    }

    @Test
    fun `a file without the execute bit is not executable and is never run`() {
        val file = binary(executable = false)
        if (file.canExecute()) return // a file system that ignores the bit proves nothing here
        val status = JsEngineProbe.classify(file) { error("must not run") }
        assertEquals(JsRuntimeStatus.NotExecutable, status)
        assertNotNull(JsEngineProbe.brokenReason(status))
    }

    @Test
    fun `a spawn failure on a noexec mount is not executable`() {
        val status = JsEngineProbe.classify(binary()) { throw IOException("error=13, Permission denied") }
        assertEquals(JsRuntimeStatus.NotExecutable, status)
        assertTrue(JsEngineProbe.brokenReason(status)!!.contains("noexec"))
    }

    @Test
    fun `a run that never exits is a timeout even when it printed a banner`() {
        val status = JsEngineProbe.classify(binary()) { QjsRun(banner, exitCode = null) }
        assertEquals(JsRuntimeStatus.TimedOut, status)
        assertTrue(JsEngineProbe.brokenReason(status)!!.contains("did not answer"))
    }

    @Test
    fun `a non-zero exit fails even when the output looks right`() {
        val status = JsEngineProbe.classify(binary()) { QjsRun(banner, exitCode = 127) }
        assertEquals(JsRuntimeStatus.Failed(127), status)
        assertTrue(JsEngineProbe.brokenReason(status)!!.contains("code 127"))
    }

    @Test
    fun `a clean exit with a foreign banner is malformed`() {
        val status = JsEngineProbe.classify(binary()) { QjsRun("Python 3.13.0\n", exitCode = 0) }
        assertEquals(JsRuntimeStatus.Malformed, status)
        assertNotNull(JsEngineProbe.brokenReason(status))
    }

    @Test
    fun `a clean exit with a quickjs banner is ready and reports nothing`() {
        for (output in listOf(banner, "QuickJS-ng version 0.8.0\nusage: qjs\n")) {
            val status = JsEngineProbe.classify(binary()) { QjsRun(output, exitCode = 0) }
            assertEquals(JsRuntimeStatus.Ready, status)
            assertNull(JsEngineProbe.brokenReason(status))
        }
    }

    @Test
    fun `the process is probed once and the answer is reused`() {
        var runs = 0
        val probe =
            JsEngineProbe(binaryOf = { binary() }, run = { runs++; QjsRun(banner, exitCode = 0) })
        val first = probe.status()
        repeat(5) { assertSame(first, probe.status()) }
        assertEquals(1, runs)
    }

    @Test
    fun `a failed probe is cached too, so a broken runtime is not retried on every read`() {
        var runs = 0
        val probe =
            JsEngineProbe(binaryOf = { binary() }, run = { runs++; QjsRun("", exitCode = 1) })
        repeat(3) { assertEquals(JsRuntimeStatus.Failed(1), probe.status()) }
        assertEquals(1, runs)
    }

    @Test
    fun `concurrent callers share one run`() {
        var runs = 0
        val probe =
            JsEngineProbe(
                binaryOf = { binary() },
                run = {
                    Thread.sleep(50)
                    synchronized(this) { runs++ }
                    QjsRun(banner, exitCode = 0)
                },
            )
        val threads = List(8) { Thread { probe.status() } }
        threads.forEach { it.start() }
        threads.forEach { it.join() }
        assertEquals(1, runs)
    }

    @Test
    fun `a missing binary yields no broken reason through the probe`() {
        val probe = JsEngineProbe(binaryOf = { null }, run = { error("must not run") })
        assertNull(probe.brokenReason())
    }

    @Test
    fun `the probe is read only for a youtube url and only after every client failed`() {
        val source =
            com.sleeve.app.sourceOf("download/engine/YtDlpExtractor.kt")
                .substringAfter("fun fetchVideoInfoFromUrl(")
        val ladder = source.indexOf("clientLadder.forEach")
        val guard = source.indexOf("if (isYouTubeUrl(url))")
        val probe = source.indexOf("JsEngineProbe.forApp(App.context).brokenReason()")
        assertTrue(ladder in 0 until guard)
        assertTrue(guard in 0 until probe)
    }
}
