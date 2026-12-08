package com.sleeve.app.download.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LogRedactionKtTest {

    @Test
    fun `redactUrls keeps the host and drops path, query and credentials`() {
        val message =
            "Unable to download https://user:pw@cdn.example.com/movies/42/master.m3u8?token=s3cret: " +
                "HTTP 403 (referer http://movies.example/watch/42#t=3) wss://live.example/ws?k=1"
        val redacted = redactUrls(message)
        assertEquals(
            "Unable to download https://cdn.example.com/…: HTTP 403 (referer http://movies.example/…) " +
                "wss://live.example/…",
            redacted,
        )
        for (secret in listOf("s3cret", "movies/42", "watch/42", "user:pw", "k=1")) {
            assertFalse(secret, redacted.contains(secret))
        }
    }

    @Test
    fun `redactUrls leaves text without urls alone and accepts null`() {
        assertEquals("disk full", redactUrls("disk full"))
        assertEquals("", redactUrls(null))
        assertEquals("HTTPS://CDN.example.com/…", redactUrls("HTTPS://CDN.example.com/a/b"))
        assertEquals("see https://cdn.example.com/… now", redactUrls("see https://cdn.example.com/a/movie(2020).mp4 now"))
    }

    @Test
    fun `taskIdForLog is stable, short and never carries the url`() {
        val id = "https://cdn.example.com/movies/42/master.m3u8?token=s3cret_url_123"
        val tag = taskIdForLog(id)
        assertEquals(tag, taskIdForLog(id))
        assertTrue(tag.matches(Regex("task-[0-9a-f]{1,8}")))
        assertFalse(tag.contains("example"))
        assertFalse(taskIdForLog(id) == taskIdForLog(id + "x"))
    }
}
