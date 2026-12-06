package com.sleeve.app.download.engine

import java.net.InetAddress
import java.net.UnknownHostException
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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
    fun `dns failure fails closed`() {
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
