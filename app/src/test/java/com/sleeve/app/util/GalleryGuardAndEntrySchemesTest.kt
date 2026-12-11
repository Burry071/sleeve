package com.sleeve.app.util

import com.sleeve.app.download.engine.GuardProxy
import com.sleeve.app.download.engine.StreamClassifier
import com.sleeve.app.pythonbridge.galleryProxyFor
import java.io.File
import java.io.IOException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * gallery-dl gets the same DNS-pinning proxy as yt-dlp, and only an explicit
 * http(s) URL can start a task from an outside intent or a retry.
 */
class GalleryGuardAndEntrySchemesTest {
    // gallery-dl proxy choice

    @Test
    fun theGuardProxyIsUsedWhenTheUserHasNoProxy() {
        var forceIpv4Seen: Boolean? = null
        val proxy =
            galleryProxyFor(proxyEnabled = false, userProxyUrl = "", forceIpv4 = false) {
                forceIpv4Seen = it
                "http://any:secret@127.0.0.1:1"
            }
        assertEquals("http://any:secret@127.0.0.1:1", proxy)
        assertEquals(false, forceIpv4Seen)
    }

    @Test
    fun forceIpv4SelectsTheIpv4OnlyGuardUser() {
        val proxy =
            galleryProxyFor(proxyEnabled = false, userProxyUrl = "", forceIpv4 = true) {
                GuardProxy.url(ipv4Only = it)
            }
        assertTrue(proxy, proxy.startsWith("http://v4:") && "@127.0.0.1:" in proxy)
        val any =
            galleryProxyFor(proxyEnabled = false, userProxyUrl = "", forceIpv4 = false) {
                GuardProxy.url(ipv4Only = it)
            }
        assertTrue(any, any.startsWith("http://any:") && "@127.0.0.1:" in any)
    }

    @Test
    fun theUsersOwnProxyWinsAndTheGuardIsNotStarted() {
        val proxy =
            galleryProxyFor(
                proxyEnabled = true,
                userProxyUrl = "socks5://127.0.0.1:1080",
                forceIpv4 = true,
            ) {
                fail("the guard must not be asked for a URL when the user's proxy is set")
                ""
            }
        assertEquals("socks5://127.0.0.1:1080", proxy)
    }

    @Test
    fun aProxySettingWithNoUrlFallsBackToTheGuardNotToNoProxy() {
        for (blank in listOf("", "   ")) {
            val proxy =
                galleryProxyFor(proxyEnabled = true, userProxyUrl = blank, forceIpv4 = false) {
                    "guard"
                }
            assertEquals("guard", proxy)
        }
    }

    @Test
    fun aUrlLeftInSettingsDoesNotApplyWhileTheProxyIsOff() {
        val proxy =
            galleryProxyFor(
                proxyEnabled = false,
                userProxyUrl = "socks5://127.0.0.1:1080",
                forceIpv4 = false,
            ) {
                "guard"
            }
        assertEquals("guard", proxy)
    }

    @Test
    fun aGuardThatCannotListenRefusesTheRunInsteadOfLeavingItUnproxied() {
        try {
            galleryProxyFor(proxyEnabled = false, userProxyUrl = "", forceIpv4 = false) {
                throw IOException("no loopback listener")
            }
            fail("expected the failure to propagate")
        } catch (expected: IOException) {
            assertEquals("no loopback listener", expected.message)
        }
    }

    // Entry-boundary scheme gate

    @Test
    fun onlyExplicitHttpAndHttpsUrlsPassTheEntryGate() {
        for (url in
            listOf(
                "http://example.com/v",
                "https://example.com/v?x=1|2",
                "HTTPS://EXAMPLE.COM/V",
                "  https://example.com/v  ",
            )) {
            assertTrue(url, isHttpEntryUrl(url))
        }
    }

    @Test
    fun otherSchemesAndSchemelessInputAreRejectedAtTheEntryGate() {
        for (url in
            listOf(
                "ftp://example.com/a.mp4",
                "ftp://127.0.0.1/a.mp4",
                "file:///sdcard/a.mp4",
                "content://media/external/video/1",
                "//169.254.169.254/latest/meta-data/",
                "169.254.169.254/latest",
                "example.com/video",
                "httpss://example.com/video",
                "javascript:alert(1)",
                "ytsearch5:lofi beats",
                "",
                "   ",
            )) {
            assertFalse(url, isHttpEntryUrl(url))
        }
        assertFalse(isHttpEntryUrl(null))
    }

    @Test
    fun aLineBreakInsideAnEntryUrlIsRejectedSoNoSecondUrlRidesAlong() {
        // MainActivity splits the shared text on newlines after the gate, so the
        // gate itself must refuse a value that holds more than one line.
        for (url in
            listOf(
                "https://a.example/\nftp://x",
                "https://a.example/\nfile:///sdcard/a.mp4",
                "https://a.example/\r\nftp://x",
                "http://a.example/\rhttps://b.example/",
                "https://a.example/\n\nhttps://b.example/",
            )) {
            assertFalse(url.replace("\n", "\\n").replace("\r", "\\r"), isHttpEntryUrl(url))
            assertFalse(isHttpOrSearchEntryUrl(url))
        }
        // Surrounding whitespace is still just trimmed.
        assertTrue(isHttpEntryUrl("\n https://a.example/v \r\n"))
    }

    @Test
    fun aSearchPseudoUrlWithALineBreakIsRejectedToo() {
        assertTrue(isHttpOrSearchEntryUrl("ytsearch5:lofi beats"))
        for (url in listOf("ytsearch5:lofi\nftp://x", "ytmsearchall:a\r\nfile:///x")) {
            assertFalse(url.replace("\n", "\\n").replace("\r", "\\r"), isHttpOrSearchEntryUrl(url))
        }
    }

    @Test
    fun aRetriedTaskMayAlsoCarryASearchPseudoUrl() {
        for (url in
            listOf(
                "https://example.com/v",
                "ytsearch5:lofi beats",
                "ytmsearch10:lofi beats",
                "ytsearchall:lofi beats",
                "ytmsearchall:lofi beats",
            )) {
            assertTrue(url, isHttpOrSearchEntryUrl(url))
        }
        for (url in
            listOf(
                "ftp://example.com/a.mp4",
                "file:///sdcard/a.mp4",
                "//example.com/v",
                "ytsearch-1:x",
                "scsearch:x",
                "",
            )) {
            assertFalse(url, isHttpOrSearchEntryUrl(url))
        }
        assertFalse(isHttpOrSearchEntryUrl(null))
    }

    @Test
    fun theGateDoesNotChangeHowTheGuardRoutesAnything() {
        // Routing stays as it was: search URLs route, ftp does not, and the
        // search recognizer agrees with the routing regex.
        for (url in listOf("ytsearch5:x", "ytmsearchall:x", "ytsearchdate3:x")) {
            assertTrue(url, StreamClassifier.isSearchPseudoUrl(url))
            assertTrue(url, StreamClassifier.shouldRouteThroughGuard(url))
        }
        assertFalse(StreamClassifier.shouldRouteThroughGuard("ftp://example.com/a.mp4"))
        assertTrue(StreamClassifier.shouldRouteThroughGuard("//example.com/a.mp4"))
        assertTrue(StreamClassifier.shouldRouteThroughGuard("httpss://example.com/a.mp4"))
    }

    // Wiring that unit tests cannot reach without a device

    private fun source(relative: String): String {
        val roots = listOf("src/main/java/com/sleeve/app", "app/src/main/java/com/sleeve/app")
        return File(roots.map(::File).first { it.isDirectory }, relative).readText()
    }

    @Test
    fun everyExternalEntryPointAppliesTheGate() {
        for (file in listOf("MainActivity.kt", "QuickDownloadActivity.kt")) {
            val text = source(file)
            assertTrue(
                "$file must gate ACTION_VIEW data",
                Regex("""Intent\.ACTION_VIEW -> \{[^}]*isHttpEntryUrl\(it\)""", RegexOption.DOT_MATCHES_ALL)
                    .containsMatchIn(text),
            )
        }
        val page = source("ui/page/downloadv2/DownloadPageV2.kt")
        assertTrue(
            "RetryWithCookies must gate the replayed URL",
            Regex("""RetryWithCookies -> \{[^}]*isHttpOrSearchEntryUrl\(action\.url\)""", RegexOption.DOT_MATCHES_ALL)
                .containsMatchIn(page),
        )
    }

    @Test
    fun theViewIntentPathsCheckEachLineAndPassOnTheTrimmedUrl() {
        val main = source("MainActivity.kt")
        assertTrue(
            "MainActivity must re-check every split line",
            Regex("""split\("\\n"\)[^\n]*\n[^\n]*filter \{ it\.isNotBlank\(\) && isHttpEntryUrl\(it\) \}""")
                .containsMatchIn(main) ||
                "it.isNotBlank() && isHttpEntryUrl(it)" in main,
        )
        val quick = source("QuickDownloadActivity.kt")
        assertTrue(
            "QuickDownloadActivity must return the trimmed URL",
            "intent.dataString?.trim()?.takeIf { isHttpEntryUrl(it) }" in quick,
        )
    }

    @Test
    fun galleryResolveHandsThePythonEngineTheProxyAndMasksItsErrors() {
        val bridge = source("pythonbridge/GalleryBridge.kt")
        assertTrue(
            Regex("""callEngine\("gallery_resolve", url, cookiesFile, null, proxy\)""").containsMatchIn(bridge)
        )
        assertTrue("GuardProxy.redact(" in bridge)
        // The Python signature the call above depends on.
        val roots = listOf("src/main/python", "app/src/main/python")
        val python = File(roots.map(::File).first { it.isDirectory }, "sleeve_engine.py").readText()
        assertTrue(
            "def gallery_resolve(url, cookies_file=None, max_items=None, proxy_url=None):" in python
        )
    }
}
