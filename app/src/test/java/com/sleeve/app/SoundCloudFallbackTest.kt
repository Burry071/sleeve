package com.sleeve.app

import com.sleeve.app.download.BatchCircuitBreaker
import com.sleeve.app.download.ErrorReason
import com.sleeve.app.download.MatchCandidate
import com.sleeve.app.download.Task
import com.sleeve.app.ghostengine.GhostEngine
import com.sleeve.app.util.DownloadErrorMessages
import com.sleeve.app.util.DownloadUtil
import com.sleeve.app.util.MetadataMatch
import com.sleeve.app.util.PlaylistEntry
import com.sleeve.app.util.VideoInfo
import com.yausername.youtubedl_android.YoutubeDL
import java.net.SocketTimeoutException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class SoundCloudFallbackTest {

    private val trackMeta =
        Task.TypeInfo.MetadataTrack(
            provider = "Spotify",
            title = "Blinding Lights",
            artist = "The Weeknd",
            album = "After Hours",
            durationMs = 200_000L,
        )

    private val ghostTrack =
        GhostEngine.SpotifyTrack(
            title = trackMeta.title,
            artist = trackMeta.artist,
            album = trackMeta.album,
            durationMs = trackMeta.durationMs,
        )

    private fun ytCandidate(
        id: String = "yt123456789",
        score: Double = 94.0,
    ) =
        GhostEngine.RankedCandidate(
            index = 0,
            id = id,
            url = "https://www.youtube.com/watch?v=$id",
            title = "Blinding Lights",
            score = score,
            uploader = "The Weeknd - Topic",
            channel = "The Weeknd",
            duration = 200L,
        )

    private fun scEntry(
        id: String = "908604612",
        url: String = "https://soundcloud.com/theweeknd/blinding-lights",
        durationSec: Double? = 200.0,
    ) =
        PlaylistEntry(
            id = id,
            url = url,
            title = "Blinding Lights",
            duration = durationSec,
            uploader = "The Weeknd",
            channel = "The Weeknd",
        )

    private fun scCandidate(entry: PlaylistEntry, score: Double = 91.0) =
        GhostEngine.RankedCandidate(
            index = 0,
            id = entry.id.orEmpty(),
            url = entry.url.orEmpty(),
            title = entry.title.orEmpty(),
            score = score,
            uploader = entry.uploader.orEmpty(),
            channel = entry.channel.orEmpty(),
            duration = (entry.duration ?: 0.0).toLong(),
        )

    private fun resolveWith(
        metadata: Task.TypeInfo.MetadataTrack = trackMeta,
        initialRanked: List<GhostEngine.RankedCandidate>? = listOf(ytCandidate()),
        rankError: Throwable? = null,
        isActive: () -> Boolean = { true },
        searchSoundCloud: (String) -> List<PlaylistEntry> = { emptyList() },
        rankSoundCloud: (List<PlaylistEntry>) -> List<GhostEngine.RankedCandidate> = { entries ->
            entries.map { scCandidate(it) }
        },
        fetchInfo: (String) -> Result<VideoInfo>,
    ): Result<DownloadUtil.MetadataResolution> =
        MetadataMatch.resolveTrackCandidatesWithFallback(
            metadata = metadata,
            effectiveMetadata = metadata,
            track =
                GhostEngine.SpotifyTrack(
                    title = metadata.title,
                    artist = metadata.artist,
                    album = metadata.album,
                    durationMs = metadata.durationMs,
                    authors = metadata.authors,
                ),
            scQuery = "${metadata.artist} ${metadata.title}".trim(),
            strictness = 2,
            poolLimit = 3,
            isActive = isActive,
            initialRanked = initialRanked,
            rankError = rankError,
            searchSoundCloud = searchSoundCloud,
            rankSoundCloud = rankSoundCloud,
            fetchInfo = fetchInfo,
            audibleGate = { null },
            decideGatePick = { _, c -> DownloadUtil.GateDecision(pick = c.first(), held = false) },
            toMatchCandidate = { c ->
                MatchCandidate(
                    index = c.index,
                    id = c.id,
                    url = c.url,
                    title = c.title,
                    score = c.score,
                    reasons = c.reasons,
                    uploader = c.uploader,
                    channel = c.channel,
                    duration = c.duration,
                )
            },
            onLogNoSource = { _, _ -> },
            onLogMatch = { _, _ -> },
        )

    @Test
    fun `youtube music hit never calls scsearch`() {
        var scCalls = 0
        val ytInfo = VideoInfo(id = "yt123456789", title = "Blinding Lights", originalUrl = "https://www.youtube.com/watch?v=yt123456789")
        val result =
            resolveWith(
                initialRanked = listOf(ytCandidate()),
                searchSoundCloud = {
                    scCalls++
                    emptyList()
                },
                fetchInfo = { Result.success(ytInfo) },
            )

        assertTrue(result.isSuccess)
        assertEquals(0, scCalls)
        assertEquals("https://www.youtube.com/watch?v=yt123456789", result.getOrThrow().match.selectedUrl)
    }

    @Test
    fun `youtube miss runs scsearch and succeeds when ranked candidate passes floor`() {
        var capturedTarget = ""
        val validEntry = scEntry()
        val scInfo = VideoInfo(id = "908604612", title = "Blinding Lights", originalUrl = validEntry.url)

        val result =
            resolveWith(
                initialRanked = null,
                searchSoundCloud = { target ->
                    capturedTarget = target
                    listOf(
                        scEntry(id = "preview", url = "https://soundcloud.com/x/preview", durationSec = 30.0),
                        validEntry,
                    )
                },
                fetchInfo = { url ->
                    if (url == validEntry.url) Result.success(scInfo)
                    else Result.failure(IllegalArgumentException("unexpected url: $url"))
                },
            )

        assertTrue(result.isSuccess)
        assertEquals("scsearch5:The Weeknd Blinding Lights", capturedTarget)
        assertEquals(validEntry.url, result.getOrThrow().match.selectedUrl)
        assertEquals("908604612", result.getOrThrow().videoInfo.id)
    }

    @Test
    fun `youtube bot check runs scsearch and succeeds without tripping batch circuit breaker`() {
        val breaker = BatchCircuitBreaker(threshold = 3)
        val batchId = "playlist-1"
        assertFalse(breaker.recordFailure(batchId, ErrorReason.BOT_CHECK))
        assertFalse(breaker.recordFailure(batchId, ErrorReason.BOT_CHECK))
        assertEquals(2, breaker.currentStreak(batchId))

        var scCalls = 0
        val validEntry = scEntry()
        val scInfo = VideoInfo(id = "908604612", title = "Blinding Lights", originalUrl = validEntry.url)

        val result =
            resolveWith(
                initialRanked = listOf(ytCandidate()),
                searchSoundCloud = {
                    scCalls++
                    listOf(validEntry)
                },
                fetchInfo = { url ->
                    if (url.contains("youtube.com")) {
                        Result.failure(
                            IllegalStateException("Sign in to confirm you're not a bot. Use --cookies")
                        )
                    } else {
                        Result.success(scInfo)
                    }
                },
            )

        assertTrue(result.isSuccess)
        assertEquals(1, scCalls)
        assertEquals(validEntry.url, result.getOrThrow().match.selectedUrl)
        assertFalse(breaker.isTripped(batchId))
        // Successful completion via SoundCloud resets the bot-check streak cleanly.
        breaker.recordCompleted(batchId)
        assertEquals(0, breaker.currentStreak(batchId))
    }

    @Test
    fun `scsearch miss error or timeout preserves original youtube miss or bot check error`() {
        // 1. Original miss preserved when scsearch misses / ranker rejects
        val missResult =
            resolveWith(
                initialRanked = emptyList(),
                searchSoundCloud = { listOf(scEntry()) },
                rankSoundCloud = { emptyList() },
                fetchInfo = { Result.failure(AssertionError("fetch should not run")) },
            )
        assertTrue(missResult.isSuccess)
        val missMatch = missResult.getOrThrow().match
        assertTrue(missMatch.held)
        assertEquals("no exact match", missMatch.gateReason)

        // 2. Original bot-check error preserved when scsearch times out or errors
        val botCheckError =
            IllegalStateException("Sign in to confirm you are a person (not a bot)")
        val breaker = BatchCircuitBreaker(threshold = 3)
        val batchId = "playlist-2"
        breaker.recordFailure(batchId, ErrorReason.BOT_CHECK)
        breaker.recordFailure(batchId, ErrorReason.BOT_CHECK)

        val timeoutResult =
            resolveWith(
                initialRanked = listOf(ytCandidate()),
                searchSoundCloud = { throw SocketTimeoutException("scsearch timed out") },
                fetchInfo = { Result.failure(botCheckError) },
            )
        assertTrue(timeoutResult.isFailure)
        assertSame(botCheckError, timeoutResult.exceptionOrNull())
        assertEquals(
            DownloadErrorMessages.ErrorFamily.BOT_CHECK,
            DownloadErrorMessages.classify(timeoutResult.exceptionOrNull()?.message.orEmpty()),
        )
        // Third real bot-check still trips PR #111 circuit breaker when fallback fails.
        assertTrue(breaker.recordFailure(batchId, ErrorReason.BOT_CHECK))
        assertTrue(breaker.isTripped(batchId))

        // 3. Original bot-check error preserved when SoundCloud fetchInfo itself fails
        val scFetchFailResult =
            resolveWith(
                initialRanked = listOf(ytCandidate()),
                searchSoundCloud = { listOf(scEntry()) },
                fetchInfo = { url ->
                    if (url.contains("youtube.com")) Result.failure(botCheckError)
                    else Result.failure(IllegalStateException("HTTP Error 503"))
                },
            )
        assertTrue(scFetchFailResult.isFailure)
        assertSame(botCheckError, scFetchFailResult.exceptionOrNull())
    }

    @Test
    fun `non bot check youtube error skips scsearch`() {
        var scCalls = 0
        val notFound = IllegalStateException("ERROR: HTTP Error 404: Not Found")

        val result =
            resolveWith(
                initialRanked = listOf(ytCandidate()),
                searchSoundCloud = {
                    scCalls++
                    emptyList()
                },
                fetchInfo = { Result.failure(notFound) },
            )

        assertTrue(result.isFailure)
        assertSame(notFound, result.exceptionOrNull())
        assertEquals(0, scCalls)
    }

    @Test
    fun `audible track and canceled task never call scsearch`() {
        var scCalls = 0
        val audibleMeta =
            Task.TypeInfo.MetadataTrack(
                provider = "Audible",
                title = "Dune",
                artist = "Frank Herbert",
                durationMs = 75_000_000L,
            )

        val audibleMiss =
            resolveWith(
                metadata = audibleMeta,
                initialRanked = null,
                searchSoundCloud = {
                    scCalls++
                    listOf(scEntry())
                },
                fetchInfo = { Result.failure(IllegalStateException("Sign in to confirm you're not a bot")) },
            )
        assertTrue(audibleMiss.isSuccess)
        assertTrue(audibleMiss.getOrThrow().match.held)
        assertEquals(0, scCalls)

        val canceled =
            resolveWith(
                initialRanked = listOf(ytCandidate()),
                isActive = { false },
                searchSoundCloud = {
                    scCalls++
                    listOf(scEntry())
                },
                fetchInfo = { Result.failure(YoutubeDL.CanceledException()) },
            )
        assertTrue(canceled.isFailure)
        assertEquals(0, scCalls)
    }

    @Test
    fun `filterSoundCloudEntries drops blank urls and 30s go plus previews`() {
        val entries =
            listOf(
                scEntry(id = "blank", url = "", durationSec = 200.0),
                scEntry(id = "preview30", url = "https://soundcloud.com/a/preview", durationSec = 30.0),
                scEntry(id = "full", url = "https://soundcloud.com/a/full", durationSec = 201.0),
                scEntry(id = "unknownDur", url = "https://soundcloud.com/a/unknown", durationSec = null),
            )
        val filtered = MetadataMatch.filterSoundCloudEntries(entries, expectedDurationMs = 200_000L)
        assertEquals(listOf("full", "unknownDur"), filtered.map { it.id })
    }
}
