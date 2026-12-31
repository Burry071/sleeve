package com.sleeve.app

import com.sleeve.app.download.ErrorReason
import com.sleeve.app.ghostengine.GhostEngine.RankedCandidate
import com.sleeve.app.ghostengine.GhostEngine.SpotifyTrack
import com.sleeve.app.util.DownloadErrorMessages
import com.sleeve.app.util.DownloadUtil
import com.sleeve.app.util.MetadataMatch
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class MetadataMatchingTest {

    @Test
    fun `query joins artist title and audio and collapses whitespace`() {
        val query =
            DownloadUtil.buildMetadataQuery(
                SpotifyTrack(
                    title = "  Song   Name ",
                    artist = " The  Artist ",
                    album = "Album",
                    durationMs = 200_000L,
                )
            )
        assertEquals("The Artist Song Name audio", query)
    }

    @Test
    fun `query skips blank parts`() {
        val query =
            DownloadUtil.buildMetadataQuery(
                SpotifyTrack(title = "Song", artist = "", album = "", durationMs = 0L)
            )
        assertEquals("Song audio", query)
    }

    @Test
    fun `audible query quotes the title and drops the narrator roll`() {
        val query =
            DownloadUtil.buildMetadataQuery(
                SpotifyTrack(
                    title = "Dune",
                    artist = "Frank Herbert (narrated by Scott Brick, Orlagh Cassidy)",
                    album = "Audible",
                    durationMs = 75_876_000L,
                    authors = "Frank Herbert",
                ),
                provider = "Audible",
            )
        assertEquals("\"Dune\" Frank Herbert audiobook", query)
    }

    @Test
    fun `audible query never carries the share string or narrator names`() {
        val query =
            DownloadUtil.buildMetadataQuery(
                SpotifyTrack(
                    title = "Dune",
                    artist =
                        "Frank Herbert (narrated by Scott Brick) " +
                            "https://www.audible.com/pd/B0036ZK8LQ",
                    album = "Audible",
                    durationMs = 75_876_000L,
                    authors = "Frank Herbert",
                ),
                provider = "audible",
            )
        assertEquals("\"Dune\" Frank Herbert audiobook", query)
    }

    @Test
    fun `audible query falls back to the quoted title when authors are missing`() {
        val query =
            DownloadUtil.buildMetadataQuery(
                SpotifyTrack(
                    title = "Dune",
                    artist = "Frank Herbert (narrated by Scott Brick)",
                    album = "Audible",
                    durationMs = 75_876_000L,
                ),
                provider = "Audible",
            )
        assertEquals("\"Dune\" audiobook", query)
    }

    @Test
    fun `spotify query keeps the catalogue shape`() {
        val query =
            DownloadUtil.buildMetadataQuery(
                SpotifyTrack(
                    title = "Song Name",
                    artist = "The Artist",
                    album = "Album",
                    durationMs = 200_000L,
                ),
                provider = "Spotify",
            )
        assertEquals("The Artist Song Name audio", query)
    }

    @Test
    fun `low confidence music match widens to the wide pool`() {
        assertTrue(DownloadUtil.shouldWidenSearch(null))
        assertTrue(DownloadUtil.shouldWidenSearch(35.0))
        assertTrue(DownloadUtil.shouldWidenSearch(59.9))
        assertFalse(DownloadUtil.shouldWidenSearch(60.0))
        assertFalse(DownloadUtil.shouldWidenSearch(91.0))
    }

    @Test
    fun `a floor-rejected music pool still searches the wide pool`() {
        val wide = candidate(id = "wide", score = 88.0)
        val best =
            DownloadUtil.matchBestCandidates(
                isActive = { true },
                musicSearch = { emptyList() },
                wideSearch = { listOf(wide) },
            )
        assertEquals(listOf(wide), best)
    }

    @Test
    fun `a confident music match skips the second search`() {
        var wideSearches = 0
        val music = candidate(id = "music", score = 85.0)
        val best =
            DownloadUtil.matchBestCandidates(
                isActive = { true },
                musicSearch = { listOf(music) },
                wideSearch = {
                    wideSearches++
                    emptyList()
                },
            )
        assertEquals(listOf(music), best)
        assertEquals(0, wideSearches)
    }

    @Test
    fun `a weak music match yields to a better wide match`() {
        val music = candidate(id = "music", score = 40.0)
        val wide = candidate(id = "wide", score = 88.0)
        val best =
            DownloadUtil.matchBestCandidates(
                isActive = { true },
                musicSearch = { listOf(music) },
                wideSearch = { listOf(wide) },
            )
        assertEquals(listOf(wide, music), best)
    }

    @Test
    fun `a weak music match is kept when the wide pool is worse`() {
        val music = candidate(id = "music", score = 40.0)
        val wide = candidate(id = "wide", score = 30.0)
        val best =
            DownloadUtil.matchBestCandidates(
                isActive = { true },
                musicSearch = { listOf(music) },
                wideSearch = { listOf(wide) },
            )
        assertEquals(listOf(music, wide), best)
    }

    @Test
    fun `no match in either pool returns null`() {
        assertNull(
            DownloadUtil.matchBestCandidates(
                isActive = { true },
                musicSearch = { emptyList() },
                wideSearch = { emptyList() },
            )
        )
    }

    @Test
    fun `a canceled match does not search the wide pool`() {
        var wideSearches = 0
        val best =
            DownloadUtil.matchBestCandidates(
                isActive = { false },
                musicSearch = { emptyList() },
                wideSearch = {
                    wideSearches++
                    listOf(candidate(id = "wide", score = 88.0))
                },
            )
        assertNull(best)
        assertEquals(0, wideSearches)
    }

    @Test
    fun `a cancel during the wide search discards its result`() {
        var activeChecks = 0
        val best =
            DownloadUtil.matchBestCandidates(
                isActive = { activeChecks++ < 1 },
                musicSearch = { listOf(candidate(id = "music", score = 40.0)) },
                wideSearch = { listOf(candidate(id = "wide", score = 88.0)) },
            )
        assertNull(best)
    }

    @Test
    fun `a rate_limited music reply fails closed instead of widening`() {
        val reply = """{"error":"rate_limited","retryAfter":7}"""
        assertTrue(MetadataMatch.isRateLimitedReply(reply))
        assertEquals(7, MetadataMatch.rateLimitedRetryAfter(reply))
        assertFalse(MetadataMatch.isRateLimitedReply("""[{"id":"a"}]"""))
        assertEquals(0, MetadataMatch.rateLimitedRetryAfter("""[]"""))

        var fallbackRan = 0
        val error =
            runCatching {
                MetadataMatch.musicSongEntries(
                    "artist song",
                    direct = { reply },
                    fallback = {
                        fallbackRan++
                        emptyList()
                    },
                )
            }.exceptionOrNull()

        assertTrue(error is DownloadErrorMessages.MusicRateLimitedError)
        assertEquals(7, (error as DownloadErrorMessages.MusicRateLimitedError).retryAfterSeconds)
        assertEquals(0, fallbackRan)
    }

    @Test
    fun `a music rate limit maps to ErrorReason RATE_LIMIT and stays user facing`() {
        val error = DownloadErrorMessages.MusicRateLimitedError(5)
        assertEquals(ErrorReason.RATE_LIMIT, DownloadErrorMessages.errorReasonOf(error))
        assertSame(error, DownloadErrorMessages.asFriendly(error))
    }

    private fun candidate(id: String, score: Double) =
        RankedCandidate(
            index = 0,
            id = id,
            url = "https://www.youtube.com/watch?v=$id",
            title = "title-$id",
            score = score,
        )
}
