package com.sleeve.app

import com.sleeve.app.download.engine.AdFilterLists
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AdFilterListsTest {
    private val rules =
        AdFilterLists.parse(
            sequenceOf(
                "[Adblock Plus 2.0]",
                "! comment",
                "||ads.example.com^",
                "||tracker.net^\$third-party",
                "||cdn.tracker.net^",
                "@@||ok.tracker.net^",
                "||sitebound.com^\$domain=foo.com",
                "example.org##.banner",
                "/banner/*",
                "||bad.com/path^",
            )
        )

    @Test
    fun `host rules block the host and its subdomains`() {
        assertTrue(rules.blocks("ads.example.com"))
        assertTrue(rules.blocks("x.ads.example.com"))
        assertTrue(rules.blocks("tracker.net"))
        assertTrue(rules.blocks("cdn.tracker.net"))
        assertFalse(rules.blocks("example.com"))
    }

    @Test
    fun `exceptions win over blocks`() {
        assertFalse(rules.blocks("ok.tracker.net"))
        assertFalse(rules.blocks("a.ok.tracker.net"))
    }

    @Test
    fun `site-limited, cosmetic and path rules are not widened to whole hosts`() {
        assertFalse(rules.blocks("sitebound.com"))
        assertFalse(rules.blocks("bad.com"))
        assertFalse(rules.blocks("example.org"))
        assertEquals(3, rules.size)
    }

    @Test
    fun `the lists stay off the download path`() {
        val users =
            File("src/main/java").walkTopDown()
                .filter { it.extension == "kt" && it.readText().contains("AdFilterLists") }
                .map { it.name }
                .toSet()
        assertEquals(setOf("AdFilterLists.kt", "SniffBrowserPage.kt", "NetworkPreferences.kt"), users)
    }

    @Test
    fun `lists are only fetched over https from easylist`() {
        AdFilterLists.SOURCES.forEach { (_, url) -> assertTrue(url.startsWith("https://easylist.to/")) }
    }

    @Test
    fun `the per-site switch is saved and pop-unders are blocked`() {
        val page = File("src/main/java/com/sleeve/app/ui/page/browser/SniffBrowserPage.kt").readText()
        assertTrue(page.contains("AdBlockSites.setOff("))
        assertTrue(page.contains("AdBlockSites.isOff(host)"))
        assertTrue(page.contains("isPopUnder("))
        assertTrue(page.contains("setSupportMultipleWindows(false)"))
        assertTrue(page.contains("blockedCounter.incrementAndGet()"))
    }

    @Test
    fun `the bundled lists are used before any manual update`() {
        val rules =
            AdFilterLists.loadRules(
                downloaded = listOf(File("build/no-such-list.txt")),
                bundled = { File("src/main/assets/adblock_hosts.bin").inputStream() },
            )!!
        assertTrue(rules.size > 90_000)
        assertTrue(rules.blocks("g.doubleclick.net"))
        assertTrue(rules.blocks("stats.g.doubleclick.net"))
        assertFalse(rules.blocks("example.com"))
    }

    @Test
    fun `lists fetched with update lists replace the bundled copy`() {
        val fresh = File.createTempFile("easylist", ".txt").apply { writeText("||only.example^\n") }
        try {
            val rules =
                AdFilterLists.loadRules(
                    downloaded = listOf(fresh),
                    bundled = { error("bundled copy must not be read") },
                )!!
            assertTrue(rules.blocks("only.example"))
            assertEquals(1, rules.size)
        } finally {
            fresh.delete()
        }
    }

    @Test
    fun `bundled list keeps its name in the apk`() {
        // aapt unpacks and renames assets ending in .gz, so a .gz name would
        // not exist at runtime and the browser would silently block nothing.
        val src = File("src/main/java/com/sleeve/app/download/engine/AdFilterLists.kt").readText()
        val name = Regex("BUNDLED_ASSET = \"([^\"]+)\"").find(src)!!.groupValues[1]
        org.junit.Assert.assertFalse(name.endsWith(".gz"))
        org.junit.Assert.assertTrue(File("src/main/assets/" + name).isFile)
    }
}
