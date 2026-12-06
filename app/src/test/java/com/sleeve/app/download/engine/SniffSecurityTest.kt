package com.sleeve.app.download.engine

import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.snapshots.SnapshotStateMap
import com.sleeve.app.download.DownloaderV2
import com.sleeve.app.download.Task
import com.sleeve.app.util.DownloadUtil
import kotlinx.serialization.json.Json
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class SniffSecurityTest {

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
    }

    @After
    fun tearDown() {
        SessionHeaderVault.clearForTest()
        SsrfDns.resolver = previousResolver
    }

    @Test
    fun `navigation url validator and address bar block dangerous schemes control chars and ssrf targets`() {
        val blockedInputs =
            listOf(
                "",
                "   ",
                "file:///etc/passwd",
                "content://com.sleeve.app.provider/secret",
                "intent://scan/#Intent;scheme=zxing;end",
                "javascript:alert(1)",
                "JAVASCRIPT:void(0)",
                "data:text/html,<script>alert(1)</script>",
                "blob:https://example.com/1234",
                "vbscript:msgbox(1)",
                "about:blank",
                "https://example.com/watch\r\nX-Injected: 1",
                "https://example.com/\u0000evil",
                "https://example.com/\u007fbad",
                "http://127.0.0.1/video.mp4",
                "http://10.0.0.1/internal.m3u8",
                "http://192.168.1.1/admin",
                "http://[::1]/loopback",
                "http://169.254.169.254/latest/meta-data/",
                "http://localhost:8080/api",
                "127.0.0.1",
                "10.0.0.1",
                "192.168.1.1",
                "[::1]",
                "169.254.169.254",
                "localhost",
            )
        for (input in blockedInputs) {
            assertFalse(
                "isAllowedBrowserNavigationUrl must reject: $input",
                isAllowedBrowserNavigationUrl(input),
            )
            assertNull(
                "normalizeUserAddressInput must reject: $input",
                normalizeUserAddressInput(input),
            )
        }
        assertFalse(isAllowedBrowserNavigationUrl(null))

        assertTrue(isAllowedBrowserNavigationUrl("https://example.com/watch?v=1"))
        assertTrue(isAllowedBrowserNavigationUrl("http://media.example.org:8080/live"))
        assertEquals(
            "https://example.com/watch?v=1",
            normalizeUserAddressInput("  https://example.com/watch?v=1  "),
        )
        assertEquals(
            "https://example.com",
            normalizeUserAddressInput("example.com"),
        )
        assertEquals(
            "https://vimeo.com/123456",
            normalizeUserAddressInput("vimeo.com/123456"),
        )
        assertEquals(
            "https://duckduckgo.com/?q=nature+documentary+4k",
            normalizeUserAddressInput("nature documentary 4k"),
        )
    }

    @Test
    fun `classifyInterceptedStream rejects private loopback and non-http urls`() {
        val unsafeUrls =
            listOf(
                "http://127.0.0.1/stream.m3u8",
                "http://10.0.0.5/video.mp4",
                "http://192.168.1.50/movie.mp4",
                "http://[::1]:8080/master.m3u8",
                "http://169.254.169.254/latest/video.mp4",
                "http://localhost/audio.m4a",
                "file:///sdcard/Download/video.mp4",
                "content://media/external/video/1",
                "javascript:fetch('/x.mp4')",
            )
        for (url in unsafeUrls) {
            assertNull(
                "classifyInterceptedStream must reject unsafe URL: $url",
                StreamCaptureRanker.classifyInterceptedStream(url),
            )
        }
    }

    @Test
    fun `sessionHeaderVault enforces origin binding sensitive allowlist eviction and bounded lru`() {
        assertEquals(
            "https://cdn.example.com:443",
            SessionHeaderVault.normalizeOrigin("HTTPS://CDN.Example.COM/hls/master.m3u8?x=1"),
        )
        assertEquals(
            "http://cdn.example.com:80",
            SessionHeaderVault.normalizeOrigin("http://cdn.example.com/video.mp4"),
        )
        assertEquals(
            "https://cdn.example.com:8443",
            SessionHeaderVault.normalizeOrigin("https://cdn.example.com:8443/video.mp4"),
        )
        assertNull(SessionHeaderVault.normalizeOrigin("file:///etc/passwd"))
        assertNull(SessionHeaderVault.normalizeOrigin("javascript:alert(1)"))

        assertTrue(
            SessionHeaderVault.sameOrigin(
                "https://cdn.example.com/a.m3u8",
                "https://CDN.EXAMPLE.COM:443/b.mp4",
            ),
        )
        assertFalse(
            SessionHeaderVault.sameOrigin(
                "https://cdn.example.com/a.m3u8",
                "http://cdn.example.com/a.m3u8",
            ),
        )
        assertFalse(
            SessionHeaderVault.sameOrigin(
                "https://cdn.example.com/a.m3u8",
                "https://cdn.example.com:8443/a.m3u8",
            ),
        )
        assertFalse(
            SessionHeaderVault.sameOrigin(
                "https://cdn.example.com/a.m3u8",
                "https://other.example.com/a.m3u8",
            ),
        )

        val taskId = "task-origin-test"
        SessionHeaderVault.put(
            taskId = taskId,
            origin = "https://cdn.example.com/hls/master.m3u8",
            headers =
                mapOf(
                    "cookie" to "session=abc123\r\nEvil: injected",
                    "Authorization" to "Bearer secret-token",
                    "Proxy-Authorization" to "Basic cHJveHk=",
                    "User-Agent" to "ShouldNotBeStored",
                    "X-Custom" to "Ignored",
                ),
        )
        assertTrue(SessionHeaderVault.contains(taskId))

        val sameOriginHeaders =
            SessionHeaderVault.headersForTarget(taskId, "https://cdn.example.com/hls/1080p.m3u8")
        assertEquals(
            mapOf(
                "Cookie" to "session=abc123Evil: injected",
                "Authorization" to "Bearer secret-token",
                "Proxy-Authorization" to "Basic cHJveHk=",
            ),
            sameOriginHeaders,
        )

        // Cross-origin host, scheme, port, subdomain, and SSRF targets must receive empty headers.
        assertTrue(
            SessionHeaderVault.headersForTarget(taskId, "https://evil.example.net/hls/1080p.m3u8")
                .isEmpty(),
        )
        assertTrue(
            SessionHeaderVault.headersForTarget(taskId, "http://cdn.example.com/hls/1080p.m3u8")
                .isEmpty(),
        )
        assertTrue(
            SessionHeaderVault.headersForTarget(
                taskId,
                "https://cdn.example.com:8443/hls/1080p.m3u8",
            ).isEmpty(),
        )
        assertTrue(
            SessionHeaderVault.headersForTarget(taskId, "https://sub.cdn.example.com/1080p.m3u8")
                .isEmpty(),
        )
        assertTrue(
            SessionHeaderVault.headersForTarget(taskId, "http://127.0.0.1/1080p.m3u8").isEmpty(),
        )

        // Cross-origin helper strips sensitive headers while keeping benign headers.
        val rawHeaders =
            mapOf(
                "Cookie" to "sid=topsecret",
                "authorization" to "Bearer jwt",
                "Proxy-Authorization" to "Basic xyz",
                "Referer" to "https://cdn.example.com/watch",
                "User-Agent" to "Mozilla/5.0",
            )
        val sameOriginStripped =
            SessionHeaderVault.stripSensitiveHeadersForCrossOrigin(
                sourceOrigin = "https://cdn.example.com",
                targetUrl = "https://cdn.example.com/video.mp4",
                headers = rawHeaders,
            )
        assertEquals(5, sameOriginStripped.size)
        val crossOriginStripped =
            SessionHeaderVault.stripSensitiveHeadersForCrossOrigin(
                sourceOrigin = "https://cdn.example.com",
                targetUrl = "https://other-cdn.example.org/video.mp4",
                headers = rawHeaders,
            )
        assertEquals(
            mapOf(
                "Referer" to "https://cdn.example.com/watch",
                "User-Agent" to "Mozilla/5.0",
            ),
            crossOriginStripped,
        )

        // Explicit eviction clears stored credentials immediately.
        SessionHeaderVault.evict(taskId)
        assertFalse(SessionHeaderVault.contains(taskId))
        assertTrue(
            SessionHeaderVault.headersForTarget(taskId, "https://cdn.example.com/hls/1080p.m3u8")
                .isEmpty(),
        )

        // Bounded LRU eviction caps entries at MAX_ENTRIES (64) and evicts least recently used.
        SessionHeaderVault.clearForTest()
        for (i in 0 until SessionHeaderVault.MAX_ENTRIES) {
            SessionHeaderVault.put(
                taskId = "lru-$i",
                origin = "https://cdn.example.com",
                headers = mapOf("Cookie" to "c=$i"),
            )
        }
        assertEquals(SessionHeaderVault.MAX_ENTRIES, SessionHeaderVault.size())
        // Touch lru-0 so it becomes most recently used; lru-1 is now the eldest entry.
        assertEquals(
            mapOf("Cookie" to "c=0"),
            SessionHeaderVault.headersForTarget("lru-0", "https://cdn.example.com/v.mp4"),
        )
        SessionHeaderVault.put(
            taskId = "lru-overflow",
            origin = "https://cdn.example.com",
            headers = mapOf("Cookie" to "c=overflow"),
        )
        assertEquals(SessionHeaderVault.MAX_ENTRIES, SessionHeaderVault.size())
        assertTrue(SessionHeaderVault.contains("lru-0"))
        assertFalse(SessionHeaderVault.contains("lru-1"))
        assertTrue(SessionHeaderVault.contains("lru-overflow"))
    }

    @Test
    fun `captured stream preferences and serialized task json never persist session secrets`() {
        val secretCookie = "SUPER_SECRET_SESSION_COOKIE_998877"
        val secretAuth = "Bearer TOP_SECRET_JWT_445566"
        val secretProxyAuth = "Basic PROXY_SECRET_PASS_112233"

        val mp4Capture =
            StreamCapture(
                url = "https://cdn.example.com/media/concert.mp4",
                mediaKind = StreamMediaKind.MP4,
                referer = "https://watch.example.com/concert",
                origin = "https://cdn.example.com:443",
                userAgent = "Mozilla/5.0 (Linux; Android)",
                label = "Concert Live",
            )
        val downloader = RecordingDownloader()
        val mp4Task =
            enqueueCapturedStream(
                downloader = downloader,
                capture = mp4Capture,
                sessionHeaders =
                    mapOf(
                        "Cookie" to secretCookie,
                        "Authorization" to secretAuth,
                        "Proxy-Authorization" to secretProxyAuth,
                    ),
                basePreferences = DownloadUtil.DownloadPreferences.EMPTY.copy(cookies = true),
            )
        assertNotNull(mp4Task)
        assertEquals(1, downloader.enqueued.size)
        assertFalse(mp4Task!!.preferences.cookies)
        assertTrue(mp4Task.preferences.galleryDirect)
        assertEquals("https://watch.example.com/concert", mp4Task.preferences.referer)
        assertEquals("Concert Live", mp4Task.preferences.newTitle)

        // HLS/DASH captures must keep galleryDirect = false so StreamClassifier runs DRM check.
        val hlsCapture =
            StreamCapture(
                url = "https://cdn.example.com/hls/master.m3u8",
                mediaKind = StreamMediaKind.HLS,
                referer = "https://watch.example.com/live",
                label = "Master HLS",
            )
        val hlsPrefs =
            buildCapturePreferences(
                capture = hlsCapture,
                basePreferences =
                    DownloadUtil.DownloadPreferences.EMPTY.copy(
                        cookies = true,
                        galleryDirect = true,
                    ),
            )
        assertFalse(hlsPrefs.cookies)
        assertFalse(hlsPrefs.galleryDirect)

        val json = Json { encodeDefaults = true }
        val prefsJson =
            json.encodeToString(
                DownloadUtil.DownloadPreferences.serializer(),
                mp4Task.preferences,
            )
        val taskJson = json.encodeToString(Task.serializer(), mp4Task)

        for (secret in listOf(secretCookie, secretAuth, secretProxyAuth)) {
            assertFalse("Secret leaked into DownloadPreferences JSON", secret in prefsJson)
            assertFalse("Secret leaked into Task JSON", secret in taskJson)
        }
        assertTrue(
            "In-memory vault must retain same-origin headers for active task",
            SessionHeaderVault.headersForTarget(mp4Task.id, mp4Capture.url)["Cookie"] ==
                secretCookie,
        )
        assertTrue(
            "In-memory vault must withhold headers for cross-origin targets",
            SessionHeaderVault.headersForTarget(mp4Task.id, "https://other.example.com/concert.mp4")
                .isEmpty(),
        )

        // Unsafe capture URL must be rejected before enqueueing or storing secrets.
        val unsafeTask =
            enqueueCapturedStream(
                downloader = downloader,
                capture = mp4Capture.copy(url = "http://127.0.0.1/secret.mp4"),
                sessionHeaders = mapOf("Cookie" to secretCookie),
                basePreferences = DownloadUtil.DownloadPreferences.EMPTY,
            )
        assertNull(unsafeTask)
        assertEquals(1, downloader.enqueued.size)
    }

    @Test
    fun `isAllowedBrowserSubresourceUrl allows public web blob data and about blank while blocking ssrf and dangerous schemes`() {
        val allowed =
            listOf(
                "https://cdn.example.com/video.m3u8",
                "http://example.org/img.png",
                "HTTPS://CDN.EXAMPLE.COM/asset.mp4?token=1",
                "blob:https://example.com/1234",
                "data:image/png;base64,abc",
                "about:blank",
                "ABOUT:BLANK",
            )
        for (url in allowed) {
            assertTrue(
                "isAllowedBrowserSubresourceUrl must allow: $url",
                isAllowedBrowserSubresourceUrl(url),
            )
        }

        val blocked =
            listOf(
                "",
                "   ",
                "http://127.0.0.1:8080/api",
                "https://127.0.0.1/secret",
                "https://[::1]/x",
                "http://192.168.1.1/admin",
                "http://169.254.169.254/latest/meta-data/",
                "http://10.0.0.1/x",
                "http://localhost/internal",
                "file:///etc/passwd",
                "content://media/external/1",
                "intent://scan",
                "javascript:alert(1)",
                "ftp://example.com/a",
                "https://cdn.example.com/v.mp4\r\nInjected: 1",
                "https://cdn.example.com/\u0000bad",
                "https://cdn.example.com/\u007fbad",
                "about:srcdoc",
            )
        for (url in blocked) {
            assertFalse(
                "isAllowedBrowserSubresourceUrl must reject: $url",
                isAllowedBrowserSubresourceUrl(url),
            )
        }
        assertFalse(isAllowedBrowserSubresourceUrl(null))

        // Consistent URL normalization key shared between ranker dedupe and in-memory auth cache.
        assertEquals(
            StreamCaptureRanker.normalizeUrlKey("https://cdn.example.com/v/master.m3u8?sig=1"),
            StreamCaptureRanker.normalizeUrlKey("HTTPS://CDN.EXAMPLE.COM:443/v/master.m3u8?sig=1#t=0"),
        )
    }

    @Test
    fun `formatBrowserDisplayHost shows clean domain host when unfocused`() {
        assertEquals(
            "w3schools.com",
            formatBrowserDisplayHost("https://www.w3schools.com/html/html5_video.asp?ref=1"),
        )
        assertEquals(
            "archive.org",
            formatBrowserDisplayHost("https://ARCHIVE.ORG/details/sample"),
        )
        assertEquals("", formatBrowserDisplayHost("   "))
    }

    @Test
    fun `shouldCollapseUrlBarOnBlur ignores initial inactive frame before focus is gained`() {
        val loadedUrl = "https://www.w3schools.com/html/html5_video.asp"
        // Initial mount fires Inactive before requestFocus() runs: must NOT collapse.
        assertFalse(
            com.sleeve.app.ui.page.browser.shouldCollapseUrlBarOnBlur(
                isFocused = false,
                hadFocus = false,
                currentPageUrl = loadedUrl,
            )
        )
        // While focused: must NOT collapse.
        assertFalse(
            com.sleeve.app.ui.page.browser.shouldCollapseUrlBarOnBlur(
                isFocused = true,
                hadFocus = true,
                currentPageUrl = loadedUrl,
            )
        )
        // Real blur after having focus on a loaded page: collapses cleanly to domain host.
        assertTrue(
            com.sleeve.app.ui.page.browser.shouldCollapseUrlBarOnBlur(
                isFocused = false,
                hadFocus = true,
                currentPageUrl = loadedUrl,
            )
        )
        // Empty landing page: stays editable even after blur.
        assertFalse(
            com.sleeve.app.ui.page.browser.shouldCollapseUrlBarOnBlur(
                isFocused = false,
                hadFocus = true,
                currentPageUrl = "",
            )
        )
    }

    @Test
    fun `nm3u8 buildHeaderArgs emits extra headers safely with crlf stripped`() {
        val args =
            Nm3u8TransferEngine.buildHeaderArgs(
                referer = "https://watch.example.com/v/1",
                userAgent = "Mozilla/5.0",
                extraHeaders =
                    linkedMapOf(
                        "Cookie" to "sid=123\r\nX-Injected: evil",
                        "Authorization\r\nBad" to "Bearer tok\nen",
                        "BlankVal" to "  \r\n  ",
                        "  " to "ignored",
                    ),
            )
        assertEquals(
            listOf(
                "--header",
                "Referer: https://watch.example.com/v/1",
                "--header",
                "User-Agent: Mozilla/5.0",
                "--header",
                "Cookie: sid=123X-Injected: evil",
                "--header",
                "AuthorizationBad: Bearer token",
            ),
            args,
        )
    }
}
