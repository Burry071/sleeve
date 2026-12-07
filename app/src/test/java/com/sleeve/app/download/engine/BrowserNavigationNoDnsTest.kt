package com.sleeve.app.download.engine

import java.net.UnknownHostException
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The in-app browser checks URLs on the main thread (address bar submit,
 * shouldOverrideUrlLoading, onPageStarted). Android refuses DNS lookups there,
 * so a browser check that resolves DNS sees every public hostname as
 * unresolved and blocks it. These tests make DNS fail the same way and pin
 * that browser navigation still works while downloads stay fail-closed.
 */
class BrowserNavigationNoDnsTest {

    /** Stands in for NetworkOnMainThreadException (an android.os class, absent on the JVM). */
    private class MainThreadDnsBlocked : RuntimeException("NetworkOnMainThreadException")

    private fun <T> withMainThreadDns(block: (AtomicInteger) -> T): T {
        val lookups = AtomicInteger(0)
        return SsrfDns.withResolver(
            HostAddressResolver {
                lookups.incrementAndGet()
                throw MainThreadDnsBlocked()
            },
        ) {
            block(lookups)
        }
    }

    @Test
    fun `address bar accepts public urls and searches when dns cannot run on the main thread`() {
        withMainThreadDns { lookups ->
            assertEquals(
                "https://arrowtv.net/",
                normalizeUserAddressInput("https://arrowtv.net/"),
            )
            assertEquals("https://arrowtv.net", normalizeUserAddressInput("arrowtv.net"))
            assertEquals(
                "https://duckduckgo.com/?q=youtube",
                normalizeUserAddressInput("youtube"),
            )
            assertEquals(0, lookups.get())
        }
    }

    @Test
    fun `link clicks are not cancelled when dns cannot run on the main thread`() {
        withMainThreadDns { lookups ->
            assertTrue(isAllowedBrowserNavigationUrl("https://www.youtube.com/watch?v=dQw4w9WgXcQ"))
            assertTrue(isAllowedBrowserNavigationUrl("https://duckduckgo.com/l/?uddg=https%3A%2F%2Fwww.youtube.com"))
            assertTrue(isAllowedBrowserSubresourceUrl("https://arrowtv.net/style.css"))
            assertEquals(0, lookups.get())
        }
    }

    @Test
    fun `browser checks still reject private loopback and dangerous urls without dns`() {
        withMainThreadDns {
            val blocked =
                listOf(
                    "http://127.0.0.1/",
                    "http://10.0.0.1/",
                    "http://192.168.1.1/admin",
                    "http://169.254.169.254/latest/meta-data/",
                    "http://100.64.0.1/",
                    "http://[::1]/",
                    "http://localhost:8080/",
                    "http://router.local/",
                    "http://intranet/",
                    "http://user@example.com/",
                    "file:///etc/passwd",
                    "intent://scan/#Intent;scheme=zxing;end",
                    "javascript:alert(1)",
                )
            for (url in blocked) {
                assertFalse("browser navigation must reject: $url", isAllowedBrowserNavigationUrl(url))
                assertNull("address bar must reject: $url", normalizeUserAddressInput(url))
            }
        }
    }

    @Test
    fun `download guard still fails closed when dns fails`() {
        SsrfDns.withResolver(HostAddressResolver { throw UnknownHostException("nxdomain") }) {
            assertFalse(isSafeRemoteUrl("https://arrowtv.net/"))
            assertEquals(
                RemoteUrlVerdict.UNRESOLVED,
                evaluateRemoteUrl("https://arrowtv.net/"),
            )
        }
        withFakeDns("evil.example" to listOf("127.0.0.1")) {
            assertFalse(isSafeRemoteUrl("https://evil.example/"))
            assertEquals(RemoteUrlVerdict.UNSAFE, evaluateRemoteUrl("https://evil.example/"))
        }
    }

    private fun withFakeDns(vararg answers: Pair<String, List<String>>, block: () -> Unit) {
        val table = answers.toMap()
        SsrfDns.withResolver(
            HostAddressResolver { host ->
                table[host]?.map { java.net.InetAddress.getByName(it) }
                    ?: throw UnknownHostException(host)
            },
        ) {
            block()
        }
    }
}
