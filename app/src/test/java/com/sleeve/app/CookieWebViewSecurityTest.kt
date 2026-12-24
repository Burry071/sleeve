package com.sleeve.app

import com.sleeve.app.ui.page.settings.network.isAllowedWebViewHost
import com.sleeve.app.ui.page.settings.network.isValidCookieProfileUrl
import com.sleeve.app.ui.page.settings.network.webViewTitle
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CookieWebViewSecurityTest {

    @Test
    fun `isValidCookieProfileUrl rejects blank and non-http urls`() {
        for (
            url in
            listOf("", "   ", "https://", "https:// ", "javascript:alert(1)", "file:///etc/passwd")
        ) {
            assertFalse("expected false for [$url]", isValidCookieProfileUrl(url))
        }
        assertFalse(isValidCookieProfileUrl(null))
    }

    @Test
    fun `isValidCookieProfileUrl accepts trimmed http and https urls with a host`() {
        assertTrue(isValidCookieProfileUrl("https://youtube.com"))
        assertTrue(isValidCookieProfileUrl(" http://example.com/login "))
    }

    @Test
    fun `webViewTitle falls back to the host or loading label`() {
        assertEquals("youtube.com", webViewTitle(null, "https://youtube.com"))
        assertEquals("youtube.com", webViewTitle("   ", "https://youtube.com"))
        assertEquals("Loading…", webViewTitle(null, "about:blank", "Loading…"))
        assertEquals("Loading…", webViewTitle("null", "about:blank", "Loading…"))
        assertEquals("Loading…", webViewTitle(" NULL ", "about:blank", "Loading…"))
        assertEquals("Loading…", webViewTitle("  ", "about:blank", "Loading…"))
        assertEquals("YouTube", webViewTitle("YouTube", "https://youtube.com"))
    }

    @Test
    fun `isAllowedWebViewHost allows the profile host, its subdomains and OAuth hosts`() {
        for (
            host in
            listOf(
                "youtube.com",
                "www.youtube.com",
                "accounts.google.com",
                "consent.youtube.com",
                "accounts.youtube.com",
                "myaccount.google.com",
            )
        ) {
            assertTrue("expected true for [$host]", isAllowedWebViewHost(host, "youtube.com"))
        }
    }

    @Test
    fun `isAllowedWebViewHost blocks lookalikes and blank hosts`() {
        for (host in listOf("evil.com", "youtube.com.evil.com", "accounts.google.com.evil.com", null, "")) {
            assertFalse("expected false for [$host]", isAllowedWebViewHost(host, "youtube.com"))
        }
    }

    @Test
    fun `WebSettings hardening and host allowlist are wired into the cookie WebView`() {
        val text = sourceOf("ui/page/settings/network/WebViewPage.kt")
        assertTrue(text.contains("setSupportMultipleWindows(false)"))
        assertTrue(text.contains("javaScriptCanOpenWindowsAutomatically = false"))
        assertTrue(text.contains("MIXED_CONTENT_NEVER_ALLOW"))
        assertTrue(text.contains("isAllowedWebViewHost("))
        assertFalse(text.contains("pageTitle.toString()"))
    }

    @Test
    fun `cookie generator buttons use the validated profile url`() {
        val text = sourceOf("ui/page/settings/network/CookieProfilesPage.kt")
        assertTrue(text.contains("isValidCookieProfileUrl(url)"))
    }

    @Test
    fun `retry with cookies replaces the failed task in place`() {
        val page = sourceOf("ui/page/downloadv2/DownloadPageV2.kt")
        val branch =
            Regex("""is UiAction\.RetryWithCookies -> \{[\s\S]*?\n            \}""")
                .find(page)
                ?.value
                .orEmpty()
        assertTrue(branch.contains("isHttpOrSearchEntryUrl(action.url)"))
        assertTrue(branch.contains("downloader.retryWithCookies(task)"))
        assertFalse(branch.contains("Action.ShowSheet"))
    }
}
