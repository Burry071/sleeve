package com.sleeve.app.download.engine

import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.snapshots.SnapshotStateMap
import com.sleeve.app.download.DownloaderV2
import com.sleeve.app.download.Task
import com.sleeve.app.util.DownloadUtil
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class MovieSiteDetectionTest {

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

    private fun hls(url: String, label: String = "", detectedAtMs: Long = 1L) =
        StreamCapture(url = url, mediaKind = StreamMediaKind.HLS, label = label, detectedAtMs = detectedAtMs)

    private val master =
        """
        #EXTM3U
        #EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="aud",NAME="en",URI="audio/en.m3u8"
        #EXT-X-STREAM-INF:BANDWIDTH=800000,RESOLUTION=640x360
        360/index.m3u8
        #EXT-X-STREAM-INF:BANDWIDTH=5000000,RESOLUTION=1920x1080
        https://cdn2.example.com/1080/index.m3u8?sig=1
        #EXT-X-I-FRAME-STREAM-INF:BANDWIDTH=90000,URI="iframes.m3u8"
        """.trimIndent()

    // --- Content type from URL tokens ---

    @Test
    fun `extensionless urls that name a manifest become probe candidates, never rows`() {
        val candidates =
            listOf(
                "https://api.example.com/hls/stream?id=9",
                "https://api.example.com/v1/source?type=dash&id=9",
                "https://api.example.com/play/master?id=9",
                "https://api.example.com/watch/playlist.php?v=9",
                "https://api.example.com/x_manifest_1",
            )
        for (url in candidates) {
            val capture =
                StreamCaptureRanker.manifestCandidate(
                    url = url,
                    requestHeaders = mapOf("User-Agent" to "UA/1"),
                    pageUrl = "https://movies.example/watch/9",
                )
            assertNotNull("Expected a candidate for $url", capture)
            assertEquals(StreamMediaKind.OTHER, capture!!.mediaKind)
            // No Referer header came with the request, so the page address is
            // only the download fallback and a probe must not send it.
            assertEquals("https://movies.example/watch/9", capture.referer)
            assertFalse(capture.refererFromWebView)
            assertEquals("UA/1", capture.userAgent)
            assertTrue(needsManifestProbe(capture))
        }
    }

    @Test
    fun `media files, page files and plain api calls are not manifest candidates`() {
        val rejected =
            listOf(
                "https://cdn.example.com/hls/seg-1.ts",
                "https://cdn.example.com/hls/thumb.jpg",
                "https://cdn.example.com/hls/movie.mp4",
                "https://cdn.example.com/hls/master.m3u8",
                "https://cdn.example.com/dash/manifest.mpd",
                "https://movies.example/hls/index.html",
                "https://api.example.com/v1/user?id=9",
                "https://api.example.com/hlsx/stream",
                "https://rr1---sn.googlevideo.com/videoplayback?mime=video/mp4&playlist=1",
                "http://127.0.0.1/hls/stream",
                "http://169.254.169.254/latest/manifest",
            )
        for (url in rejected) {
            assertNull("Expected no candidate for $url", StreamCaptureRanker.manifestCandidate(url))
        }
    }

    // --- Probe budget ---

    @Test
    fun `probe cap is 6 per page and 3 on low-RAM phones`() {
        val gb = 1024L * 1024L * 1024L
        assertEquals(6, manifestProbeCap(8 * gb, isLowRamDevice = false))
        assertEquals(3, manifestProbeCap(4 * gb, isLowRamDevice = false))
        assertEquals(3, manifestProbeCap(12 * gb, isLowRamDevice = true))
        assertEquals(6, manifestProbeCap(0L, isLowRamDevice = false))
    }

    @Test
    fun `budget counts each url once and resets on a new page`() {
        val budget = ManifestProbeBudget(maxFetches = 3)
        assertTrue(budget.tryStart(1L, "https://cdn.example.com/a.m3u8"))
        assertFalse(budget.tryStart(1L, "https://CDN.example.com/a.m3u8#t=1"))
        assertTrue(budget.tryStart(1L, "https://cdn.example.com/b.m3u8"))
        assertTrue(budget.tryStart(1L, "https://cdn.example.com/c.m3u8"))
        assertFalse(budget.tryStart(1L, "https://cdn.example.com/d.m3u8"))
        assertTrue(budget.tryStart(2L, "https://cdn.example.com/a.m3u8"))
    }

    @Test
    fun `probe sends only a cut-down Referer and User-Agent and skips unsafe urls`() {
        val calls = mutableListOf<Pair<String, Map<String, String>>>()
        val capture =
            StreamCapture(
                url = "https://cdn.example.com/hls/stream",
                mediaKind = StreamMediaKind.OTHER,
                referer = "https://movies.example/watch/9?token=secret#t=3",
                userAgent = "UA/1",
                refererFromWebView = true,
            )
        val facts =
            probeManifest(capture) { url, headers ->
                calls += url to headers
                StreamClassification(
                    kind = StreamKind.HLS_MANIFEST,
                    finalUrl = url,
                    manifestText = master,
                )
            }
        assertEquals(
            listOf(
                "https://cdn.example.com/hls/stream" to
                    mapOf("Referer" to "https://movies.example/", "User-Agent" to "UA/1"),
            ),
            calls,
        )
        assertEquals(StreamMediaKind.HLS, facts?.kind)

        assertNull(probeManifest(capture.copy(url = "http://10.0.0.5/hls/stream")) { _, _ -> error("no fetch") })
    }

    @Test
    fun `a probe that answers with a page or an error yields nothing`() {
        val capture = StreamCapture(url = "https://cdn.example.com/hls/stream", mediaKind = StreamMediaKind.OTHER)
        assertNull(
            probeManifest(capture) { url, _ ->
                StreamClassification(kind = StreamKind.FALLBACK_YTDLP, finalUrl = url)
            },
        )
        assertNull(probeManifest(capture) { _, _ -> throw IllegalStateException("boom") })
    }

    // --- Master playlist facts and variant folding ---

    @Test
    fun `master playlist yields top height and every variant key`() {
        val facts =
            manifestFactsFrom(
                StreamClassification(
                    kind = StreamKind.HLS_MANIFEST,
                    finalUrl = "https://cdn.example.com/v/master.m3u8",
                    manifestText = master,
                ),
            )!!
        assertEquals(1080, facts.topHeight)
        assertFalse(facts.drm)
        assertEquals(
            setOf(
                "https://cdn.example.com/v/audio/en.m3u8",
                "https://cdn.example.com/v/360/index.m3u8",
                "https://cdn2.example.com/1080/index.m3u8?sig=1",
                "https://cdn.example.com/v/iframes.m3u8",
            ),
            facts.variantKeys,
        )
        val labeled = applyManifestFacts(hls("https://cdn.example.com/v/master.m3u8", "Master HLS"), facts)
        assertEquals("1080p", labeled.label)
        assertEquals(
            "4K",
            applyManifestFacts(labeled, facts.copy(topHeight = 2160, variantKeys = emptySet())).label,
        )
    }

    @Test
    fun `a probed candidate gets its real kind and a readable label`() {
        val candidate = StreamCapture(url = "https://api.example.com/hls/stream", mediaKind = StreamMediaKind.OTHER)
        val probed = applyManifestFacts(candidate, ManifestFacts(kind = StreamMediaKind.DASH))
        assertEquals(StreamMediaKind.DASH, probed.mediaKind)
        assertEquals("DASH", probed.label)
        val dash =
            manifestFactsFrom(
                StreamClassification(
                    kind = StreamKind.DASH_MANIFEST,
                    finalUrl = "https://api.example.com/dash/stream",
                    manifestText = """<MPD><Representation height="720"/><Representation height="1080"/></MPD>""",
                ),
            )
        assertEquals(1080, dash?.topHeight)
    }

    @Test
    fun `variants of a probed master fold into the master row`() {
        val facts =
            manifestFactsFrom(
                StreamClassification(
                    kind = StreamKind.HLS_MANIFEST,
                    finalUrl = "https://cdn.example.com/v/master.m3u8",
                    manifestText = master,
                ),
            )!!
        val masterRow = applyManifestFacts(hls("https://cdn.example.com/v/master.m3u8"), facts)
        val ranked =
            StreamCaptureRanker.rankAndPartition(
                listOf(
                    hls("https://cdn.example.com/v/360/index.m3u8", detectedAtMs = 2L),
                    masterRow,
                    hls("https://cdn2.example.com/1080/index.m3u8?sig=1", detectedAtMs = 3L),
                    hls("https://other.example.com/clip/index.m3u8", detectedAtMs = 4L),
                ),
            )
        assertEquals(
            listOf("https://cdn.example.com/v/master.m3u8", "https://other.example.com/clip/index.m3u8"),
            ranked.primary.map { it.url },
        )
        assertTrue(ranked.other.isEmpty())
    }

    // --- Trailers ---

    @Test
    fun `trailer, preview and teaser streams go to Other`() {
        val ranked =
            StreamCaptureRanker.rankAndPartition(
                listOf(
                    hls("https://cdn.example.com/trailers/movie/master.m3u8"),
                    hls("https://cdn.example.com/v/movie_preview.m3u8"),
                    hls("https://cdn.example.com/teaser-2/index.m3u8"),
                    hls("https://cdn.example.com/movie/master.m3u8?from=trailer"),
                    hls("https://cdn.example.com/previewer/master.m3u8"),
                ),
            )
        assertEquals(
            setOf(
                "https://cdn.example.com/movie/master.m3u8?from=trailer",
                "https://cdn.example.com/previewer/master.m3u8",
            ),
            ranked.primary.map { it.url }.toSet(),
        )
        assertEquals(3, ranked.other.size)
    }

    // --- DRM ---

    @Test
    fun `a DRM manifest is listed under Other and flagged`() {
        val facts =
            manifestFactsFrom(
                StreamClassification(
                    kind = StreamKind.DRM_PROTECTED,
                    finalUrl = "https://cdn.example.com/v/master.m3u8",
                    manifestText = "#EXTM3U\n#EXT-X-SESSION-KEY:METHOD=SAMPLE-AES,URI=\"skd://k\"",
                ),
            )!!
        assertTrue(facts.drm)
        assertEquals(StreamMediaKind.HLS, facts.kind)
        val drmRow = applyManifestFacts(hls("https://cdn.example.com/v/master.m3u8"), facts)
        val ranked = StreamCaptureRanker.rankAndPartition(listOf(drmRow))
        assertTrue(ranked.primary.isEmpty())
        assertEquals(listOf(drmRow.url), ranked.other.map { it.url })
        assertTrue(ranked.other.single().drm)

        val mpd =
            manifestFactsFrom(
                StreamClassification(
                    kind = StreamKind.DRM_PROTECTED,
                    finalUrl = "https://cdn.example.com/v/manifest.mpd",
                    manifestText = "<MPD><ContentProtection/></MPD>",
                ),
            )
        assertEquals(StreamMediaKind.DASH, mpd?.kind)
    }

    @Test
    fun `a master whose variant is DRM is DRM too`() {
        val masterRow =
            hls("https://cdn.example.com/v/master.m3u8")
                .copy(variantKeys = setOf("https://cdn.example.com/v/720/index.m3u8"))
        val variant = hls("https://cdn.example.com/v/720/index.m3u8").copy(drm = true)
        val ranked = StreamCaptureRanker.rankAndPartition(listOf(masterRow, variant))
        assertTrue(ranked.primary.isEmpty())
        assertEquals(listOf(masterRow.url), ranked.other.map { it.url })
        assertTrue(ranked.other.single().drm)
    }

    @Test
    fun `merging keeps the DRM flag and variant keys from either side`() {
        val ranked =
            StreamCaptureRanker.rankAndPartition(
                listOf(
                    hls("https://cdn.example.com/v/master.m3u8").copy(variantKeys = setOf("k1")),
                    hls("https://cdn.example.com/v/master.m3u8").copy(drm = true),
                ),
            )
        val row = ranked.other.single()
        assertTrue(row.drm)
        assertEquals(setOf("k1"), row.variantKeys)
    }

    @Test
    fun `a DRM capture is never enqueued`() {
        val downloader = RecordingDownloader()
        val task =
            enqueueCapturedStream(
                downloader = downloader,
                capture = hls("https://cdn.example.com/v/master.m3u8").copy(drm = true),
                basePreferences = DownloadUtil.DownloadPreferences.EMPTY,
            )
        assertNull(task)
        assertTrue(downloader.enqueued.isEmpty())
    }

    @Test
    fun `protected media request counts as DRM only after Play, a DRM manifest right away`() {
        val empty = RankedStreamBuckets(primary = emptyList(), other = emptyList())
        assertFalse(pageDrmSignal(protectedMediaRequested = true, playbackStarted = false, buckets = empty))
        assertTrue(pageDrmSignal(protectedMediaRequested = true, playbackStarted = true, buckets = empty))
        assertFalse(pageDrmSignal(protectedMediaRequested = false, playbackStarted = true, buckets = empty))
        val drmOther =
            empty.copy(other = listOf(hls("https://cdn.example.com/v/master.m3u8").copy(drm = true)))
        assertTrue(pageDrmSignal(protectedMediaRequested = false, playbackStarted = false, buckets = drmOther))
    }

    // --- Playback signal ---

    @Test
    fun `page signals parse only the exact markers`() {
        assertEquals(PageSignal.PLAYBACK, pageSignalOf(PLAYBACK_SIGNAL_TITLE))
        assertEquals(PageSignal.NEW_MEDIA, pageSignalOf(MEDIA_SIGNAL_TITLE))
        assertNull(pageSignalOf(null))
        assertNull(pageSignalOf(""))
        assertNull(pageSignalOf("sleeve:play"))
        assertNull(pageSignalOf("Movie night $PLAYBACK_SIGNAL_TITLE"))
        assertNull(pageSignalOf("Movie night"))
    }

    @Test
    fun `watch script writes the same markers the app reads`() {
        val escaped = { marker: String -> "\\u2063" + marker.removePrefix("\u2063") }
        assertTrue(BROWSER_PAGE_WATCH_JS.contains("'${escaped(PLAYBACK_SIGNAL_TITLE)}'"))
        assertTrue(BROWSER_PAGE_WATCH_JS.contains("'${escaped(MEDIA_SIGNAL_TITLE)}'"))
        assertTrue(BROWSER_PAGE_WATCH_JS.contains("window.__sleeveWatch"))
        assertTrue(BROWSER_PAGE_WATCH_JS.contains("sent >= 8"))
        assertFalse(BROWSER_PAGE_WATCH_JS.contains("http"))
    }

    @Test
    fun `the page reads signals before titles and probes manifests one at a time`() {
        val page =
            listOf("BrowserOfferState.kt", "SniffBrowserPage.kt").joinToString("\n") { name ->
                listOf("src/main/java/com/sleeve/app/ui/page/browser/$name")
                    .flatMap { listOf(java.io.File(it), java.io.File("app/$it")) }
                    .first { it.isFile }
                    .readText()
            }
        val title = page.substringAfter("override fun onReceivedTitle(").substringBefore("override fun ")
        assertTrue(title, title.indexOf("pageSignalOf(title)") in 0 until title.indexOf("freshPageTitle("))
        val probe = page.substringAfter("fun schedulePlayerProbe(").substringBefore("fun onPageSignal(")
        assertTrue(probe, probe.indexOf("BROWSER_PAGE_WATCH_JS") in 0 until probe.indexOf("BROWSER_PLAYER_PROBE_JS"))
        val manifests = page.substringAfter("fun probeManifests(").substringBefore("fun schedulePlayerProbe(")
        assertTrue(manifests, "manifestBudget.tryStart(gen" in manifests)
        assertTrue(manifests, "manifestProbeLock.withLock" in manifests)
        assertTrue(manifests, "Dispatchers.IO" in manifests)
        assertTrue(manifests, manifests.split("pageGeneration.get() != gen").size >= 3)
        val begin = page.substringAfter("fun beginPage(").substringBefore("fun onBrowserPageUrl(")
        assertTrue(begin, "pagePlaybackStarted = false" in begin)
        assertTrue(page, "drmDetected = pageDrm" in page && "drmDetected = drmDetected" !in page)
    }

    // --- Engines get the page's Referer and UA ---

    @Test
    fun `capture headers come from the task preferences and stay empty for plain links`() {
        val base = DownloadUtil.DownloadPreferences.EMPTY
        assertEquals(emptyMap<String, String>(), captureRequestHeaders(base.copy(userAgentString = "UA/1")))
        assertEquals(
            mapOf("Referer" to "https://movies.example/watch/9", "User-Agent" to "UA/1"),
            captureRequestHeaders(base.copy(referer = "https://movies.example/watch/9", userAgentString = "UA/1")),
        )
        assertEquals(
            mapOf("Referer" to "https://movies.example/watch/9"),
            captureRequestHeaders(base.copy(referer = "https://movies.example/watch/9")),
        )
    }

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
}
