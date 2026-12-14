package com.sleeve.app.download.engine

import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.snapshots.SnapshotStateMap
import com.sleeve.app.download.DownloaderV2
import com.sleeve.app.download.Task
import com.sleeve.app.util.DownloadUtil
import java.net.InetAddress
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class BrowserDownloadOfferTest {

    private val videoId = "dQw4w9WgXcQ"
    private lateinit var previousResolver: HostAddressResolver

    private class RecordingDownloader : DownloaderV2 {
        val enqueued = mutableListOf<Task>()

        override fun getTaskStateMap(): SnapshotStateMap<Task, Task.State> = mutableStateMapOf()

        override fun cancel(task: Task): Boolean = false

        override fun restart(task: Task) {}

        override fun enqueue(task: Task) {
            enqueued.add(task)
        }

        override fun enqueue(task: Task, state: Task.State) {
            enqueued.add(task)
        }

        override fun remove(task: Task): Boolean = false
    }

    @Before
    fun setUp() {
        previousResolver = SsrfDns.resolver
        SsrfDns.resolver = SsrfTestFixtures.publicOnlyResolver
        SessionHeaderVault.clearForTest()
        installUrlPatternTable()
    }

    @After
    fun tearDown() {
        SessionHeaderVault.clearForTest()
        SsrfDns.resolver = previousResolver
    }

    @Test
    fun `youtube watch shorts and share links are page downloads without a media request`() {
        val offered =
            listOf(
                "https://www.youtube.com/watch?v=$videoId",
                "https://m.youtube.com/shorts/$videoId?feature=share",
                "https://youtu.be/$videoId",
                "https://www.youtube.com/embed/$videoId",
                "https://www.youtube.com/live/$videoId",
                "https://music.youtube.com/watch?v=$videoId",
                "https://www.youtube-nocookie.com/embed/$videoId",
                "HTTPS://WWW.YouTube.com/watch?v=$videoId&t=30s",
                "https://www.youtube.com/playlist?list=PL0123456789ab",
            )
        for (url in offered) {
            assertNull(
                "A watch page is not a raw media request: $url",
                StreamCaptureRanker.classifyInterceptedStream(url),
            )
            val capture = extractorPageCapture(url)
            assertEquals("Expected a page offer for $url", StreamMediaKind.PAGE, capture?.mediaKind)
            assertEquals("This page", capture?.label)
            assertFalse(StreamClassifier.shouldPreflightUrl(url))
        }
    }

    @Test
    fun `youtube home search and channel pages are not download offers`() {
        val skipped =
            listOf(
                "https://www.youtube.com/",
                "https://www.youtube.com/feed/subscriptions",
                "https://www.youtube.com/results?search_query=cats",
                "https://www.youtube.com/@veritasium",
                "https://www.youtube.com/watch?v=short",
                "https://www.youtube.com/playlist",
                "https://www.youtube.com/s/player/base.js",
            )
        for (url in skipped) {
            assertFalse(url, isExtractorPageUrl(url))
            assertNull(extractorPageCapture(url))
        }
    }

    @Test
    fun `other extractor sites offer the page when it names content`() {
        val offered =
            listOf(
                "https://Vimeo.com/123456789",
                "https://player.vimeo.com/video/123456789",
                "https://www.tiktok.com/@user/video/1234567890123",
                "https://twitter.com/user/status/123",
                "https://x.com/user/status/123",
                "https://www.reddit.com/r/videos/comments/abc123/title",
                "https://www.twitch.tv/videos/123456",
                "https://soundcloud.com/artist/track",
                "https://www.instagram.com/reel/CxAbCdEf/",
                "https://www.dailymotion.com/video/x123abc",
                "https://open.spotify.com/track/abc123",
            )
        for (url in offered) {
            assertTrue(url, isExtractorPageUrl(url))
        }
        val skipped =
            listOf(
                "https://vimeo.com/",
                "https://vimeo.com/login",
                "https://twitter.com/home",
                "https://x.com/explore",
                "https://www.instagram.com/accounts/login/",
                "https://open.spotify.com/",
                "https://example.com/watch?v=$videoId",
            )
        for (url in skipped) {
            assertFalse(url, isExtractorPageUrl(url))
        }
    }

    @Test
    fun `embedded player url is a separate page offer`() {
        val capture =
            extractorPageCapture(
                url = "https://www.youtube.com/embed/$videoId",
                pageUrl = "https://movies.example/watch/1",
            )
        assertEquals(StreamMediaKind.PAGE, capture?.mediaKind)
        assertEquals("Embedded YouTube video", capture?.label)
        assertEquals("https://movies.example/watch/1", capture?.referer)
    }

    @Test
    fun `private loopback and non-http urls are not page or media offers`() {
        val blocked =
            listOf(
                "http://127.0.0.1/watch?v=$videoId",
                "http://10.0.0.5/video.mp4",
                "http://192.168.1.20/master.m3u8",
                "http://169.254.169.254/latest/video.mp4",
                "http://[::1]/live.m3u8",
                "file:///sdcard/video.mp4",
                "blob:https://www.youtube.com/$videoId",
                "javascript:alert(1)",
                "data:video/mp4;base64,AAAA",
            )
        for (url in blocked) {
            assertFalse(url, isExtractorPageUrl(url))
            assertTrue(url, capturesForBrowserRequest(url).isEmpty())
        }

        SsrfDns.resolver =
            HostAddressResolver { listOf(InetAddress.getByName("10.1.2.3")) }
        val watch = "https://www.youtube.com/watch?v=$videoId"
        assertFalse(isExtractorPageUrl(watch))
        assertNull(extractorPageCapture(watch))
        assertNull(
            enqueueCapturedStream(
                downloader = RecordingDownloader(),
                capture =
                    StreamCapture(
                        url = watch,
                        mediaKind = StreamMediaKind.PAGE,
                    ),
                basePreferences = DownloadUtil.DownloadPreferences.EMPTY,
            ),
        )
    }

    @Test
    fun `extensionless manifests progressive files and nested iframe urls are detected`() {
        val hls =
            StreamCaptureRanker.classifyInterceptedStream(
                "https://cdn.example.com/get?file=master.m3u8&token=1",
            )
        assertEquals(StreamMediaKind.HLS, hls?.mediaKind)

        val dash =
            StreamCaptureRanker.classifyInterceptedStream(
                "https://cdn.example.com/live?format=mpd",
            )
        assertEquals(StreamMediaKind.DASH, dash?.mediaKind)

        val progressive =
            StreamCaptureRanker.classifyInterceptedStream(
                "https://cdn.example.com/media?mime=video%2Fmp4",
            )
        assertEquals(StreamMediaKind.MP4, progressive?.mediaKind)

        assertNull(
            StreamCaptureRanker.classifyInterceptedStream(
                "https://rr1---sn-4g5e.googlevideo.com/videoplayback?mime=video%2Fmp4&itag=18",
                responseContentType = "video/mp4",
            ),
        )

        val nested =
            capturesForBrowserRequest(
                url =
                    "https://player.example/embed.html?url=" +
                        "https%3A%2F%2Fcdn.example.com%2Fhls%2Fmaster.m3u8",
                pageUrl = "https://movies.example/watch/1",
            )
        assertEquals(1, nested.size)
        assertEquals(StreamMediaKind.HLS, nested[0].mediaKind)
        assertEquals("https://cdn.example.com/hls/master.m3u8", nested[0].url)

        val embeddedYouTube =
            capturesForBrowserRequest(
                url =
                    "https://movies.example/go?target=" +
                        "https%3A%2F%2Fwww.youtube.com%2Fwatch%3Fv%3D$videoId",
                pageUrl = "https://movies.example/go",
            )
        assertEquals(1, embeddedYouTube.size)
        assertEquals(StreamMediaKind.PAGE, embeddedYouTube[0].mediaKind)
        assertEquals("https://www.youtube.com/watch?v=$videoId", embeddedYouTube[0].url)
        assertEquals("Embedded YouTube video", embeddedYouTube[0].label)

        assertTrue(
            capturesForBrowserRequest(
                "https://player.example/embed.html?url=" +
                    "http%3A%2F%2F127.0.0.1%2Fsecret.m3u8",
            ).isEmpty(),
        )
        assertTrue(
            capturesForBrowserRequest(
                "https://player.example/embed.html?url=" +
                    "http%3A%2F%2F169.254.169.254%2Flatest.mp4",
            ).isEmpty(),
        )
        assertTrue(
            capturesForBrowserRequest("https://license.example.com/widevine/license").isEmpty(),
        )
    }

    @Test
    fun `player probe keeps http media and extractor iframes and drops blob and private urls`() {
        val payload =
            """
            [
              {"url":"https://www.youtube.com/embed/$videoId","type":""},
              {"url":"blob:https://www.youtube.com/8c1c","type":"video/mp4"},
              {"url":"https://cdn.example.com/hls/master.m3u8","type":""},
              {"url":"https://cdn.example.com/stream","type":"application/vnd.apple.mpegurl"},
              {"url":"https://cdn.example.com/clip.mp4","type":"video/mp4"},
              {"url":"http://127.0.0.1/secret.mp4","type":"video/mp4"},
              {"url":"https://rr.googlevideo.com/videoplayback?mime=video/mp4","type":"video/mp4"},
              {"url":"https://license.example.com/widevine","type":"application/octet-stream"}
            ]
            """.trimIndent()
        val found =
            capturesFromPlayerProbe(
                payload = payload,
                pageUrl = "https://movies.example/watch/1",
            )
        val urls = found.map { it.url }
        assertTrue(urls.contains("https://www.youtube.com/embed/$videoId"))
        assertTrue(urls.contains("https://cdn.example.com/hls/master.m3u8"))
        assertTrue(urls.contains("https://cdn.example.com/stream"))
        assertTrue(urls.contains("https://cdn.example.com/clip.mp4"))
        assertEquals(StreamMediaKind.HLS, found.first { it.url.endsWith("/stream") }.mediaKind)
        assertEquals(StreamMediaKind.PAGE, found.first { it.url.contains("/embed/") }.mediaKind)
        assertTrue(found.none { it.url.startsWith("blob:") })
        assertTrue(found.none { it.url.contains("127.0.0.1") })
        assertTrue(found.none { it.url.contains("googlevideo.com") })
        assertTrue(found.none { it.url.contains("widevine") })

        val wrapped = Json.encodeToString(String.serializer(), payload)
        assertEquals(urls, capturesFromPlayerProbe(wrapped).map { it.url })
        assertTrue(capturesFromPlayerProbe(null).isEmpty())
        assertTrue(capturesFromPlayerProbe("null").isEmpty())
        assertTrue(capturesFromPlayerProbe("undefined").isEmpty())
        assertTrue(capturesFromPlayerProbe("{").isEmpty())
        assertTrue("video,audio,source,iframe" in BROWSER_PLAYER_PROBE_JS)
    }

    @Test
    fun `page enqueue uses the yt-dlp task and manifests stay off the direct path`() {
        val downloader = RecordingDownloader()
        val page = extractorPageCapture("https://youtu.be/$videoId")!!
        val pageTask =
            enqueueCapturedStream(
                downloader = downloader,
                capture = page,
                sessionHeaders = mapOf("Cookie" to "SECRET_COOKIE", "Authorization" to "SECRET"),
                basePreferences =
                    DownloadUtil.DownloadPreferences.EMPTY.copy(
                        cookies = true,
                        galleryDirect = true,
                    ),
            )
        assertEquals("https://youtu.be/$videoId", pageTask?.url)
        assertFalse(pageTask!!.preferences.galleryDirect)
        assertTrue(pageTask.preferences.cookies)
        assertFalse(SessionHeaderVault.contains(pageTask.id))
        assertFalse(StreamClassifier.shouldPreflightUrl(page.url))

        val hls =
            StreamCaptureRanker.classifyInterceptedStream("https://cdn.example.com/a.m3u8")!!
        val dash =
            StreamCaptureRanker.classifyInterceptedStream("https://cdn.example.com/a.mpd")!!
        val hlsTask =
            enqueueCapturedStream(
                downloader = downloader,
                capture = hls,
                basePreferences = DownloadUtil.DownloadPreferences.EMPTY.copy(galleryDirect = true),
            )
        val dashTask =
            enqueueCapturedStream(
                downloader = downloader,
                capture = dash,
                basePreferences = DownloadUtil.DownloadPreferences.EMPTY.copy(galleryDirect = true),
            )
        assertFalse(hlsTask!!.preferences.galleryDirect)
        assertFalse(dashTask!!.preferences.galleryDirect)
        assertTrue(StreamClassifier.shouldPreflightUrl(hls.url))
        assertTrue(StreamClassifier.shouldPreflightUrl(dash.url))

        assertNull(
            enqueueCapturedStream(
                downloader = downloader,
                capture = page.copy(url = "https://example.com/article"),
                basePreferences = DownloadUtil.DownloadPreferences.EMPTY,
            ),
        )
        assertEquals(3, downloader.enqueued.size)
    }

    @Test
    fun `a page offer ranks with sniffed media instead of replacing it`() {
        val page = extractorPageCapture("https://www.youtube.com/watch?v=$videoId")!!
        val media =
            StreamCaptureRanker.classifyInterceptedStream(
                "https://cdn.example.com/hls/master.m3u8",
            )!!
        val again = extractorPageCapture("HTTPS://www.youtube.com/watch?v=$videoId")!!
        val buckets = StreamCaptureRanker.rankAndPartition(listOf(media, page, again))
        assertEquals(2, buckets.primary.size)
        assertEquals(StreamMediaKind.PAGE, buckets.primary[0].mediaKind)
        assertEquals(StreamMediaKind.HLS, buckets.primary[1].mediaKind)
        assertTrue(buckets.other.isEmpty())
    }
}
