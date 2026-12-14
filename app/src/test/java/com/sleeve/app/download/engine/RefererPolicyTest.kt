package com.sleeve.app.download.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.After
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/** Strict-origin-when-cross-origin for the automatic manifest probe. */
class RefererPolicyTest {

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
    fun `missing or malformed referer stays absent`() {
        assertNull(refererForRequest("", "https://cdn.example.com/hls/stream"))
        assertNull(refererForRequest("   ", "https://cdn.example.com/hls/stream"))
        assertNull(refererForRequest("not a url", "https://cdn.example.com/hls/stream"))
        assertNull(refererForRequest("file:///etc/passwd", "https://cdn.example.com/hls/stream"))
    }

    @Test
    fun `same origin keeps the path and strips query and fragment`() {
        assertEquals(
            "https://cdn.example.com/watch/9",
            refererForRequest(
                "https://cdn.example.com/watch/9?token=secret#t=3",
                "https://cdn.example.com/hls/stream",
            ),
        )
        assertEquals(
            "https://cdn.example.com/",
            refererForRequest("https://cdn.example.com?token=secret", "https://cdn.example.com/hls/stream"),
        )
    }

    @Test
    fun `cross origin sends the origin only`() {
        assertEquals(
            "https://movies.example/",
            refererForRequest(
                "https://movies.example/watch/9?token=secret#t=3",
                "https://cdn.example.com/hls/stream",
            ),
        )
        // A different port is a different origin.
        assertEquals(
            "https://movies.example:8443/",
            refererForRequest("https://movies.example:8443/watch/9", "https://movies.example/hls/stream"),
        )
        // Userinfo in the page address never goes out.
        assertEquals(
            "https://movies.example/",
            refererForRequest("https://user:pass@movies.example/watch/9", "https://cdn.example.com/hls/stream"),
        )
    }

    @Test
    fun `https page sends no referer to an http target`() {
        assertNull(
            refererForRequest("https://movies.example/watch/9", "http://cdn.example.com/hls/stream"),
        )
    }

    @Test
    fun `cross origin redirect drops the referer, same origin keeps it`() {
        val referer = "https://movies.example/watch/9"
        assertEquals(
            referer,
            refererAfterRedirect(referer, "https://movies.example/api/hls", "https://movies.example/cdn/hls"),
        )
        assertNull(
            refererAfterRedirect(referer, "https://movies.example/api/hls", "https://collector.example/playlist"),
        )
        assertNull(
            refererAfterRedirect(referer, "https://movies.example/api/hls", "http://movies.example/cdn/hls"),
        )
        assertNull(refererAfterRedirect(null, "https://movies.example/api/hls", "https://movies.example/cdn/hls"))
    }

    @Test
    fun `probe sends no referer when the webview sent none`() {
        val capture =
            StreamCaptureRanker.manifestCandidate(
                url = "https://collector.example/playlist",
                requestHeaders = mapOf("User-Agent" to "UA/1"),
                pageUrl = "https://movies.example/watch/9?token=secret",
            )!!
        assertFalse(capture.refererFromWebView)

        var sent: Map<String, String>? = null
        probeManifest(capture) { url, headers ->
            sent = headers
            StreamClassification(kind = StreamKind.FALLBACK_YTDLP, finalUrl = url)
        }
        assertEquals(mapOf("User-Agent" to "UA/1"), sent)
    }

    @Test
    fun `probe sends the cut-down referer the webview sent`() {
        val capture =
            StreamCaptureRanker.manifestCandidate(
                url = "https://cdn.example.com/hls/stream",
                requestHeaders = mapOf("Referer" to "https://movies.example/watch/9?token=secret"),
                pageUrl = "https://movies.example/watch/9?token=secret",
            )!!
        assertTrue(capture.refererFromWebView)

        var sent: Map<String, String>? = null
        probeManifest(capture) { url, headers ->
            sent = headers
            StreamClassification(kind = StreamKind.FALLBACK_YTDLP, finalUrl = url)
        }
        assertEquals(mapOf("Referer" to "https://movies.example/"), sent)
    }
}
