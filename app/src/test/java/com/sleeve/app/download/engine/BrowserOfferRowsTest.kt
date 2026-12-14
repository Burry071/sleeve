package com.sleeve.app.download.engine

import com.sleeve.app.util.DownloadUtil
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/** What the Detected streams sheet shows: groups, order, titles and the "Press Play" signals. */
class BrowserOfferRowsTest {

    private val videoId = "dQw4w9WgXcQ"
    private val moviePage = "https://movies.example/watch/1"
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

    private fun trailer(): StreamCapture =
        extractorPageCapture(url = "https://www.youtube.com/embed/$videoId", pageUrl = moviePage)!!

    @Test
    fun `an embedded trailer never ranks above the movie stream`() {
        val movie = StreamCaptureRanker.classifyInterceptedStream("https://cdn.example.com/hls/master.m3u8", pageUrl = moviePage)!!
        val buckets = StreamCaptureRanker.rankAndPartition(listOf(trailer(), movie))
        assertEquals(listOf(movie.url), buckets.primary.map { it.url })
        assertEquals(listOf("https://www.youtube.com/embed/$videoId"), buckets.embedded.map { it.url })
        assertTrue(buckets.other.isEmpty())
    }

    @Test
    fun `a page with only a trailer has no primary offer`() {
        val buckets = StreamCaptureRanker.rankAndPartition(listOf(trailer()))
        assertTrue(buckets.primary.isEmpty())
        assertEquals(1, buckets.embedded.size)
        assertTrue(buckets.embedded[0].embedded)
    }

    @Test
    fun `the top level page offer stays primary`() {
        val page = extractorPageCapture("https://www.youtube.com/watch?v=$videoId")!!
        assertFalse(page.embedded)
        val buckets = StreamCaptureRanker.rankAndPartition(listOf(page))
        assertEquals(listOf(page.url), buckets.primary.map { it.url })
        assertTrue(buckets.embedded.isEmpty())
    }

    @Test
    fun `seen once as the page itself it is not an embed`() {
        val url = "https://www.youtube.com/embed/$videoId"
        val asPage = extractorPageCapture(url)!!
        val buckets = StreamCaptureRanker.rankAndPartition(listOf(trailer(), asPage))
        assertEquals(listOf(url), buckets.primary.map { it.url })
        assertTrue(buckets.embedded.isEmpty())
    }

    @Test
    fun `rows show a resolution only when the url names one`() {
        fun res(url: String) = StreamCaptureRanker.resolutionLabel(StreamCapture(url = url, mediaKind = StreamMediaKind.HLS))
        assertEquals("1080p", res("https://cdn.example.com/1080p/index.m3u8"))
        assertEquals("4K", res("https://cdn.example.com/movie_2160p.m3u8"))
        assertNull(res("https://cdn.example.com/hls/master.m3u8"))
    }

    @Test
    fun `the page title names the row and the file, not the trailer`() {
        val movie =
            StreamCaptureRanker.classifyInterceptedStream("https://cdn.example.com/hls/master.m3u8", pageUrl = moviePage)!!
                .copy(pageTitle = "Big Buck Bunny (2008)")
        assertEquals("Big Buck Bunny (2008)", movie.suggestedTitle())
        assertEquals(
            "Big Buck Bunny (2008)",
            buildCapturePreferences(movie, DownloadUtil.DownloadPreferences.EMPTY).newTitle,
        )
        assertEquals("Embedded YouTube video", trailer().copy(pageTitle = "Big Buck Bunny").suggestedTitle())
        assertEquals("Master HLS", movie.copy(pageTitle = "").suggestedTitle())
    }

    @Test
    fun `page titles are one short line and never a url`() {
        assertEquals("Big Buck Bunny - Watch", cleanPageTitle("  Big Buck\n Bunny -\tWatch "))
        assertEquals("", cleanPageTitle("https://movies.example/watch/1"))
        assertEquals("", cleanPageTitle("movies.example/watch/1"))
        assertEquals("", cleanPageTitle(null))
        assertEquals("YouTube", cleanPageTitle("YouTube"))
        assertTrue(cleanPageTitle("word ".repeat(100)).length <= 120)
    }

    @Test
    fun `the probe reports a player without offering it`() {
        val withPlayer = """[{"url":"","type":"player"},{"url":"blob:https://movies.example/1","type":""}]"""
        assertTrue(probeFoundPlayer(withPlayer))
        assertTrue(capturesFromPlayerProbe(withPlayer, pageUrl = moviePage).isEmpty())

        val noPlayer = """[{"url":"https://cdn.example.com/hls/master.m3u8","type":""}]"""
        assertFalse(probeFoundPlayer(noPlayer))
        assertEquals(1, capturesFromPlayerProbe(noPlayer, pageUrl = moviePage).size)
        assertFalse(probeFoundPlayer(null))
        assertFalse(probeFoundPlayer("{"))

        assertTrue("tag === 'VIDEO' || tag === 'AUDIO'" in BROWSER_PLAYER_PROBE_JS)
        assertTrue("allowfullscreen" in BROWSER_PLAYER_PROBE_JS)
    }

    @Test
    fun `site suffixes are dropped from page titles`() {
        assertEquals("Never Gonna Give You Up", cleanPageTitle("Never Gonna Give You Up - YouTube", "https://m.youtube.com/watch?v=$videoId"))
        assertEquals("Big Buck Bunny", cleanPageTitle("Big Buck Bunny - Watch Free", moviePage))
        assertEquals("Big Buck Bunny", cleanPageTitle("Big Buck Bunny | Watch Online HD | ArrowTV", "https://www.arrowtv.example/film/1"))
        assertEquals("Big Buck Bunny", cleanPageTitle("Big Buck Bunny \u2013 Movies", "https://movies.example/watch/1"))
        // A real part of the name stays.
        assertEquals(
            "Spider-Man - Into the Spider-Verse",
            cleanPageTitle("Spider-Man - Into the Spider-Verse", moviePage),
        )
        assertEquals("Free Solo", cleanPageTitle("Free Solo", moviePage))
        assertEquals("YouTube", cleanPageTitle("YouTube", "https://m.youtube.com/"))
    }

    @Test
    fun `a new page never inherits the previous video title`() {
        val next = "https://m.youtube.com/watch?v=9bZkp7q19f0"
        assertEquals("", freshPageTitle("First Video - YouTube", next, previousPageTitle = "First Video"))
        assertEquals("Second Video", freshPageTitle("Second Video - YouTube", next, previousPageTitle = "First Video"))
        assertEquals("Second Video", freshPageTitle("Second Video", next, previousPageTitle = ""))
    }

    @Test
    fun `the press play bar only shows on a single video page`() {
        fun hint(url: String, offers: Int = 0, loading: Boolean = false, player: Boolean = true, drm: Boolean = false) =
            shouldShowNoVideoHint(url, offers, loading, player, drm)
        assertTrue(hint("https://movies.example/watch/1"))
        // YouTube home and feeds autoplay inline previews; watch pages get the chip.
        assertFalse(hint("https://m.youtube.com/"))
        assertFalse(hint("https://m.youtube.com/feed/subscriptions"))
        // A site's front page with an autoplaying hero trailer.
        assertFalse(hint("https://movies.example/"))
        assertFalse(hint("https://movies.example"))
        assertFalse(hint("https://movies.example/watch/1", offers = 1))
        assertFalse(hint("https://movies.example/watch/1", loading = true))
        assertFalse(hint("https://movies.example/watch/1", player = false))
        // DRM is worth saying anywhere.
        assertTrue(hint("https://movies.example/", player = false, drm = true))
        assertFalse(hint("https://movies.example/", drm = true, offers = 2))
    }

    @Test
    fun `a drm support check does not hide a stream that was found`() {
        val movie = StreamCaptureRanker.classifyInterceptedStream("https://cdn.example.com/hls/master.m3u8", pageUrl = moviePage)!!
        assertFalse(showsDrmNote(true, StreamCaptureRanker.rankAndPartition(listOf(movie))))
        assertTrue(showsDrmNote(true, StreamCaptureRanker.rankAndPartition(listOf(trailer()))))
        assertTrue(showsDrmNote(true, StreamCaptureRanker.rankAndPartition(emptyList())))
        assertFalse(showsDrmNote(false, StreamCaptureRanker.rankAndPartition(emptyList())))
    }
}
