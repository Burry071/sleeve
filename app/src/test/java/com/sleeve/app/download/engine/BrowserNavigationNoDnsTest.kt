package com.sleeve.app.download.engine

import java.net.UnknownHostException
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Browser navigation checks never resolve DNS (they run on the main thread); downloads stay fail-closed. */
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
                normalizeUserAddressInput("https://arrowtv.net/", resolveDns = false),
            )
            assertEquals("https://arrowtv.net", normalizeUserAddressInput("arrowtv.net", resolveDns = false))
            assertEquals(
                "https://duckduckgo.com/?q=youtube",
                normalizeUserAddressInput("youtube", resolveDns = false),
            )
            assertEquals(0, lookups.get())
        }
    }

    @Test
    fun `link clicks are not cancelled when dns cannot run on the main thread`() {
        withMainThreadDns { lookups ->
            assertTrue(isAllowedBrowserNavigationUrl("https://www.youtube.com/watch?v=dQw4w9WgXcQ", resolveDns = false))
            assertTrue(isAllowedBrowserNavigationUrl("https://duckduckgo.com/l/?uddg=https%3A%2F%2Fwww.youtube.com", resolveDns = false))
            assertEquals(0, lookups.get())
            // A page change seen on the main thread must still count as a new page.
            assertEquals(
                BrowserPageChange.NEW_PAGE,
                classifyBrowserPageChange("https://m.youtube.com/watch?v=a", "https://m.youtube.com/watch?v=b"),
            )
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

    @Test
    fun `subresource checks resolve on the request thread`() {
        // shouldInterceptRequest runs off the main thread, so this check keeps DNS.
        SsrfDns.withResolver(HostAddressResolver { listOf(java.net.InetAddress.getByName("93.184.216.34")) }) {
            assertTrue(isAllowedBrowserSubresourceUrl("https://arrowtv.net/style.css"))
        }
    }

    @Test
    fun `browser main thread callers never use the dns default`() {
        val root = java.io.File("src/main/java/com/sleeve/app")
        val files =
            root.resolve("ui/page/browser").walkTopDown().filter { it.isFile && it.extension == "kt" }.toList() +
                listOf(root.resolve("download/engine/BrowserCapture.kt"))
        val call = Regex("""(isAllowedBrowserNavigationUrl|normalizeUserAddressInput)\(([^()]*)\)""")
        val offenders = mutableListOf<String>()
        for (file in files) {
            file.readLines().forEachIndexed { i, line ->
                for (m in call.findAll(line)) {
                    if (line.trimStart().startsWith("import")) continue
                    // The address bar validates on Dispatchers.IO, the only place DNS may run.
                    if ("withContext(Dispatchers.IO)" in line) continue
                    if ("resolveDns" !in m.groupValues[2]) offenders += "${file.name}:${i + 1}"
                }
            }
        }
        assertEquals(emptyList<String>(), offenders)
    }
}
