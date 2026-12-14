package com.sleeve.app

import com.sleeve.app.util.EngineGate
import com.sleeve.app.util.ReleaseSource
import com.sleeve.app.util.SelfUpdateResult
import com.sleeve.app.util.YtdlpSelfUpdate
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.security.MessageDigest
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class YtdlpSelfUpdateTest {

    private val zipapp = "#!/usr/bin/env python3\n".toByteArray() + byteArrayOf(0x50, 0x4B, 3, 4) + ByteArray(64) { 7 }

    private fun sha(bytes: ByteArray) =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    private fun release(tag: String) =
        """{"tag_name":"$tag","name":"yt-dlp $tag","assets":[
            {"name":"yt-dlp","browser_download_url":"https://example.org/yt-dlp"},
            {"name":"SHA2-256SUMS","browser_download_url":"https://example.org/sums"}]}"""

    private class FakeSource(
        val body: String,
        val sums: String,
        val payload: ByteArray,
        val onDownload: () -> Unit = {},
    ) : ReleaseSource {
        var downloads = 0

        override fun latest(apiUrl: String) = body

        override fun text(url: String) = sums

        override fun download(url: String, into: File) {
            downloads++
            onDownload()
            into.writeBytes(payload)
        }
    }

    private fun binary(): File {
        val dir = Files.createTempDirectory("ytdlp").toFile()
        return File(File(dir, "yt-dlp"), "yt-dlp").also {
            it.parentFile!!.mkdirs()
            it.writeText("old")
        }
    }

    @Test
    fun `a verified download replaces the binary`() {
        val target = binary()
        val source = FakeSource(release("2026.12.12"), "${sha(zipapp)}  yt-dlp\nabc  yt-dlp.exe\n", zipapp)
        val result = YtdlpSelfUpdate(source, EngineGate()).run("https://api", "2026.12.06", target)
        assertEquals(SelfUpdateResult.Installed("2026.12.12", "yt-dlp 2026.12.12"), result)
        assertTrue(target.readBytes().contentEquals(zipapp))
        assertEquals(listOf("yt-dlp"), target.parentFile!!.list()!!.toList())
    }

    @Test
    fun `same tag downloads nothing`() {
        val target = binary()
        val source = FakeSource(release("2026.12.12"), "", zipapp)
        val result = YtdlpSelfUpdate(source, EngineGate()).run("https://api", "2026.12.12", target)
        assertEquals(SelfUpdateResult.UpToDate, result)
        assertEquals(0, source.downloads)
    }

    @Test
    fun `checksum mismatch keeps the old binary`() {
        val target = binary()
        val source = FakeSource(release("2026.12.12"), "${"0".repeat(64)}  yt-dlp\n", zipapp)
        try {
            YtdlpSelfUpdate(source, EngineGate()).run("https://api", "old", target)
            fail("expected a checksum failure")
        } catch (e: IOException) {
            assertTrue(e.message!!.contains("checksum"))
        }
        assertEquals("old", target.readText())
        assertEquals(listOf("yt-dlp"), target.parentFile!!.list()!!.toList())
    }

    @Test
    fun `a non zipapp is refused even with a matching checksum`() {
        val target = binary()
        val junk = "<html>rate limited</html>".toByteArray()
        val source = FakeSource(release("2026.12.12"), "${sha(junk)}  yt-dlp\n", junk)
        try {
            YtdlpSelfUpdate(source, EngineGate()).run("https://api", "old", target)
            fail("expected a zipapp failure")
        } catch (e: IOException) {
            assertTrue(e.message!!.contains("zipapp"))
        }
        assertEquals("old", target.readText())
    }

    @Test
    fun `running engine work makes the swap busy and leaves no staged file`() {
        val target = binary()
        val gate = EngineGate()
        val source = FakeSource(release("2026.12.12"), "${sha(zipapp)}  yt-dlp\n", zipapp)
        val inside = CountDownLatch(1)
        val release = CountDownLatch(1)
        val worker = thread { gate.use { inside.countDown(); release.await(5, TimeUnit.SECONDS) } }
        inside.await(5, TimeUnit.SECONDS)
        val result = YtdlpSelfUpdate(source, gate).run("https://api", "old", target)
        release.countDown()
        worker.join()
        assertEquals(SelfUpdateResult.Busy, result)
        assertEquals("old", target.readText())
        assertEquals(listOf("yt-dlp"), target.parentFile!!.list()!!.toList())
    }

    // Windows-style rename: refuses to replace an existing file.
    private val renameWithoutReplace: (File, File) -> Boolean = { from, to ->
        !to.exists() && from.renameTo(to)
    }

    private fun staged(target: File) = File(target.parentFile, "yt-dlp.download").also { it.writeBytes(zipapp) }

    @Test
    fun `a refused plain rename falls back to moving the old binary aside`() {
        val target = binary()
        val staged = staged(target)
        YtdlpSelfUpdate.replaceBinary(staged, target, renameWithoutReplace)
        assertTrue(target.readBytes().contentEquals(zipapp))
        assertEquals(listOf("yt-dlp"), target.parentFile!!.list()!!.toList())
    }

    @Test
    fun `a failed move puts the old binary back and reports it`() {
        val target = binary()
        val staged = staged(target)
        val neverInstall: (File, File) -> Boolean = { from, to ->
            if (from.name.endsWith(".download")) false else from.renameTo(to)
        }
        try {
            YtdlpSelfUpdate.replaceBinary(staged, target, neverInstall)
            fail("expected the move to fail")
        } catch (expected: IOException) {
            assertEquals("could not move yt-dlp into place", expected.message)
        }
        assertEquals("old", target.readText())
        assertEquals(listOf("yt-dlp", "yt-dlp.download"), target.parentFile!!.list()!!.sorted())
    }

    @Test
    fun `engine work is not blocked while the update downloads`() {
        val target = binary()
        val gate = EngineGate()
        val downloading = CountDownLatch(1)
        val source =
            FakeSource(release("2026.12.12"), "${sha(zipapp)}  yt-dlp\n", zipapp) {
                downloading.countDown()
                Thread.sleep(1_500)
            }
        val updater = thread { YtdlpSelfUpdate(source, gate).run("https://api", "old", target) }
        assertTrue(downloading.await(5, TimeUnit.SECONDS))
        val started = System.nanoTime()
        gate.use { }
        val waitedMs = (System.nanoTime() - started) / 1_000_000
        updater.join()
        assertTrue("engine call waited ${waitedMs} ms behind the download", waitedMs < 200)
        assertTrue(target.readBytes().contentEquals(zipapp))
    }

    @Test
    fun `checksum lines are matched by exact asset name`() {
        val hex = "a".repeat(64)
        val sums = "${"b".repeat(64)}  yt-dlp.exe\n${"c".repeat(64)}  yt-dlp_linux\n$hex *yt-dlp\n"
        assertEquals(hex, YtdlpSelfUpdate.expectedSha256(sums))
        assertNull(YtdlpSelfUpdate.expectedSha256("short  yt-dlp"))
    }

    @Test
    fun `release parsing needs both assets over https`() {
        assertEquals("2026.12.12", YtdlpSelfUpdate.parseRelease(release("2026.12.12"))!!.tag)
        assertNull(YtdlpSelfUpdate.parseRelease("""{"tag_name":"x","assets":[{"name":"yt-dlp","browser_download_url":"https://e/x"}]}"""))
        assertNull(
            YtdlpSelfUpdate.parseRelease(
                """{"tag_name":"x","assets":[{"name":"yt-dlp","browser_download_url":"http://e/x"},{"name":"SHA2-256SUMS","browser_download_url":"https://e/s"}]}"""
            )
        )
        assertFalse(YtdlpSelfUpdate.parseRelease("not json") != null)
    }
}
