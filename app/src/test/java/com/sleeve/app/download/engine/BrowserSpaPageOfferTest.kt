package com.sleeve.app.download.engine

import java.io.File
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * YouTube mobile moves between videos with history.pushState. The browser
 * screen learns about that only through doUpdateVisitedHistory, and both it
 * and onPageStarted classify the reported URL with [classifyBrowserPageChange].
 */
class BrowserSpaPageOfferTest {

    private val videoId = "dQw4w9WgXcQ"
    private lateinit var previousResolver: HostAddressResolver

    @Before
    fun setUp() {
        previousResolver = SsrfDns.resolver
        SsrfDns.resolver = SsrfTestFixtures.publicOnlyResolver
    }

    @After
    fun tearDown() {
        SsrfDns.resolver = previousResolver
    }

    @Test
    fun `pushState from youtube home to a watch page is a new page`() {
        assertEquals(
            BrowserPageChange.NEW_PAGE,
            classifyBrowserPageChange(
                "https://m.youtube.com/",
                "https://m.youtube.com/watch?v=$videoId&list=RD$videoId",
            ),
        )
    }

    @Test
    fun `same url reported again keeps the offers`() {
        val watch = "https://m.youtube.com/watch?v=$videoId"
        assertEquals(BrowserPageChange.SAME_PAGE, classifyBrowserPageChange(watch, watch))
    }

    @Test
    fun `an anchor on the same page keeps the offers`() {
        val watch = "https://m.youtube.com/watch?v=$videoId"
        assertEquals(BrowserPageChange.SAME_PAGE, classifyBrowserPageChange(watch, "$watch#comments"))
        assertEquals(
            BrowserPageChange.SAME_PAGE,
            classifyBrowserPageChange("https://movies.example/film/1", "https://movies.example/film/1#cast"),
        )
    }

    @Test
    fun `youtube rewriting pp t si or feature on the same video keeps the offers`() {
        val watch = "https://m.youtube.com/watch?v=$videoId"
        for (rewrite in listOf("&pp=ygUFaGVsbG8%3D", "&t=42s", "&si=abc", "&feature=share", "&list=RD$videoId&index=2")) {
            assertEquals(rewrite, BrowserPageChange.SAME_PAGE, classifyBrowserPageChange(watch, watch + rewrite))
        }
        assertEquals(
            BrowserPageChange.SAME_PAGE,
            classifyBrowserPageChange("https://youtu.be/$videoId?si=abc", watch),
        )
    }

    @Test
    fun `another youtube video is a new page`() {
        val other = "9bZkp7q19f0"
        assertEquals(
            BrowserPageChange.NEW_PAGE,
            classifyBrowserPageChange(
                "https://m.youtube.com/watch?v=$videoId&pp=abc",
                "https://m.youtube.com/watch?v=$other&pp=abc",
            ),
        )
        assertEquals(
            BrowserPageChange.NEW_PAGE,
            classifyBrowserPageChange("https://m.youtube.com/shorts/$videoId", "https://m.youtube.com/shorts/$other"),
        )
        assertEquals(
            BrowserPageChange.NEW_PAGE,
            classifyBrowserPageChange("https://m.youtube.com/watch?v=$videoId", "https://m.youtube.com/"),
        )
    }

    @Test
    fun `other sites change page when a real query param changes`() {
        assertEquals(
            BrowserPageChange.NEW_PAGE,
            classifyBrowserPageChange("https://movies.example/list?page=1", "https://movies.example/list?page=2"),
        )
        assertEquals(
            BrowserPageChange.NEW_PAGE,
            classifyBrowserPageChange("https://movies.example/film/1", "https://movies.example/film/2"),
        )
        assertEquals(
            BrowserPageChange.SAME_PAGE,
            classifyBrowserPageChange(
                "https://movies.example/film/1?id=7",
                "https://movies.example/film/1?id=7&utm_source=x",
            ),
        )
    }

    @Test
    fun `youtube only params still name the page on other sites`() {
        assertEquals(
            BrowserPageChange.NEW_PAGE,
            classifyBrowserPageChange(
                "https://forum.example/viewtopic.php?t=1",
                "https://forum.example/viewtopic.php?t=2",
            ),
        )
        assertEquals(
            BrowserPageChange.NEW_PAGE,
            classifyBrowserPageChange("https://movies.example/play?si=1", "https://movies.example/play?si=2"),
        )
    }

    @Test
    fun `leaving the address bar shows the page url again, not stale typing`() {
        val page = sourceFile("src/main/java/com/sleeve/app/ui/page/browser/SniffBrowserPage.kt")
        val blur = page.substringAfter("shouldCollapseUrlBarOnBlur(").substringBefore("decorationBox")
        assertTrue(blur, "urlFieldFocused = false" in blur && "addressText = currentPageUrl" in blur)
    }

    @Test
    fun `the page itself with a rewritten url is not an embedded player`() {
        val capture =
            extractorPageCapture(
                url = "https://m.youtube.com/watch?v=$videoId&pp=abc",
                pageUrl = "https://m.youtube.com/watch?v=$videoId",
            )
        assertEquals(false, capture?.embedded)
        assertEquals("This page", capture?.label)
    }

    @Test
    fun `pushState navigation probes for players and never overwrites a typed address`() {
        val page = sourceFile("src/main/java/com/sleeve/app/ui/page/browser/SniffBrowserPage.kt")
        val history = page.substringAfter("override fun doUpdateVisitedHistory(").substringBefore("override fun ")
        assertTrue(history, "BrowserPageChange.NEW_PAGE" in history && "schedulePlayerProbe(view)" in history)
        val finished = page.substringAfter("override fun onPageFinished(").substringBefore("override fun ")
        assertTrue("schedulePlayerProbe(view)" in finished)
        val writes = Regex("""addressText = url""").findAll(page).toList()
        assertEquals(1, writes.size)
        val guard = page.substring(maxOf(0, writes.single().range.first - 60), writes.single().range.first)
        assertTrue(guard, "if (!urlFieldFocused)" in guard)
    }

    private fun sourceFile(relativePath: String): String =
        listOf(File(relativePath), File("app/$relativePath")).first { it.isFile }.readText()

    @Test
    fun `blank teardown and blocked schemes are ignored`() {
        val watch = "https://m.youtube.com/watch?v=$videoId"
        assertEquals(BrowserPageChange.IGNORED, classifyBrowserPageChange(watch, "about:blank"))
        assertEquals(BrowserPageChange.IGNORED, classifyBrowserPageChange(watch, null))
        assertEquals(BrowserPageChange.IGNORED, classifyBrowserPageChange(watch, "javascript:void(0)"))
    }

    @Test
    fun `mobile and music youtube watch urls with a mix list are page offers`() {
        val offered =
            listOf(
                "https://m.youtube.com/watch?v=$videoId",
                "https://m.youtube.com/watch?v=$videoId&list=RD$videoId&start_radio=1",
                "https://m.youtube.com/watch?v=$videoId&list=RD$videoId&index=3",
                "https://music.youtube.com/watch?v=$videoId&list=RDAMVM$videoId",
                "https://www.youtube.com/watch?v=$videoId&list=RD$videoId",
                "https://m.youtube.com/shorts/$videoId",
                "https://youtu.be/$videoId?si=abc",
            )
        for (url in offered) {
            assertTrue(url, isExtractorPageUrl(url))
            assertEquals(url, StreamMediaKind.PAGE, extractorPageCapture(url)?.mediaKind)
        }
    }

    @Test
    fun `youtube mobile home and search are not page offers`() {
        for (url in listOf("https://m.youtube.com/", "https://m.youtube.com/results?search_query=90s")) {
            assertFalse(url, isExtractorPageUrl(url))
        }
    }
}
