package com.sleeve.app.download.engine

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class StreamCaptureRankerTest {

    private lateinit var previousResolver: HostAddressResolver

    @Before
    fun installPublicFakeDns() {
        previousResolver = SsrfDns.resolver
        SsrfDns.resolver = SsrfTestFixtures.publicOnlyResolver
    }

    @After
    fun restoreDns() {
        SsrfDns.resolver = previousResolver
    }

    @Test
    fun `classifyInterceptedStream detects hls dash mp4 audio and mime-typed streams`() {
        val hls =
            StreamCaptureRanker.classifyInterceptedStream(
                url = "https://cdn.example.com/hls/master.m3u8?token=abc",
                requestHeaders =
                    mapOf(
                        "referer" to "https://watch.example.com/v/1",
                        "user-agent" to "TestAgent/1.0",
                    ),
                detectedAtMs = 1000L,
            )
        assertNotNull(hls)
        assertEquals(StreamMediaKind.HLS, hls!!.mediaKind)
        assertEquals("https://watch.example.com/v/1", hls.referer)
        assertEquals("TestAgent/1.0", hls.userAgent)
        assertEquals("https://cdn.example.com:443", hls.origin)
        assertEquals("Master HLS", hls.label)
        assertEquals(1000L, hls.detectedAtMs)

        val dash =
            StreamCaptureRanker.classifyInterceptedStream(
                url = "https://cdn.example.com/dash/manifest.mpd",
                pageUrl = "https://watch.example.com/live",
                userAgent = "FallbackUA/2.0",
            )
        assertNotNull(dash)
        assertEquals(StreamMediaKind.DASH, dash!!.mediaKind)
        assertEquals("https://watch.example.com/live", dash.referer)
        assertEquals("FallbackUA/2.0", dash.userAgent)
        assertEquals("Master DASH", dash.label)

        val mp4 =
            StreamCaptureRanker.classifyInterceptedStream(
                url = "https://cdn.example.com/media/clip_1080p.mp4",
                contentLengthBytes = 12_000_000L,
            )
        assertNotNull(mp4)
        assertEquals(StreamMediaKind.MP4, mp4!!.mediaKind)
        assertEquals(12_000_000L, mp4.estimatedSizeBytes)
        assertEquals("1080p", mp4.label)

        val webm =
            StreamCaptureRanker.classifyInterceptedStream(
                url = "https://cdn.example.com/media/trailer.webm",
            )
        assertNotNull(webm)
        assertEquals(StreamMediaKind.MP4, webm!!.mediaKind)
        assertEquals("trailer", webm.label)

        val m4a =
            StreamCaptureRanker.classifyInterceptedStream(
                url = "https://cdn.example.com/audio/podcast.m4a",
            )
        assertNotNull(m4a)
        assertEquals(StreamMediaKind.AUDIO, m4a!!.mediaKind)

        val mp3 =
            StreamCaptureRanker.classifyInterceptedStream(
                url = "https://cdn.example.com/audio/track.mp3",
            )
        assertNotNull(mp3)
        assertEquals(StreamMediaKind.AUDIO, mp3!!.mediaKind)

        val mimeHls =
            StreamCaptureRanker.classifyInterceptedStream(
                url = "https://cdn.example.com/stream/playlist.json",
                responseContentType = "application/vnd.apple.mpegurl; charset=utf-8",
            )
        assertNotNull(mimeHls)
        assertEquals(StreamMediaKind.HLS, mimeHls!!.mediaKind)

        val mimeDash =
            StreamCaptureRanker.classifyInterceptedStream(
                url = "https://cdn.example.com/stream/dyn",
                responseContentType = "application/dash+xml",
            )
        assertNotNull(mimeDash)
        assertEquals(StreamMediaKind.DASH, mimeDash!!.mediaKind)

        val mimeVideo =
            StreamCaptureRanker.classifyInterceptedStream(
                url = "https://cdn.example.com/play/98765",
                responseContentType = "video/mp4",
                contentLengthBytes = 5_000_000L,
            )
        assertNotNull(mimeVideo)
        assertEquals(StreamMediaKind.MP4, mimeVideo!!.mediaKind)

        val mimeAudio =
            StreamCaptureRanker.classifyInterceptedStream(
                url = "https://cdn.example.com/listen/555",
                responseContentType = "audio/mpeg",
            )
        assertNotNull(mimeAudio)
        assertEquals(StreamMediaKind.AUDIO, mimeAudio!!.mediaKind)
    }

    @Test
    fun `classifyInterceptedStream ignores media segments subtitles images and static assets`() {
        val ignoredUrls =
            listOf(
                "https://cdn.example.com/hls/seg001.ts",
                "https://cdn.example.com/dash/chunk-04.m4s",
                "https://cdn.example.com/dash/video.cmfv",
                "https://cdn.example.com/dash/audio.cmfa",
                "https://cdn.example.com/subs/en.vtt",
                "https://cdn.example.com/subs/en.srt",
                "https://cdn.example.com/static/app.js",
                "https://cdn.example.com/static/style.css",
                "https://cdn.example.com/img/thumb.png",
                "https://cdn.example.com/img/thumb.jpg",
                "https://cdn.example.com/img/thumb.webp",
                "https://cdn.example.com/img/pixel.gif",
                "https://cdn.example.com/img/icon.svg",
                "https://cdn.example.com/fonts/font.woff2",
                "https://cdn.example.com/favicon.ico",
                "https://cdn.example.com/api/config.json",
            )
        for (url in ignoredUrls) {
            assertNull("Expected $url to be ignored", StreamCaptureRanker.classifyInterceptedStream(url))
        }
    }

    @Test
    fun `rankAndPartition deduplicates repeated hits while preserving richest metadata`() {
        val url = "https://cdn.example.com/video/movie.mp4?sig=123"
        val first =
            StreamCapture(
                url = url,
                mediaKind = StreamMediaKind.MP4,
                referer = "",
                userAgent = "",
                estimatedSizeBytes = -1L,
                label = "",
                detectedAtMs = 100L,
            )
        val second =
            StreamCapture(
                url = "https://CDN.EXAMPLE.COM:443/video/movie.mp4?sig=123#t=0",
                mediaKind = StreamMediaKind.MP4,
                referer = "https://watch.example.com/movie",
                userAgent = "Browser/1.0",
                estimatedSizeBytes = 42_000_000L,
                label = "1080p",
                detectedAtMs = 200L,
            )

        val buckets = StreamCaptureRanker.rankAndPartition(listOf(first, second))
        assertEquals(1, buckets.primary.size)
        assertTrue(buckets.other.isEmpty())

        val merged = buckets.primary.single()
        assertEquals(42_000_000L, merged.estimatedSizeBytes)
        assertEquals("1080p", merged.label)
        assertEquals("https://watch.example.com/movie", merged.referer)
        assertEquals("Browser/1.0", merged.userAgent)
        assertEquals(200L, merged.detectedAtMs)
    }

    @Test
    fun `rankAndPartition ranks master manifests and higher quality streams ahead of lower quality and audio`() {
        val audio =
            StreamCapture(
                url = "https://cdn.example.com/a/soundtrack.m4a",
                mediaKind = StreamMediaKind.AUDIO,
                estimatedSizeBytes = 8_000_000L,
                detectedAtMs = 500L,
            )
        val mp4Small =
            StreamCapture(
                url = "https://cdn.example.com/v/clip_480p.mp4",
                mediaKind = StreamMediaKind.MP4,
                estimatedSizeBytes = 6_000_000L,
                label = "480p",
                detectedAtMs = 400L,
            )
        val mp4Large =
            StreamCapture(
                url = "https://cdn.example.com/v/clip_1080p.mp4",
                mediaKind = StreamMediaKind.MP4,
                estimatedSizeBytes = 85_000_000L,
                label = "1080p",
                detectedAtMs = 300L,
            )
        val hlsVariant =
            StreamCapture(
                url = "https://cdn.example.com/hls/720p/stream.m3u8",
                mediaKind = StreamMediaKind.HLS,
                label = "720p",
                detectedAtMs = 200L,
            )
        val hlsMaster =
            StreamCapture(
                url = "https://cdn.example.com/hls/master.m3u8",
                mediaKind = StreamMediaKind.HLS,
                label = "Master HLS",
                detectedAtMs = 100L,
            )
        val dashMaster =
            StreamCapture(
                url = "https://cdn.example.com/dash/manifest.mpd",
                mediaKind = StreamMediaKind.DASH,
                label = "Master DASH",
                detectedAtMs = 150L,
            )

        val buckets =
            StreamCaptureRanker.rankAndPartition(
                listOf(audio, mp4Small, hlsVariant, mp4Large, hlsMaster, dashMaster),
            )
        assertTrue(buckets.other.isEmpty())
        assertEquals(
            listOf(
                dashMaster.url,
                hlsMaster.url,
                mp4Large.url,
                hlsVariant.url,
                mp4Small.url,
                audio.url,
            ),
            buckets.primary.map { it.url },
        )
    }

    @Test
    fun `rankAndPartition separates ad domains prerolls and tiny videos into other bucket`() {
        val realMaster =
            StreamCapture(
                url = "https://video.example.com/hls/master.m3u8",
                mediaKind = StreamMediaKind.HLS,
                label = "Master HLS",
                detectedAtMs = 100L,
            )
        val unknownSizeMp4 =
            StreamCapture(
                url = "https://video.example.com/files/episode.mp4",
                mediaKind = StreamMediaKind.MP4,
                estimatedSizeBytes = -1L,
                detectedAtMs = 110L,
            )
        val thresholdMp4 =
            StreamCapture(
                url = "https://video.example.com/files/normal.mp4",
                mediaKind = StreamMediaKind.MP4,
                estimatedSizeBytes = StreamCaptureRanker.TINY_VIDEO_THRESHOLD_BYTES,
                detectedAtMs = 120L,
            )
        val adDomain =
            StreamCapture(
                url = "https://pubads.g.doubleclick.net/gampad/video.mp4",
                mediaKind = StreamMediaKind.MP4,
                estimatedSizeBytes = 2_000_000L,
                detectedAtMs = 200L,
            )
        val imaAd =
            StreamCapture(
                url = "https://imasdk.googleapis.com/js/sdkloader/ad.m3u8",
                mediaKind = StreamMediaKind.HLS,
                detectedAtMs = 210L,
            )
        val preroll =
            StreamCapture(
                url = "https://video.example.com/preroll/sponsor.mp4",
                mediaKind = StreamMediaKind.MP4,
                estimatedSizeBytes = 1_500_000L,
                detectedAtMs = 220L,
            )
        val tinyMp4 =
            StreamCapture(
                url = "https://video.example.com/preview/hover.mp4",
                mediaKind = StreamMediaKind.MP4,
                estimatedSizeBytes = StreamCaptureRanker.TINY_VIDEO_THRESHOLD_BYTES - 1L,
                detectedAtMs = 230L,
            )

        val buckets =
            StreamCaptureRanker.rankAndPartition(
                listOf(realMaster, unknownSizeMp4, thresholdMp4, adDomain, imaAd, preroll, tinyMp4),
            )

        assertEquals(
            setOf(realMaster.url, unknownSizeMp4.url, thresholdMp4.url),
            buckets.primary.map { it.url }.toSet(),
        )
        assertEquals(
            listOf(tinyMp4.url, preroll.url, imaAd.url, adDomain.url),
            buckets.other.map { it.url },
        )
    }

    @Test
    fun `sniffAdBlocker blocks ad hosts subdomains and ad paths while preserving video cdns`() {
        assertTrue(SniffAdBlocker.isBlockedAdOrTrackerHost("doubleclick.net"))
        assertTrue(SniffAdBlocker.isBlockedAdOrTrackerHost("GOOGLEADS.G.DOUBLECLICK.NET."))
        assertTrue(SniffAdBlocker.isBlockedAdOrTrackerHost("imasdk.googleapis.com"))
        assertTrue(SniffAdBlocker.isBlockedAdOrTrackerHost("sub.taboola.com"))
        assertTrue(SniffAdBlocker.isBlockedAdOrTrackerHost("connect.facebook.net"))

        assertFalse(SniffAdBlocker.isBlockedAdOrTrackerHost("mydoubleclick.net"))
        assertFalse(SniffAdBlocker.isBlockedAdOrTrackerHost("player.vimeo.com"))
        assertFalse(SniffAdBlocker.isBlockedAdOrTrackerHost("cdn.example.com"))
        assertFalse(SniffAdBlocker.isBlockedAdOrTrackerHost(""))

        assertTrue(
            SniffAdBlocker.isBlockedAdOrTrackerUrl("https://cdn.example.com/pagead/view.mp4"),
        )
        assertTrue(
            SniffAdBlocker.isBlockedAdOrTrackerUrl("https://cdn.example.com/ads/vast/clip.m3u8"),
        )
        assertTrue(
            SniffAdBlocker.isBlockedAdOrTrackerUrl("https://cdn.example.com/pre-roll/spot.mp4"),
        )
        assertTrue(
            SniffAdBlocker.isBlockedAdOrTrackerUrl("https://cdn.example.com/telemetry/ping"),
        )
        assertFalse(
            SniffAdBlocker.isBlockedAdOrTrackerUrl("https://cdn.vimeo.com/video/12345/master.m3u8"),
        )
    }

    @Test
    fun `streamCapture hostDisplay and suggestedTitle are clean and blank-safe`() {
        val capture =
            StreamCapture(
                url = "https://WWW.Example.COM/videos/My%20Clip.mp4?token=secret&exp=123#frag",
                mediaKind = StreamMediaKind.MP4,
            )
        assertEquals("example.com", capture.hostDisplay())
        assertEquals("My Clip", capture.suggestedTitle())

        val withLabel = capture.copy(label = "Concert Live?token=leak")
        assertEquals("Concert Live", withLabel.suggestedTitle())

        val malformed = StreamCapture(url = "not a valid url :::", mediaKind = StreamMediaKind.OTHER)
        assertTrue(malformed.suggestedTitle().isNotBlank())
    }
}
