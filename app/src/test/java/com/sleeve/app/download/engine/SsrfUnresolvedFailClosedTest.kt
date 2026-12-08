package com.sleeve.app.download.engine

import com.sleeve.app.download.model.DownloadPreferencesFactory
import java.net.InetAddress
import java.net.ServerSocket
import java.net.UnknownHostException
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * A DNS failure anywhere in the guard must stop the download as a retryable
 * "Unable to resolve host" error. It must never fall back to yt-dlp, which
 * resolves the name again with no address pin (an attacker's DNS can drop the
 * guard's lookup and answer 127.0.0.1 to yt-dlp), and it must never be
 * reported as an SSRF block (a DNS blip is not an attack).
 */
class SsrfUnresolvedFailClosedTest {

    private val publicIp = InetAddress.getByName("93.184.216.34")

    /** Public on the first lookup, then the resolver "drops" every later one. */
    private fun publicThenDrop(): Pair<HostAddressResolver, AtomicInteger> {
        val lookups = AtomicInteger(0)
        val resolver =
            HostAddressResolver {
                if (lookups.getAndIncrement() == 0) listOf(publicIp)
                else throw UnknownHostException("dropped")
            }
        return resolver to lookups
    }

    private fun redirectServer(location: String): ServerSocket {
        val server = ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"))
        Thread {
                while (!server.isClosed) {
                    try {
                        server.accept().use { socket ->
                            val reader = socket.getInputStream().bufferedReader(Charsets.US_ASCII)
                            while (true) {
                                val line = reader.readLine() ?: break
                                if (line.isEmpty()) break
                            }
                            socket.getOutputStream().write(
                                ("HTTP/1.1 302 Found\r\nLocation: $location\r\n" +
                                        "Content-Length: 0\r\nConnection: close\r\n\r\n")
                                    .toByteArray(Charsets.US_ASCII)
                            )
                            socket.getOutputStream().flush()
                        }
                    } catch (_: Exception) {
                        // server closed
                    }
                }
            }
            .apply {
                isDaemon = true
                start()
            }
        return server
    }

    @Test
    fun `classify connect-time dns miss after a public precheck stops as unresolved`() {
        // Pre-check sees a public answer; the probe's own lookup is dropped.
        val (resolver, _) = publicThenDrop()
        SsrfDns.withResolver(resolver) {
            val result = StreamClassifier.classify("https://flip.example:9/v.mp4")
            assertEquals("flip.example", result.unresolvedHost)
            assertFalse(result.blockedBySsrf)
        }
    }

    @Test
    fun `classify redirect to an unresolvable host stops as unresolved for that host`() {
        val server = redirectServer("http://redirect.example/x.mp4")
        try {
            SsrfDns.withResolver(HostAddressResolver { throw UnknownHostException("nxdomain") }) {
                val result =
                    StreamClassifier.classify(
                        url = "http://127.0.0.1:${server.localPort}/start",
                        isAllowedInitialUrl = { true },
                        enforceSsrfDnsOnConnect = false,
                    )
                assertEquals("redirect.example", result.unresolvedHost)
                assertFalse(result.blockedBySsrf)
                assertEquals(
                    DirectMedia.DirectInfoResult.Unresolved("redirect.example"),
                    DirectMedia.buildVideoInfoFromClassification(result, "t"),
                )
            }
        } finally {
            server.close()
        }
    }

    @Test
    fun `classify redirect to a private answer is still an ssrf block`() {
        val server = redirectServer("http://rebind.example/x.mp4")
        try {
            SsrfDns.withResolver(HostAddressResolver { listOf(InetAddress.getByName("10.0.0.5")) }) {
                val result =
                    StreamClassifier.classify(
                        url = "http://127.0.0.1:${server.localPort}/start",
                        isAllowedInitialUrl = { true },
                        enforceSsrfDnsOnConnect = false,
                    )
                assertTrue(result.blockedBySsrf)
                assertNull(result.unresolvedHost)
            }
        } finally {
            server.close()
        }
    }

    @Test
    fun `direct lane connect-time dns miss is unresolved not unknown size`() {
        // Used to return 0 (size unknown) and carry on to a transfer.
        val (resolver, _) = publicThenDrop()
        SsrfDns.withResolver(resolver) {
            assertEquals(
                DirectMedia.DirectInfoResult.Unresolved("flip.example"),
                DirectMedia.resolveDirectVideoInfo("https://flip.example:9/v.mp4", "v"),
            )
        }
    }

    @Test
    fun `direct lane names the redirect hop that failed to resolve`() {
        val server = redirectServer("http://redirect.example/x.mp4")
        try {
            SsrfDns.withResolver(HostAddressResolver { throw UnknownHostException("nxdomain") }) {
                val result =
                    DirectMedia.resolveDirectVideoInfo(
                        url = "http://127.0.0.1:${server.localPort}/start.mp4",
                        title = "v",
                        isAllowedInitialUrl = { true },
                        enforceSsrfDnsOnConnect = false,
                    )
                // The origin resolved fine; the error must blame the hop that did not.
                assertEquals(DirectMedia.DirectInfoResult.Unresolved("redirect.example"), result)
            }
        } finally {
            server.close()
        }
    }

    @Test
    fun `dns failure detection is by type through wrapping and never matches an ssrf block`() {
        val miss = UnknownHostException("nxdomain")
        val wrapped = java.io.IOException("Failed to connect", UnknownHostException("x").initCause(miss))
        assertTrue(isDnsFailureException(miss))
        assertTrue(isDnsFailureException(wrapped))
        assertFalse(isDnsFailureException(SsrfBlockedException("evil.example")))
        assertFalse(isDnsFailureException(java.net.SocketTimeoutException("slow")))
        assertFalse(isDnsFailureException(null))
    }

    @Test
    fun `slow hosts and refused connections still fall back to yt-dlp`() {
        // The host resolved to a validated public address, so slow sites
        // (archive.org) keep the yt-dlp fallback, but yt-dlp only gets to
        // reach it through the guard proxy.
        val url = "https://refused.example:1/v.mp4"
        SsrfDns.withResolver(HostAddressResolver { listOf(publicIp) }) {
            val result =
                StreamClassifier.classify(
                    url = url,
                    connectTimeoutMs = 300,
                    readTimeoutMs = 300,
                )
            // Either refused or timed out depending on the sandbox, never a block.
            assertFalse(result.blockedBySsrf)
            assertNull(result.unresolvedHost)
            assertEquals(StreamKind.FALLBACK_YTDLP, result.kind)
        }
        val command =
            YtDlpExtractor.buildVideoInfoRequest(
                    url = url,
                    clients = null,
                    playlistIndex = null,
                    preferences = DownloadPreferencesFactory.EMPTY,
                    customUserAgentEnabled = false,
                )
                .buildCommand()
        val proxy = command[command.indexOf("--proxy") + 1]
        assertTrue(proxy, proxy.startsWith("http://any:") && "@127.0.0.1:" in proxy)
        // The attacker's DNS now answers loopback for yt-dlp's lookup: the
        // proxy does that lookup instead and refuses to connect.
        SsrfDns.withResolver(HostAddressResolver { listOf(InetAddress.getByName("127.0.0.1")) }) {
            ProxyClient(proxy).use { client ->
                assertEquals(
                    "HTTP/1.1 403 Blocked unsafe address",
                    client.send("CONNECT refused.example:1 HTTP/1.1"),
                )
            }
        }
    }

    @Test
    fun `a refusal from the direct info builder is typed so the worker never runs yt-dlp`() {
        val blocked = StreamClassification(StreamKind.FALLBACK_YTDLP, "https://x.example/a", blockedBySsrf = true)
        assertEquals(
            DirectMedia.DirectInfoResult.Blocked,
            DirectMedia.buildVideoInfoFromClassification(blocked, "t"),
        )
        // The manifest host was public for the probe and is private now.
        SsrfDns.withResolver(HostAddressResolver { listOf(InetAddress.getByName("192.168.1.10")) }) {
            assertEquals(
                DirectMedia.DirectInfoResult.Blocked,
                DirectMedia.buildVideoInfoFromClassification(
                    StreamClassification(StreamKind.HLS_MANIFEST, "https://flip.example/live.m3u8"),
                    "t",
                ),
            )
        }
        // The progressive host stopped resolving between probe and build.
        SsrfDns.withResolver(HostAddressResolver { throw UnknownHostException("dropped") }) {
            assertEquals(
                DirectMedia.DirectInfoResult.Unresolved("gone.example"),
                DirectMedia.buildVideoInfoFromClassification(
                    StreamClassification(
                        StreamKind.DIRECT_PROGRESSIVE,
                        "https://gone.example/v.mp4",
                        contentType = "video/mp4",
                        contentLength = 10L,
                    ),
                    "t",
                ),
            )
        }
        // Only "not a direct stream" may go on to yt-dlp.
        assertNull(
            DirectMedia.buildVideoInfoFromClassification(
                StreamClassification(StreamKind.FALLBACK_YTDLP, "https://x.example/page"),
                "t",
            )
        )
    }

    @Test
    fun `ghost and n_m3u8dl-re end the ladder on an unsafe media url`() {
        assertTrue(unsafeUrlRefusal("http://127.0.0.1/a.mp4") is GhostSsrfBlockedException)
        assertTrue(unsafeUrlRefusal("https://[::1]/live.m3u8") is GhostSsrfBlockedException)
        SsrfDns.withResolver(HostAddressResolver { throw UnknownHostException("nxdomain") }) {
            val refusal = unsafeUrlRefusal("https://cdn.example/a.mp4")
            assertTrue(refusal is GhostUnresolvedHostException)
            assertEquals("Unable to resolve host \"cdn.example\"", refusal?.message)
        }
        SsrfDns.withResolver(HostAddressResolver { listOf(publicIp) }) {
            assertNull(unsafeUrlRefusal("https://cdn.example/a.mp4"))
        }
    }

    @Test
    fun `classify names the redirect hop that was blocked`() {
        val server = redirectServer("http://rebind.example/x.mp4")
        try {
            SsrfDns.withResolver(HostAddressResolver { listOf(InetAddress.getByName("10.0.0.5")) }) {
                val result =
                    StreamClassifier.classify(
                        url = "http://127.0.0.1:${server.localPort}/start",
                        isAllowedInitialUrl = { true },
                        enforceSsrfDnsOnConnect = false,
                    )
                assertTrue(result.blockedBySsrf)
                assertEquals("http://rebind.example/x.mp4", result.finalUrl)
            }
        } finally {
            server.close()
        }
    }
}
