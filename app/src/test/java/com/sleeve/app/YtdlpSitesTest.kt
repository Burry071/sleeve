package com.sleeve.app

import com.sleeve.app.download.engine.YtdlpSites
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class YtdlpSitesTest {
    private val table = YtdlpSites.parse(sequenceOf("vimeo.com", "player.example.tv", "# note", ""))

    @Test
    fun `every bundled host ends in a real top-level domain`() {
        val tlds =
            File("../scripts/iana_tlds.txt").readLines()
                .filter { it.isNotBlank() && !it.startsWith("#") }
                .map { it.trim().lowercase() }
                .toSet()
        val lines = File("src/main/assets/ytdlp_sites.txt").readLines()
        lines.forEach { host -> assertTrue(host, host.substringAfterLast('.') in tlds) }
        assertFalse("mp3.zing" in lines)
    }

    @Test
    fun `a supported host or its subdomain matches`() {
        assertTrue(YtdlpSites.matches(table, "vimeo.com"))
        assertTrue(YtdlpSites.matches(table, "www.vimeo.com"))
        assertTrue(YtdlpSites.matches(table, "m.player.example.tv"))
        assertFalse(YtdlpSites.matches(table, "example.tv"))
        assertFalse(YtdlpSites.matches(table, "notvimeo.com"))
        assertFalse(YtdlpSites.matches(table, "com"))
        assertEquals(2, table.size)
    }

    @Test
    fun `the bundled table covers real yt-dlp sites and nothing else`() {
        val lines = File("src/main/assets/ytdlp_sites.txt").readLines()
        assertTrue(lines.size > 1000)
        assertTrue("vimeo.com" in lines)
        assertTrue("dailymotion.com" in lines)
        lines.forEach { assertFalse(it, it.contains('/') || it.contains(' ')) }
    }

    @Test
    fun `the browser chip uses the site table and stays off the download path`() {
        val page = File("src/main/java/com/sleeve/app/download/engine/ExtractorPage.kt").readText()
        assertTrue(page.contains("YtdlpSites.isSupported(host)"))
        val users =
            File("src/main/java/").walkTopDown()
                .filter { it.extension == "kt" && it.readText().contains("YtdlpSites.") }
                .map { it.name }
                .toSet()
        assertEquals(setOf("ExtractorPage.kt"), users)
    }
}
