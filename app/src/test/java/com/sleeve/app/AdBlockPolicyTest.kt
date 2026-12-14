package com.sleeve.app

import com.sleeve.app.download.engine.AdFilterLists
import com.sleeve.app.ui.page.browser.isBlockedByAdLists
import com.sleeve.app.ui.page.browser.isPopUnder
import java.io.File
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AdBlockPolicyTest {
    private val bundled by lazy {
        AdFilterLists.loadRules(
            downloaded = emptyList(),
            bundled = { File("src/main/assets/adblock_hosts.bin").inputStream() },
        )!!
    }

    @Test
    fun `rules limited by an option never block the whole host`() {
        val rules =
            AdFilterLists.parse(
                sequenceOf(
                    "||soundcloud.com^\$ping",
                    "||a.com^\$script",
                    "||b.com^\$popup",
                    "||c.com^\$script,third-party",
                    "||d.com^\$important",
                )
            )
        for (host in listOf("soundcloud.com", "a.com", "b.com", "c.com")) {
            assertFalse(host, rules.blocks(host, pageHost = "news.example"))
        }
        assertTrue(rules.blocks("d.com", pageHost = "news.example"))
    }

    @Test
    fun `third-party rules only block requests from another site`() {
        val rules = AdFilterLists.parse(sequenceOf("||cdn.tracker.net^\$third-party"))
        assertTrue(rules.blocks("cdn.tracker.net", pageHost = "news.example"))
        assertFalse(rules.blocks("cdn.tracker.net", pageHost = "www.tracker.net"))
        assertFalse(rules.blocks("cdn.tracker.net", pageHost = "tracker.net"))
    }

    @Test
    fun `site of a host keeps short second-level domains`() {
        assertEquals("example.co.uk", AdFilterLists.siteOf("a.b.example.co.uk"))
        assertEquals("example.com", AdFilterLists.siteOf("a.b.example.com"))
        assertEquals("example.com.pk", AdFilterLists.siteOf("www.example.com.pk"))
    }

    @Test
    fun `the page the user opened is never blocked`() {
        val rules = AdFilterLists.parse(sequenceOf("||ads.example.com^"))
        assertFalse(
            isBlockedByAdLists("https://ads.example.com/", "ads.example.com", "ads.example.com", isMainFrame = true) {
                rules
            }
        )
        assertTrue(
            isBlockedByAdLists("https://ads.example.com/x.js", "ads.example.com", "news.example", isMainFrame = false) {
                rules
            }
        )
    }

    @Test
    fun `no yt-dlp site is blocked as a main frame or by its own page`() {
        val sites =
            File("src/main/assets/ytdlp_sites.txt").readLines().map { it.trim() }.filter {
                it.isNotEmpty() && !it.startsWith("#")
            }
        assertTrue(sites.size > 1000)
        val blocked =
            sites.filter { site ->
                isBlockedByAdLists("https://$site/", site, site, isMainFrame = true) { bundled } ||
                    bundled.blocks(site, pageHost = site)
            }
        assertEquals(emptyList<String>(), blocked)
    }

    @Test
    fun `soundcloud loads`() {
        assertFalse(bundled.blocks("soundcloud.com", pageHost = "soundcloud.com"))
        assertFalse(bundled.blocks("api.soundcloud.com", pageHost = "soundcloud.com"))
        assertFalse(
            isBlockedByAdLists("https://soundcloud.com/", "soundcloud.com", "", isMainFrame = true) { bundled }
        )
    }

    @Test
    fun `a redirect inside a tapped navigation is not a pop-under`() {
        assertFalse(isPopUnder(hasGesture = true, isRedirect = false, userStarted = true))
        assertFalse(isPopUnder(hasGesture = false, isRedirect = true, userStarted = true))
        assertTrue(isPopUnder(hasGesture = false, isRedirect = true, userStarted = false))
        assertTrue(isPopUnder(hasGesture = false, isRedirect = false, userStarted = true))
    }

    @Test
    fun `a failed list update keeps the previous lists`() {
        val dir = Files.createTempDirectory("adblock").toFile()
        try {
            AdFilterLists.SOURCES.forEach { (name, _) -> File(dir, name).writeText("||old.example^\n") }
            val result = runCatching {
                AdFilterLists.replaceLists(dir) { url, target ->
                    if (url.endsWith("easyprivacy.txt")) error("HTTP 503")
                    target.writeText("||new.example^\n")
                }
            }
            assertTrue(result.isFailure)
            AdFilterLists.SOURCES.forEach { (name, _) ->
                assertEquals("||old.example^\n", File(dir, name).readText())
            }
            assertTrue(dir.listFiles()!!.none { it.name.endsWith(".download") })
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `a full list update replaces both lists`() {
        val dir = Files.createTempDirectory("adblock").toFile()
        try {
            AdFilterLists.replaceLists(dir) { _, target -> target.writeText("||new.example^\n") }
            val rules = AdFilterLists.loadRules(AdFilterLists.SOURCES.map { File(dir, it.first) }) { error("unused") }!!
            assertTrue(rules.blocks("new.example"))
        } finally {
            dir.deleteRecursively()
        }
    }
}
