package com.sleeve.app.download.engine

import com.yausername.youtubedl_android.YoutubeDLRequest
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CaptureHeaderForwardingTest {

    @Test
    fun `capture headers forward referer, user agent, and cookie only`() {
        val command =
            YoutubeDLRequest("https://cdn.example.com/v.mp4")
                .addCaptureHeaders(
                    referer = "https://movies.example/watch/9",
                    userAgent = "UA/1",
                    cookie = "sid=1",
                )
                .buildCommand()
        assertTrue(command.containsPair("--add-headers", "Referer:https://movies.example/watch/9"))
        assertTrue(command.containsPair("--add-headers", "Cookie:sid=1"))
        assertTrue(command.containsPair("--user-agent", "UA/1"))
        assertFalse(command.any { it.contains("Authorization", ignoreCase = true) })
    }

    @Test
    fun `credential header lines are stripped before yt-dlp sees them`() {
        val command =
            YoutubeDLRequest("https://cdn.example.com/v.mp4")
                .addCaptureHeaders(
                    referer = "https://movies.example/watch/9",
                    userAgent = "UA/1",
                    cookie = "sid=1\r\nAuthorization: Bearer SECRET_TOKEN\r\n" +
                        "Proxy-Authorization: Basic SECRET_PROXY\r\ntheme=dark",
                )
                .buildCommand()
        assertTrue(command.containsPair("--add-headers", "Cookie:sid=1\r\ntheme=dark"))
        assertFalse(command.any { it.contains("SECRET_TOKEN") })
        assertFalse(command.any { it.contains("SECRET_PROXY") })
        assertFalse(
            command
                .filterIndexed { index, _ -> index > 0 && command[index - 1] == "--add-headers" }
                .any { it.contains("Authorization", ignoreCase = true) },
        )
    }

    @Test
    fun `blank headers add no options`() {
        val command =
            YoutubeDLRequest("https://cdn.example.com/v.mp4")
                .addCaptureHeaders(
                    referer = "",
                    userAgent = "",
                    cookie = "  ",
                )
                .buildCommand()
        assertFalse(command.any { it.contains("Authorization", ignoreCase = true) })
        assertFalse(command.contains("--add-headers"))
    }

    @Test
    fun `redaction masks forwarded header values in logs and command echoes`() {
        val line =
            "Command-line config: ['--add-headers', 'Authorization:Bearer SECRET_TOKEN', " +
                "'--add-headers', 'Proxy-Authorization:Basic SECRET_PROXY']"
        val redacted = GuardProxy.redact(line)
        assertFalse(redacted.contains("SECRET_TOKEN"))
        assertFalse(redacted.contains("SECRET_PROXY"))
        assertTrue(redacted.contains("Authorization: ***"))
    }

    private fun List<String>.containsPair(option: String, value: String): Boolean =
        withIndex().any { (index, item) -> item == option && getOrNull(index + 1) == value }
}
