package com.sleeve.app.download.engine

import java.io.File
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/** The shipped yt-dlp URL table, run against real addresses. */
class YtdlpUrlPatternsTest {
    private val file =
        listOf("src/main/assets/ytdlp_patterns.txt", "app/src/main/assets/ytdlp_patterns.txt")
            .map(::File)
            .first { it.isFile }
    private val table = YtdlpUrlPatterns.parse(file.readLines().asSequence())
    private lateinit var previousResolver: HostAddressResolver

    @Before
    fun setUp() {
        previousResolver = SsrfDns.resolver
        SsrfDns.resolver = SsrfTestFixtures.publicOnlyResolver
        installUrlPatternTable()
    }

    @After
    fun tearDown() {
        SsrfDns.resolver = previousResolver
    }

    private fun matches(url: String) = YtdlpUrlPatterns.matches(table, url)

    @Test
    fun `every line of the table compiles`() {
        assertEquals(file.readLines().size, table.size)
    }

    @Test
    fun `video, post and track pages match across sites`() {
        listOf(
                "https://vimeo.com/76979871",
                "https://player.vimeo.com/video/76979871",
                "https://www.instagram.com/p/CxAbCdEf12/",
                "https://www.instagram.com/reel/CxAbCdEf12/",
                "https://www.dailymotion.com/video/x8abcde",
                "https://www.tiktok.com/@scout2015/video/6718335390845095173",
                "https://twitter.com/user/status/1234567890",
                "https://soundcloud.com/artist/track-name",
                "https://www.twitch.tv/videos/123456789",
                "https://www.reddit.com/r/videos/comments/abc123/title/",
                "https://www.youtube.com/watch?v=dQw4w9WgXcQ",
                "https://youtu.be/dQw4w9WgXcQ",
                "https://www.youtube.com/shorts/dQw4w9WgXcQ",
                "HTTPS://Vimeo.com/76979871",
            )
            .forEach { assertTrue(it, matches(it)) }
    }

    @Test
    fun `home, search, sign-in, account and consent pages do not match`() {
        listOf(
                "https://vimeo.com/",
                "https://www.instagram.com/",
                "https://www.instagram.com/accounts/login/",
                "https://www.dailymotion.com/",
                "https://www.tiktok.com/",
                "https://www.tiktok.com/@scout2015",
                "https://soundcloud.com/",
                "https://www.youtube.com/",
                "https://m.youtube.com/",
                "https://www.youtube.com/feed/subscriptions",
                "https://www.youtube.com/results?search_query=music",
                "https://accounts.google.com/RotateCookiesPage?origin=https%3A%2F%2Fm.youtube.com",
                "https://accounts.google.com/o/oauth2/auth?client_id=1",
                "https://consent.youtube.com/m?continue=https%3A%2F%2Fm.youtube.com%2F",
                "https://example.com/watch?v=abc",
                "https://zz-no-such-site.example/a/b",
            )
            .forEach { assertFalse(it, matches(it)) }
    }

    @Test
    fun `the page offer follows the table, so a home page or a sign-in frame is not offered`() {
        listOf(
                "https://m.youtube.com/watch?v=dQw4w9WgXcQ",
                "https://youtu.be/dQw4w9WgXcQ",
                "https://www.youtube.com/playlist?list=PLabcdefghijk",
                "https://vimeo.com/76979871",
                "https://www.instagram.com/reel/CxAbCdEf12/",
                "https://www.dailymotion.com/video/x8abcde",
                "https://www.tiktok.com/@scout2015/video/6718335390845095173",
            )
            .forEach { assertTrue(it, isExtractorPageUrl(it)) }
        listOf(
                "https://m.youtube.com/",
                "https://www.youtube.com/feed/subscriptions",
                "https://vimeo.com/",
                "https://www.instagram.com/",
                "https://www.dailymotion.com/",
                "https://www.tiktok.com/",
                "https://accounts.google.com/RotateCookiesPage?origin=https%3A%2F%2Fm.youtube.com",
            )
            .forEach { assertFalse(it, isExtractorPageUrl(it)) }
    }

    @Test
    fun `an embedded frame becomes an entry only when its address matches`() {
        val page = "https://m.youtube.com/"
        val auth = "https://accounts.google.com/RotateCookiesPage?origin=https%3A%2F%2Fm.youtube.com"
        assertEquals(null, extractorPageCapture(auth, pageUrl = page))
        val player = extractorPageCapture("https://player.vimeo.com/video/76979871", pageUrl = "https://blog.example/post")
        assertTrue(player!!.embedded)
        val probe = """[{"url":"$auth","type":""},{"url":"https://player.vimeo.com/video/76979871","type":""}]"""
        val found = capturesFromPlayerProbe(probe, pageUrl = "https://blog.example/post")
        assertTrue(found.none { it.url.contains("accounts.google.com") })
        assertTrue(found.any { it.url.contains("player.vimeo.com") && it.embedded })
    }

    @Test
    fun `sign-in and consent paths never count even when a pattern would accept them`() {
        assertTrue(hasAuthSegment("https://vimeo.com/log_in/consent/x"))
        assertTrue(hasAuthSegment("https://site.example/oauth2/auth"))
        assertFalse(hasAuthSegment("https://vimeo.com/76979871"))
    }

    @Test
    fun `the probe skips frames the user cannot see`() {
        assertTrue(BROWSER_PLAYER_PROBE_JS.contains("if (!shown(el)) continue;"))
        assertTrue(BROWSER_PLAYER_PROBE_JS.contains("el.clientWidth"))
        assertTrue(BROWSER_PLAYER_PROBE_JS.contains("w < 2 || h < 2"))
        assertTrue(BROWSER_PLAYER_PROBE_JS.contains("style.display !== 'none'"))
    }

    @Test
    fun `the pill counts exactly the rows the sheet opens with`() {
        fun cap(url: String) = extractorPageCapture(url)!!
        val page = cap("https://vimeo.com/76979871")
        val embedded = extractorPageCapture("https://player.vimeo.com/video/1", pageUrl = "https://blog.example/")!!
        val file = StreamCapture(url = "https://cdn.example/a.mp4", mediaKind = StreamMediaKind.MP4)
        assertEquals(2, RankedStreamBuckets(primary = listOf(page), other = listOf(file), embedded = listOf(embedded)).offerCount)
        assertEquals(1, RankedStreamBuckets(primary = emptyList(), other = listOf(file)).offerCount)
        assertEquals(0, RankedStreamBuckets(primary = emptyList(), other = emptyList()).offerCount)
    }

    @Test
    fun `going from home to a video and back updates the offer`() {
        val home = "https://m.youtube.com/"
        val watch = "https://m.youtube.com/watch?v=dQw4w9WgXcQ"
        assertEquals(BrowserPageChange.NEW_PAGE, classifyBrowserPageChange(home, watch))
        assertEquals(BrowserPageChange.NEW_PAGE, classifyBrowserPageChange(watch, home))
        assertTrue(extractorPageCapture(watch) != null)
        assertTrue(extractorPageCapture(home) == null)
    }

    @Test
    fun `pages open the configure sheet and captured files keep the quick path`() {
        assertTrue(opensConfigureSheet(extractorPageCapture("https://vimeo.com/76979871")!!))
        val file = StreamCapture(url = "https://cdn.example/a.mp4", mediaKind = StreamMediaKind.MP4)
        assertFalse(opensConfigureSheet(file))
    }
}
