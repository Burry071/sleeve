package com.sleeve.app.download.engine

import com.yausername.youtubedl_android.YoutubeDLRequest
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CaptureHeaderForwardingTest {

    @Test
    fun `capture headers forward authorization and proxy authorization`() {
        val command =
            YoutubeDLRequest("https://cdn.example.com/v.mp4")
                .addCaptureHeaders(
                    referer = "https://movies.example/watch/9",
                    userAgent = "UA/1",
                    cookie = "sid=1",
                    authorization = "Bearer SECRET_TOKEN",
                    proxyAuthorization = "Basic SECRET_PROXY",
                )
                .buildCommand()
        assertTrue(command.containsPair("--add-headers", "Authorization:Bearer SECRET_TOKEN"))
        assertTrue(command.containsPair("--add-headers", "Proxy-Authorization:Basic SECRET_PROXY"))
        assertTrue(command.containsPair("--add-headers", "Cookie:sid=1"))
    }

    @Test
    fun `blank authorization headers add no options`() {
        val command =
            YoutubeDLRequest("https://cdn.example.com/v.mp4")
                .addCaptureHeaders(
                    referer = "",
                    userAgent = "",
                    cookie = "",
                    authorization = "",
                    proxyAuthorization = "  ",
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
