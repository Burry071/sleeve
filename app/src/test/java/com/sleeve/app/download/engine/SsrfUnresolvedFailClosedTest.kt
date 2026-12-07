package com.sleeve.app.download.engine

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
                assertNull(DirectMedia.buildVideoInfoFromClassification(result, "t"))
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
        // Non-DNS probe failures are unchanged: the host resolved to a
        // validated public address, so yt-dlp fallback is the normal path.
        SsrfDns.withResolver(HostAddressResolver { listOf(publicIp) }) {
            val result =
                StreamClassifier.classify(
                    url = "https://refused.example:1/v.mp4",
                    connectTimeoutMs = 300,
                    readTimeoutMs = 300,
                )
            // Either refused or timed out depending on the sandbox, never a block.
            assertFalse(result.blockedBySsrf)
            assertNull(result.unresolvedHost)
            assertEquals(StreamKind.FALLBACK_YTDLP, result.kind)
        }
    }
}
