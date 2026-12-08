package com.sleeve.app.download.engine

import java.net.InetAddress
import java.net.UnknownHostException
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * SSRF guard must validate resolved addresses, not only hostname text, and must
 * fail closed when DNS returns a private/loopback/metadata address or flips
 * between check and connect (rebinding).
 */
class SsrfDnsGuardTest {

    @Test
    fun `hostname resolving only to loopback is blocked`() {
        withFakeDns("evil.example" to listOf("127.0.0.1")) {
            assertFalse(isSafeRemoteUrl("https://evil.example/a.mp4"))
        }
    }

    @Test
    fun `hostname resolving to private cgnat or metadata is blocked`() {
        val cases =
            listOf(
                "10.0.0.5",
                "172.16.9.1",
                "192.168.0.2",
                "100.64.0.1",
                "169.254.169.254",
                "0.0.0.0",
            )
        for (ip in cases) {
            withFakeDns("pivot.example" to listOf(ip)) {
                assertFalse(
                    "Expected DNS to $ip to be blocked",
                    isSafeRemoteUrl("https://pivot.example/x"),
                )
            }
        }
    }

    @Test
    fun `ipv6 edge ranges agree with the python pin`() {
        // Same table as test_ipv6_edge_ranges_agree_with_kotlin in scripts/test_sleeve_engine.py.
        val blocked =
            listOf(
                "fec0::1", // site-local
                "::ffff:0:7f00:1", // IPv4-translated loopback
                "::ffff:0:a00:1", // IPv4-translated 10.0.0.1
                "2001:0:4136:e378:8000:63bf:3fff:fdd2", // Teredo
                "2001::1", // Teredo prefix
                "::ffff:0:808:808", // IPv4-translated, even when public
            )
        val allowed = listOf("2606:4700:4700::1111", "2a00:1450:4001::200e")
        for (ip in blocked) {
            assertFalse(ip, isSafeInetAddress(InetAddress.getByName(ip)))
            assertFalse(ip, isSafeRemoteUrl("https://[$ip]/a.mp4"))
        }
        for (ip in allowed) {
            assertTrue(ip, isSafeInetAddress(InetAddress.getByName(ip)))
            assertTrue(ip, isSafeRemoteUrl("https://[$ip]/a.mp4"))
        }
    }

    @Test
    fun `hostname resolving to ipv6 unique-local or link-local is blocked`() {
        withFakeDns("v6.example" to listOf("fd12:3456:789a::1")) {
            assertFalse(isSafeRemoteUrl("https://v6.example/a.mp4"))
        }
        withFakeDns("ll.example" to listOf("fe80::1")) {
            assertFalse(isSafeRemoteUrl("http://ll.example/a.mp4"))
        }
        withFakeDns("loop6.example" to listOf("::1")) {
            assertFalse(isSafeRemoteUrl("https://loop6.example/a.mp4"))
        }
    }

    @Test
    fun `hostname with any private address among public ones is blocked`() {
        withFakeDns("mixed.example" to listOf("1.1.1.1", "10.1.2.3")) {
            assertFalse(isSafeRemoteUrl("https://mixed.example/a.mp4"))
        }
    }

    @Test
    fun `hostname resolving only to public addresses is allowed`() {
        withFakeDns("cdn.example" to listOf("93.184.216.34", "1.0.0.1")) {
            assertTrue(isSafeRemoteUrl("https://cdn.example/a/clip.mp4"))
        }
        withFakeDns("example.com" to listOf("93.184.216.34")) {
            assertTrue(isSafeRemoteUrl("http://example.com:8080/video.mp4"))
        }
    }

    @Test
    fun `dns failure is never treated as safe by the strict check`() {
        SsrfDns.withResolver(
            HostAddressResolver { throw UnknownHostException("nxdomain") },
        ) {
            assertFalse(isSafeRemoteUrl("https://missing.example/a.mp4"))
        }
    }

    @Test
    fun `empty dns answer fails closed`() {
        withFakeDns("empty.example" to emptyList()) {
            assertFalse(isSafeRemoteUrl("https://empty.example/a.mp4"))
        }
    }

    @Test
    fun `literal public ips still skip dns`() {
        val lookups = AtomicInteger(0)
        SsrfDns.withResolver(
            HostAddressResolver {
                lookups.incrementAndGet()
                error("DNS must not run for IP literals")
            },
        ) {
            assertTrue(isSafeRemoteUrl("https://1.1.1.1/a.mp4"))
            assertTrue(isSafeRemoteUrl("https://[2606:4700:4700::1111]/a.mp4"))
            assertFalse(isSafeRemoteUrl("https://127.0.0.1/a.mp4"))
            assertFalse(isSafeRemoteUrl("https://[::1]/a.mp4"))
        }
        assertEquals(0, lookups.get())
    }

    @Test
    fun `ssrf filtering dns rejects rebinding to private address on connect lookup`() {
        val answers =
            ArrayDeque(
                listOf(
                    listOf(inet("1.1.1.1")), // first check looks public
                    listOf(inet("127.0.0.1")), // connect-time lookup rebinds
                ),
            )
        SsrfDns.withResolver(
            HostAddressResolver {
                answers.removeFirstOrNull()
                    ?: error("unexpected extra DNS lookup")
            },
        ) {
            assertTrue("pre-check should pass on public answer", isSafeRemoteUrl("https://rebind.example/a"))
            try {
                SsrfFilteringDns.lookup("rebind.example")
                fail("expected UnknownHostException after rebind to loopback")
            } catch (expected: UnknownHostException) {
                assertTrue(expected.message!!.contains("rebind.example"))
            }
        }
    }

    @Test
    fun `ssrf filtering dns returns only when every address is public`() {
        withFakeDns("ok.example" to listOf("8.8.8.8", "1.1.1.1")) {
            val addrs = SsrfFilteringDns.lookup("ok.example")
            assertEquals(2, addrs.size)
            assertTrue(addrs.all { isSafeInetAddress(it) })
        }
    }

    @Test
    fun `kotlin function references are not reliable identity for production guard detection`() {
        // Documents why probe selection must not use `=== ::isSafeRemoteUrl`.
        val first = ::isSafeRemoteUrl
        val second = ::isSafeRemoteUrl
        assertFalse(
            "Expected distinct ::isSafeRemoteUrl instances on Kotlin 2.0.20; " +
                "if this ever becomes true, keep an explicit enforce flag anyway",
            first === second,
        )
    }

    @Test
    fun `isSsrfBlockedException matches the typed exception through wrapping`() {
        val root = SsrfBlockedException("evil.example")
        val wrapped = UnknownHostException("evil.example").initCause(root) as UnknownHostException
        val ioWrapped = java.io.IOException("Failed to connect", wrapped)
        val suppressed = java.io.IOException("all routes failed").apply { addSuppressed(wrapped) }
        assertTrue(isSsrfBlockedException(root))
        assertTrue(isSsrfBlockedException(wrapped))
        assertTrue(isSsrfBlockedException(ioWrapped))
        assertTrue(isSsrfBlockedException(suppressed))
        assertFalse(isSsrfBlockedException(UnknownHostException("nxdomain")))
        assertFalse(isSsrfBlockedException(null))
    }

    @Test
    fun `message text alone is not treated as an ssrf block`() {
        // A server- or resolver-supplied message must not be able to fake (or
        // hide) a block; only the type counts.
        assertFalse(isSsrfBlockedException(UnknownHostException("SSRF blocked host: evil.example")))
    }

    @Test
    fun `cyclic cause chains terminate`() {
        val a = java.io.IOException("a")
        val b = java.io.IOException("b", a)
        a.initCause(b)
        assertFalse(isSsrfBlockedException(a))
    }

    @Test
    fun `production probe client carries the ssrf filtering dns`() {
        // Regression for the identity bug: the enforce path must select the
        // client whose Dns is the filter, independent of any lambda identity.
        assertSame(SsrfFilteringDns, probeHttpClient(enforceSsrfDnsOnConnect = true).dns)
        assertSame(ssrfSafeHttpClient, probeHttpClient(enforceSsrfDnsOnConnect = true))
        assertNotSame(SsrfFilteringDns, probeHttpClient(enforceSsrfDnsOnConnect = false).dns)
        assertFalse(ssrfSafeHttpClient.followRedirects)
        assertFalse(ssrfSafeHttpClient.followSslRedirects)
    }

    @Test
    fun `real okhttp call surfaces a rebind as a detectable ssrf block`() {
        // Goes through OkHttp's own call/route machinery so any wrapping it
        // applies to Dns failures is exercised, not simulated.
        withFakeDns("rebind.example" to listOf("127.0.0.1")) {
            val request = okhttp3.Request.Builder().url("http://rebind.example:9/").head().build()
            try {
                ssrfSafeHttpClient.newCall(request).execute().close()
                fail("expected the connect-time filter to refuse 127.0.0.1")
            } catch (e: java.io.IOException) {
                assertTrue("unexpected: $e", isSsrfBlockedException(e))
            }
        }
    }

    @Test
    fun `real okhttp call reports a dns miss as a network error not a block`() {
        SsrfDns.withResolver(HostAddressResolver { throw UnknownHostException("nxdomain") }) {
            val request = okhttp3.Request.Builder().url("http://missing.example:9/").head().build()
            try {
                ssrfSafeHttpClient.newCall(request).execute().close()
                fail("expected a DNS failure")
            } catch (e: java.io.IOException) {
                assertFalse("dns miss must not look like ssrf: $e", isSsrfBlockedException(e))
            }
        }
    }

    @Test
    fun `filtering dns treats an empty answer as unresolved not blocked`() {
        withFakeDns("empty.example" to emptyList()) {
            try {
                SsrfFilteringDns.lookup("empty.example")
                fail("expected UnknownHostException")
            } catch (e: UnknownHostException) {
                assertFalse(e is SsrfBlockedException)
            }
        }
    }

    @Test
    fun `evaluateRemoteUrl separates unresolved from unsafe`() {
        SsrfDns.withResolver(HostAddressResolver { throw UnknownHostException("nxdomain") }) {
            assertEquals(RemoteUrlVerdict.UNRESOLVED, evaluateRemoteUrl("https://missing.example/a.mp4"))
            // Text-level rejections never need DNS and stay UNSAFE.
            assertEquals(RemoteUrlVerdict.UNSAFE, evaluateRemoteUrl("http://127.0.0.1/a"))
            assertEquals(RemoteUrlVerdict.UNSAFE, evaluateRemoteUrl("http://localhost/a"))
        }
        withFakeDns("empty.example" to emptyList()) {
            assertEquals(RemoteUrlVerdict.UNRESOLVED, evaluateRemoteUrl("https://empty.example/a"))
        }
        withFakeDns("evil.example" to listOf("10.0.0.1")) {
            assertEquals(RemoteUrlVerdict.UNSAFE, evaluateRemoteUrl("https://evil.example/a"))
        }
        withFakeDns("cdn.example" to listOf("93.184.216.34")) {
            assertEquals(RemoteUrlVerdict.SAFE, evaluateRemoteUrl("https://cdn.example/a"))
        }
    }

    @Test
    fun `classify stops on a dns failure as unresolved not ssrf and not a yt-dlp fallback`() {
        SsrfDns.withResolver(HostAddressResolver { throw UnknownHostException("nxdomain") }) {
            val result = StreamClassifier.classify("https://missing.example/stream.m3u8")
            assertFalse("a DNS blip is not a security block", result.blockedBySsrf)
            assertEquals("missing.example", result.unresolvedHost)
            // A typed refusal, never null: null is what sends the worker to yt-dlp.
            assertEquals(
                DirectMedia.DirectInfoResult.Unresolved("missing.example"),
                DirectMedia.buildVideoInfoFromClassification(result, "t"),
            )
        }
    }

    @Test
    fun `classify blocks a private answer with a single dns lookup`() {
        val lookups = AtomicInteger(0)
        SsrfDns.withResolver(
            HostAddressResolver {
                // A second lookup answering public must never clear the block.
                if (lookups.getAndIncrement() == 0) listOf(inet("10.0.0.9"))
                else listOf(inet("93.184.216.34"))
            },
        ) {
            val result = StreamClassifier.classify("https://pivot.example/stream.m3u8")
            assertTrue(result.blockedBySsrf)
        }
        assertEquals(1, lookups.get())
    }

    @Test
    fun `direct lane reports dns failure as unresolved and private answers as blocked`() {
        SsrfDns.withResolver(HostAddressResolver { throw UnknownHostException("nxdomain") }) {
            assertEquals(
                DirectMedia.UNRESOLVED_HOST_LENGTH,
                DirectMedia.fetchContentLength("https://missing.example/a.mp4"),
            )
            val result = DirectMedia.resolveDirectVideoInfo("https://missing.example/a.mp4", "a")
            assertEquals(DirectMedia.DirectInfoResult.Unresolved("missing.example"), result)
            assertEquals(null, DirectMedia.buildDirectVideoInfo("https://missing.example/a.mp4", "a"))
        }
        withFakeDns("evil.example" to listOf("127.0.0.1")) {
            assertEquals(
                DirectMedia.DirectInfoResult.Blocked,
                DirectMedia.resolveDirectVideoInfo("https://evil.example/a.mp4", "a"),
            )
        }
    }

    @Test
    fun `redirect resolution accepts pipes that URI rejects`() {
        assertEquals(
            "https://cdn.example/v/a.mp4?sig=a|b",
            resolveHttpRedirect("https://origin.example/x", "https://cdn.example/v/a.mp4?sig=a|b"),
        )
        assertEquals(
            "https://origin.example/v/b.mp4?t=1|2",
            resolveHttpRedirect("https://origin.example/v/a.mp4", "b.mp4?t=1|2"),
        )
    }

    @Test
    fun `default fetchContentLength fail-closes when dns rebinds to loopback`() {
        val lookups = AtomicInteger(0)
        SsrfDns.withResolver(
            HostAddressResolver {
                if (lookups.getAndIncrement() == 0) listOf(inet("1.1.1.1"))
                else listOf(inet("127.0.0.1"))
            },
        ) {
            assertEquals(
                DirectMedia.BLOCKED_REDIRECT_LENGTH,
                DirectMedia.fetchContentLength("https://rebind.example/a.mp4"),
            )
        }
    }

    @Test
    fun `default StreamClassifier classify marks dns rebind as blockedBySsrf`() {
        val lookups = AtomicInteger(0)
        SsrfDns.withResolver(
            HostAddressResolver {
                if (lookups.getAndIncrement() == 0) listOf(inet("1.1.1.1"))
                else listOf(inet("127.0.0.1"))
            },
        ) {
            val result = StreamClassifier.classify("https://rebind.example/stream.m3u8")
            assertTrue(result.blockedBySsrf)
            assertEquals(StreamKind.FALLBACK_YTDLP, result.kind)
        }
    }

    private fun withFakeDns(vararg mappings: Pair<String, List<String>>, block: () -> Unit) {
        val map = mappings.toMap()
        SsrfDns.withResolver(
            HostAddressResolver { host ->
                val ips =
                    map[host] ?: throw UnknownHostException("no fake DNS for $host")
                ips.map { inet(it) }
            },
            block,
        )
    }

    private fun inet(ip: String): InetAddress = InetAddress.getByName(ip)
}
