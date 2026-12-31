package com.sleeve.app

import com.sleeve.app.util.findURLsFromString
import com.sleeve.app.util.matchAllUrlsFromSharedText
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Share-text URL extraction is the one step quick download runs that an
 * in-app paste does not: a truncated or mangled URL here is exactly the
 * "share fails, paste works" bug class.
 */
class UrlExtractionTest {

    private fun one(s: String): String = findURLsFromString(s, firstMatchOnly = true).single()

    @Test
    fun `plain url survives`() {
        assertEquals("https://example.com/video", one("check this https://example.com/video"))
    }

    @Test
    fun `query parameters survive`() {
        val url = "https://www.youtube.com/watch?v=abc123&t=42s"
        assertEquals(url, one("look " + url + " now"))
    }

    @Test
    fun `plus in query survives (was truncated before)`() {
        val url = "https://example.com/search?q=one+two&x=1"
        assertEquals(url, one(url + " end"))
    }

    @Test
    fun `sentence punctuation at the end is trimmed`() {
        assertEquals("https://example.com/a", one("see https://example.com/a."))
        assertEquals("https://example.com/a", one("see https://example.com/a, and more"))
    }

    @Test
    fun `multiple urls are all found when not first-match-only`() {
        val urls =
            findURLsFromString("a https://x.com/1 b https://y.com/2?z=3")
        assertEquals(listOf("https://x.com/1", "https://y.com/2?z=3"), urls)
    }

    @Test
    fun `uppercase scheme is matched and preserved`() {
        assertEquals("HTTPS://example.com/video", one("share HTTPS://example.com/video now"))
        assertEquals(
            listOf("HTTPS://x.com/1", "http://y.com/2"),
            findURLsFromString("HTTPS://x.com/1 and http://y.com/2"),
        )
    }

    @Test
    fun `balanced parentheses inside a url survive and wrapper parentheses are trimmed`() {
        val wiki = "https://en.wikipedia.org/wiki/Python_(programming_language)"
        assertEquals(wiki, one("read $wiki today"))
        assertEquals(wiki, one("(see $wiki)"))
        assertEquals("https://example.com/a", one("(see https://example.com/a)"))
        assertEquals("https://example.com/a(b)", one("see https://example.com/a(b)."))
    }

    @Test
    fun `shared text with several urls queues every valid link`() {
        val text =
            "watch HTTPS://example.com/one and " +
                "https://en.wikipedia.org/wiki/Foo_(bar), then https://example.com/two"
        assertEquals(
            listOf(
                "HTTPS://example.com/one",
                "https://en.wikipedia.org/wiki/Foo_(bar)",
                "https://example.com/two",
            ),
            matchAllUrlsFromSharedText(text).split("\n"),
        )
    }
}
