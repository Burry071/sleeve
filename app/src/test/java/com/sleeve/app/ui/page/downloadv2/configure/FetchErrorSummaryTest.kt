package com.sleeve.app.ui.page.downloadv2.configure

import com.sleeve.app.R
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class FetchErrorSummaryTest {
    @Test
    fun `a known failure reads as its own sentence`() {
        assertEquals(
            FetchErrorSummary.Res(R.string.site_bot_check),
            summarizeFetchError("ERROR: [youtube] abc: Sign in to confirm you're not a bot"),
        )
        assertEquals(
            FetchErrorSummary.Res(R.string.site_rate_limited),
            summarizeFetchError("HTTP Error 429: Too Many Requests"),
        )
    }

    @Test
    fun `the cause message is classified too`() {
        assertEquals(
            FetchErrorSummary.Res(R.string.site_media_not_found),
            summarizeFetchError("Could not fetch video info", cause = "HTTP Error 404: Not Found"),
        )
    }

    @Test
    fun `a short plain message is kept as written`() {
        assertEquals(
            FetchErrorSummary.Text("This link is not supported"),
            summarizeFetchError("This link is not supported"),
        )
    }

    @Test
    fun `raw extractor output never becomes the headline`() {
        val stderr =
            "ERROR: [generic] Unable to download webpage: <urlopen error> (caused by URLError)\n" +
                "See https://github.com/yt-dlp/yt-dlp/wiki/FAQ for help"
        listOf(
                stderr,
                "ERROR: something odd",
                "https://example.com/x failed",
                "Traceback (most recent call last)",
                "x".repeat(300),
                "",
            )
            .forEach {
                assertEquals(
                    it,
                    FetchErrorSummary.Res(R.string.fetch_error_summary_generic),
                    summarizeFetchError(it),
                )
            }
        assertTrue(summarizeFetchError(stderr) is FetchErrorSummary.Res)
    }
}
