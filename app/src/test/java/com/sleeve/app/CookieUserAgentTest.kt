package com.sleeve.app

import com.sleeve.app.util.DownloadUtil.applyCookieUserAgentHeader
import com.sleeve.app.util.DownloadUtil.sanitizeUserAgentHeader
import com.sleeve.app.util.RedditResolver
import com.yausername.youtubedl_android.YoutubeDLRequest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CookieUserAgentTest {

    @Test
    fun `sanitizeUserAgentHeader strips control chars and surrounding whitespace`() {
        val raw = " \t\r\n\u0000Mozilla/5.0 (Linux;\u0007 Android 14)\u001F\u007F \r\n"
        assertEquals("Mozilla/5.0 (Linux; Android 14)", sanitizeUserAgentHeader(raw))
    }

    @Test
    fun `sanitizeUserAgentHeader returns empty for blank or control-only input`() {
        assertEquals("", sanitizeUserAgentHeader(""))
        assertEquals("", sanitizeUserAgentHeader("   \t \r\n "))
        assertEquals("", sanitizeUserAgentHeader("\u0000\u0001\u001F\u007F\r\n"))
    }

    @Test
    fun `applyCookieUserAgentHeader skips empty or control-only user agent`() {
        val blankCommand =
            YoutubeDLRequest("https://www.youtube.com/watch?v=dQw4w9WgXcQ")
                .applyCookieUserAgentHeader(" \r\n\u0000\u007F ")
                .buildCommand()

        assertFalse(blankCommand.contains("--add-header"))
        assertFalse(blankCommand.any { it.startsWith("User-Agent:") })
    }

    @Test
    fun `applyCookieUserAgentHeader preserves valid WebView UA verbatim`() {
        val webViewUa =
            "Mozilla/5.0 (Linux; Android 15; Pixel 8) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36"

        val command =
            YoutubeDLRequest("https://www.youtube.com/watch?v=dQw4w9WgXcQ")
                .applyCookieUserAgentHeader(webViewUa)
                .buildCommand()

        val headerFlagIndex = command.indexOf("--add-header")
        assertTrue(headerFlagIndex >= 0)
        assertEquals("User-Agent:$webViewUa", command[headerFlagIndex + 1])
    }

    @Test
    fun `applyCookieUserAgentHeader suppresses duplicate header when --user-agent already set`() {
        val webViewUa =
            "Mozilla/5.0 (Linux; Android 15; Pixel 8) AppleWebKit/537.36 Mobile Safari/537.36"

        val command =
            YoutubeDLRequest("https://www.reddit.com/r/videos/comments/abc123/sample/")
                .addOption("--user-agent", RedditResolver.BROWSER_UA)
                .applyCookieUserAgentHeader(webViewUa)
                .buildCommand()

        assertTrue(command.contains("--user-agent"))
        assertFalse(command.contains("--add-header"))
        assertFalse(command.any { it.startsWith("User-Agent:") })
    }
}
