package com.sleeve.app.util

import android.util.Log
import androidx.annotation.CheckResult
import com.sleeve.app.download.MatchCandidate
import com.sleeve.app.download.MatchOps
import com.sleeve.app.download.MatchResult
import com.sleeve.app.download.Task
import com.sleeve.app.download.TaskAuditLog
import com.sleeve.app.download.engine.redactUrls
import com.sleeve.app.download.engine.taskIdForLog
import com.sleeve.app.ghostengine.GhostEngine
import com.sleeve.app.pythonbridge.SpotifyBridge
import com.sleeve.app.util.PreferenceUtil.getInt
import com.yausername.youtubedl_android.YoutubeDL
import java.net.URLEncoder
import kotlin.math.roundToInt
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.intOrNull

private const val TAG = DownloadUtil.TAG

/**
 * Catalogue-track matching: the query builders, the ranker hand-off, the
 * Audible precision gate and the one resolution pass that turns a metadata
 * track into a downloadable [VideoInfo] plus the candidates the review sheet
 * shows. Moved out of [DownloadUtil] unchanged; callers still enter through it.
 */
internal object MetadataMatch {

    /**
     * Normalized YouTube query for a catalogue track. Audible tracks get the
     * quoted-title form: their [GhostEngine.SpotifyTrack.artist] carries the
     * narrator roll ("Author (narrated by A, B, ... 12 names)"), which drags
     * the search away from the actual audiobook upload.
     */
    internal fun buildMetadataQuery(
        track: GhostEngine.SpotifyTrack,
        provider: String = "",
    ): String =
        if (provider.equals(AUDIBLE_PROVIDER, ignoreCase = true)) buildAudibleQuery(track)
        else
            searchTerms(track.artist, track.title, "audio")

    /** The YouTube Music Songs query: artist and title, nothing a song title never says. */
    internal fun buildMusicQuery(track: GhostEngine.SpotifyTrack): String =
        searchTerms(track.artist, track.title)

    /**
     * Joins query words as plain terms. A word starting with "-" is an exclude operator to
     * YouTube, so "Jal -The Band" searched for Jal without "The": the hyphen goes.
     */
    internal fun searchTerms(vararg parts: String): String =
        parts
            .filter { it.isNotBlank() }
            .joinToString(separator = " ")
            .replace(Regex("""(^|\s)-+(?=\S)"""), "$1")
            .let(::collapse)

    /** "<exact title>" <authors> audiobook — falls back to the quoted title. */
    internal fun buildAudibleQuery(track: GhostEngine.SpotifyTrack): String {
        val title =
            collapse(track.title.replace('"', ' ')).takeIf { it.isNotBlank() }?.let { "\"$it\"" }
        val authors = collapse(track.authors).takeIf { it.isNotBlank() }
        return listOfNotNull(title, authors, "audiobook").joinToString(separator = " ")
    }

    private fun collapse(value: String): String = Regex("\\s+").replace(value, " ").trim()

    private const val AUDIBLE_PROVIDER = "Audible"

    /**
     * The ranker scores candidates 0-100. Anything under 60 is not a confident
     * match, so the plain-YouTube pool is searched as well.
     */
    private const val WIDEN_BELOW_SCORE = 60.0

    /** A missing or weak YouTube Music match widens to a plain YouTube search. */
    internal fun shouldWidenSearch(bestScore: Double?): Boolean =
        bestScore == null || bestScore < WIDEN_BELOW_SCORE

    /**
     * Picks the winner between the YouTube Music pool and the plain-YouTube
     * pool, keeping the top [limit] candidates for the review sheet. A
     * floor-rejected music pool arrives here as an empty list, so the widening
     * leg still runs. [isActive] is polled before the second search and after
     * it, so a cancel never leaves that search running.
     */
    /** Candidates taken from YouTube Music's search page before the wide pool is consulted. */
    internal const val MUSIC_POOL_SIZE = 5

    /** Candidates fetched from SoundCloud when YouTube Music / YouTube misses or hits a bot wall. */
    internal const val SOUNDCLOUD_POOL_SIZE = 5

    internal fun soundCloudSearchTarget(query: String): String =
        "scsearch$SOUNDCLOUD_POOL_SIZE:$query"

    internal fun filterSoundCloudEntries(
        entries: List<PlaylistEntry>,
        expectedDurationMs: Long,
    ): List<PlaylistEntry> =
        entries.filter { entry ->
            val url = entry.url?.trim().orEmpty()
            val hasHttpUrl =
                url.startsWith("https://", ignoreCase = true) ||
                    url.startsWith("http://", ignoreCase = true)
            if (!hasHttpUrl) return@filter false
            val durationSec = entry.duration ?: 0.0
            val looksLikePreview = expectedDurationMs >= 60_000L && durationSec in 1.0..35.0
            !looksLikePreview
        }

    internal fun isSoundCloudFallbackError(throwable: Throwable): Boolean {
        if (throwable is DownloadErrorMessages.LoginRequiredError) return true
        val family = DownloadErrorMessages.classify(throwable.message.orEmpty())
        return family == DownloadErrorMessages.ErrorFamily.BOT_CHECK ||
            family == DownloadErrorMessages.ErrorFamily.LOGIN_REQUIRED
    }

    /**
     * YouTube Music search page for [query]. yt-dlp has no `ytmsearch` key (it fails with
     * "Unsupported url scheme"); its YoutubeMusicSearchURL extractor takes this URL instead.
     * Spaces become `%20` and every reserved character is escaped, so a title containing `&`,
     * `#`, `?` or `=` cannot end the query early.
     */
    internal fun musicSearchUrl(query: String): String =
        "https://music.youtube.com/search?q=" +
            URLEncoder.encode(query, Charsets.UTF_8.name()).replace("+", "%20")

    /** The Songs section only: no music videos, live cuts or fan uploads. */
    internal fun musicSongsUrl(query: String): String = musicSearchUrl(query) + "#songs"

    /**
     * The ISRC to search before the text query, or null. Audiobooks have none,
     * and a user-edited query means the catalogue data was not good enough.
     */
    internal fun isrcQuery(metadata: Task.TypeInfo.MetadataTrack, queryOverride: String): String? =
        metadata.isrc.trim().takeIf {
            it.isNotEmpty() &&
                queryOverride.isBlank() &&
                !metadata.provider.equals("audible", ignoreCase = true)
        }

    /** True when a YouTube Music reply reports the rate gate instead of rows. */
    internal fun isRateLimitedReply(reply: String): Boolean =
        runCatching {
                DownloadUtil.jsonFormat
                    .parseToJsonElement(reply)
                    .jsonObject["error"]?.jsonPrimitive?.content == "rate_limited"
            }
            .getOrDefault(false)

    /** Retry-After seconds of a rate_limited reply; 0 when the reply does not carry one. */
    internal fun rateLimitedRetryAfter(reply: String): Int =
        runCatching {
                DownloadUtil.jsonFormat
                    .parseToJsonElement(reply)
                    .jsonObject["retryAfter"]?.jsonPrimitive?.intOrNull ?: 0
            }
            .getOrDefault(0)

    /**
     * The Songs search with each row's artist and length. [fallback] runs when it returns
     * nothing. A rate_limited reply throws [DownloadErrorMessages.MusicRateLimitedError]
     * instead: searching wider would make the rate limit worse, so the widen leg never runs.
     */
    internal fun musicSongEntries(
        query: String,
        direct: (String) -> String,
        fallback: () -> List<PlaylistEntry>,
    ): List<PlaylistEntry> {
        val reply = direct(query)
        if (isRateLimitedReply(reply)) {
            throw DownloadErrorMessages.MusicRateLimitedError(rateLimitedRetryAfter(reply))
        }
        val rows =
            runCatching { DownloadUtil.jsonFormat.decodeFromString<List<PlaylistEntry>>(reply) }
                .getOrDefault(emptyList())
                .filter { !it.id.isNullOrBlank() && !it.url.isNullOrBlank() }
                .take(MUSIC_POOL_SIZE)
        return rows.ifEmpty { fallback() }
    }

    private val MUSIC_WATCH_ID =
        Regex("""^https://music\.youtube\.com/watch\?v=([A-Za-z0-9_-]{11})(?:&.*)?$""")

    /**
     * Keeps the playable videos of a music search page, at most [MUSIC_POOL_SIZE]. The page also
     * lists artist, album and playlist rows (`/browse/...`); those are not tracks and would only
     * dilute the pool. Each video is rewritten to its `www.youtube.com` watch URL so it matches
     * the same video from the wide pool and is extracted like any other YouTube video.
     */
    internal fun musicVideoEntries(entries: List<PlaylistEntry>): List<PlaylistEntry> =
        entries
            .mapNotNull { entry ->
                val id = entry.url?.let { MUSIC_WATCH_ID.matchEntire(it)?.groupValues?.get(1) }
                id?.let { entry.copy(id = it, url = "https://www.youtube.com/watch?v=$it") }
            }
            .take(MUSIC_POOL_SIZE)

    internal fun matchBestCandidates(
        isActive: () -> Boolean,
        musicSearch: () -> List<GhostEngine.RankedCandidate>,
        wideSearch: () -> List<GhostEngine.RankedCandidate>,
        limit: Int = 3,
    ): List<GhostEngine.RankedCandidate>? {
        val music = musicSearch().sortedByDescending { it.score }
        if (!isActive()) return null
        val pools =
            if (shouldWidenSearch(music.firstOrNull()?.score)) {
                val wide = wideSearch().sortedByDescending { it.score }
                if (!isActive()) return null
                music + wide
            } else {
                music
            }
        val merged =
            pools
                .sortedByDescending { it.score }
                .distinctBy { it.url.ifBlank { it.id } }
                .take(limit)
        return merged.ifEmpty { null }
    }

    /** Cancellation bail-out for [resolveMetadataTrack]; returned, never thrown. */
    private fun <T> matchCanceled(): Result<T> =
        Result.failure(IllegalStateException("match canceled"))

    /**
     * What a catalogue track resolves to when the search produced nothing worth
     * ranking. A dead end is still reviewable: the picker is where the user can
     * paste a link, search again or open the catalogue page, so this becomes a
     * held match with no candidates instead of a bare failed task. The row is
     * titled from the catalogue so it never shows the synthetic task URL.
     */
    internal fun noSourceResolution(
        metadata: Task.TypeInfo.MetadataTrack,
        reason: String,
        skipped: Boolean = false,
    ): DownloadUtil.MetadataResolution =
        DownloadUtil.MetadataResolution(
            videoInfo =
                VideoInfo(
                    title = metadata.title,
                    uploader = metadata.authors.ifBlank { metadata.artist },
                    duration = metadata.durationMs.takeIf { it > 0 }?.div(1000.0),
                    // Empty, not a fake URL: every consumer falls back to the
                    // task URL and filters the synthetic metadata:// scheme out.
                    originalUrl = "",
                ),
            match =
                MatchResult(
                    held = true,
                    expectedDurationMs = metadata.durationMs,
                    gateReason = reason,
                    skipped = skipped,
                ),
        )


    /**
     * One part of a split as the review sheet's candidate row. The set is not
     * ranked: `score` stays 0 so no part can win a sort or read as a
     * confidence figure. The channel doubles as uploader, because a part has
     * no separate owner in the gate's reply.
     */

    /** Logs every ranker score so the pick is auditable on the device later. */
    private fun logMatch(taskKey: String, track: GhostEngine.SpotifyTrack, ranked: List<MatchCandidate>, flagged: Boolean) {
        val header = "match: \"${track.title}\" by \"${track.artist}\" — ${ranked.size} candidate(s)"
        Log.i(TAG, "${taskIdForLog(taskKey)} $header")
        TaskAuditLog.append(taskKey, header)
        ranked.forEachIndexed { i, c ->
            val why = c.reasons.joinToString(", ")
            val line =
                "match: #${i + 1} ${c.percent}% \"${c.title}\"" + if (why.isBlank()) "" else " ($why)"
            Log.i(TAG, "${taskIdForLog(taskKey)} $line")
            TaskAuditLog.append(taskKey, line)
        }
        val verdict =
            if (flagged) {
                val top = ranked.first()
                val gap = if (ranked.size > 1) top.score - ranked[1].score else 100.0
                "match: flagged — top ${top.percent}%, gap ${gap.roundToInt()}% (review after the batch)"
            } else {
                "match: confident — top ${ranked.first().percent}%"
            }
        Log.i(TAG, "${taskIdForLog(taskKey)} $verdict")
        TaskAuditLog.append(taskKey, verdict)
    }

    /**
     * Runs the audible gate and records its verdict in the audit log. Returns
     * null when the gate itself failed: the caller then keeps the existing
     * ranker behaviour, because a broken gate must not block every Audible
     * download.
     */
    private fun audibleGate(
        taskKey: String,
        track: GhostEngine.SpotifyTrack,
        ranked: List<GhostEngine.RankedCandidate>,
    ): GhostEngine.AudibleGateResult? {
        val attempt = GhostEngine.gateAudibleCandidates(track, ranked)
        val gate = attempt.getOrNull()
        if (gate == null) {
            val reason =
                attempt.exceptionOrNull()?.message?.takeIf { it.isNotBlank() } ?: "unknown error"
            Log.w(TAG, "${taskIdForLog(taskKey)} audible gate unavailable: ${redactUrls(reason)}")
            TaskAuditLog.append(taskKey, "gate: unavailable — $reason; using rank #1")
            return null
        }
        val line =
            "gate: ${gate.verdict} — ${gate.reason.ifBlank { "no reason" }}" +
                if (gate.passed) {
                    " (pick ${(gate.ratio * 100).roundToInt()}% of book)"
                } else {
                    " (best ${(gate.bestRatio * 100).roundToInt()}% of book)"
                }
        Log.i(TAG, "${taskIdForLog(taskKey)} $line")
        TaskAuditLog.append(taskKey, line)
        return gate
    }

    /**
     * Maps a gate verdict onto the candidate this task will use. A pass may
     * name a candidate the ranker did not put first: the gate, not the score,
     * decides identity. A hold still fetches metadata for display, but from
     * the closest candidate instead of the ranker's favourite. A split is a
     * hold with a plan: no single upload may download, but the complete part
     * set the gate verified is carried along so it can be queued.
     */
    internal fun decideGatePick(
        gate: GhostEngine.AudibleGateResult,
        ranked: List<GhostEngine.RankedCandidate>,
    ): DownloadUtil.GateDecision {
        val fallback = ranked.first()
        if (!gate.passed) {
            val display = ranked.firstOrNull { it.id == gate.bestId } ?: fallback
            val reason = gate.reason.ifBlank { "gate held the pick" }
            return DownloadUtil.GateDecision(
                pick = display,
                held = true,
                reason = reason,
                // Only a split names the uploads that together are the book;
                // a plain hold must never look like a plan.
                parts = if (gate.splittable) gate.parts else emptyList(),
            )
        }
        val passing =
            ranked.firstOrNull { it.id == gate.candidateId }
                ?: return DownloadUtil.GateDecision(
                    fallback,
                    held = true,
                    reason = "gate returned an unknown candidate",
                )
        return DownloadUtil.GateDecision(passing, held = false)
    }

    /**
     * spotDL-pattern matching for one catalogue track: rank a YouTube Music pool,
     * widen when confidence is low, then resolve the winner through the normal
     * extractor so the download stage reuses the winning client.
     *
     * [isActive] is polled between the legs. A cancel destroys the in-flight
     * yt-dlp process, which reads as a failed (empty) search here; without the
     * poll the widening leg and the extraction would spawn two more processes
     * that no later cancel can reach.
     */
    @CheckResult
    fun resolveMetadataTrack(
        metadata: Task.TypeInfo.MetadataTrack,
        taskKey: String,
        preferences: DownloadUtil.DownloadPreferences,
        isActive: () -> Boolean = { true },
        /** User-edited terms that replace the catalogue-built query. */
        queryOverride: String = "",
    ): Result<DownloadUtil.MetadataResolution> =
        runCatching {
            val effectiveMetadata = MetadataEnricher.enrichIfNeeded(metadata)
            if (!isActive()) return matchCanceled()
            val track =
                GhostEngine.SpotifyTrack(
                    title = effectiveMetadata.title,
                    artist = effectiveMetadata.artist,
                    album = effectiveMetadata.album,
                    durationMs = effectiveMetadata.durationMs,
                    authors = effectiveMetadata.authors,
                    language = effectiveMetadata.language,
                    isrc = effectiveMetadata.isrc,
                    cover = effectiveMetadata.cover,
                    trackNumber = effectiveMetadata.trackNumber,
                    trackId = effectiveMetadata.trackId,
                )
            val query =
                queryOverride.trim().takeIf { it.isNotBlank() }
                    ?: buildMetadataQuery(track, effectiveMetadata.provider)
            Log.i(TAG, "match query: $query")

            fun search(target: String, playlistEnd: Int? = null): List<PlaylistEntry> =
                DownloadUtil.getPlaylistOrVideoInfo(
                        playlistURL = target,
                        downloadPreferences = preferences,
                        silent = true,
                        processId = taskKey,
                        playlistEnd = playlistEnd,
                    )
                    .map { it as? PlaylistResult }
                    .getOrElse { null }
                    ?.entries
                    .orEmpty()

            val songsSearch = { q: String -> SpotifyBridge.musicSongs(q, MUSIC_POOL_SIZE) }
            var rankError: Throwable? = null
            // Audible must see the whole search pool: a full-book upload can
            // sit below rank 3, and a 12-part set needs more than 10 rows. The
            // gate supports up to 20 parts; 30 leaves room for duplicates.
            val audible = metadata.provider.equals("audible", ignoreCase = true)
            val poolLimit = if (audible) 30 else 3
            val widePool = if (audible) "ytsearch30" else "ytsearch10"

            // A floor rejection is a failed ranking, not a fatal error: the
            // plain-YouTube pool still needs its chance before the task fails.
            fun ranked(fetch: () -> List<PlaylistEntry>): List<GhostEngine.RankedCandidate> {
                val candidates = fetch()
                if (candidates.isEmpty()) return emptyList()
                return GhostEngine.rankCandidatesWithAlternatives(
                        track = track,
                        candidatesJson = DownloadUtil.jsonFormat.encodeToString(candidates),
                        // Audiobook matching is tuned at normal; strict is for songs.
                        strictness =
                            if (audible) minOf(RANKING_STRICTNESS.getInt(), 1)
                            else RANKING_STRICTNESS.getInt(),
                        topN = poolLimit,
                    )
                    .onFailure { rankError = it }
                    .getOrElse { emptyList() }
            }

            // The recording code finds the exact release when YouTube Music has
            // it; the ranker still checks title, artist and duration.
            val byIsrc =
                isrcQuery(effectiveMetadata, queryOverride)?.let { isrc ->
                    ranked {
                        musicSongEntries(isrc, songsSearch) {
                            musicVideoEntries(search(musicSongsUrl(isrc), playlistEnd = MUSIC_POOL_SIZE))
                        }
                    }
                }
            if (!isActive()) return matchCanceled()
            val ranked =
                byIsrc?.sortedByDescending { it.score }?.take(poolLimit)?.ifEmpty { null }
                    ?: matchBestCandidates(
                    isActive = isActive,
                    musicSearch = {
                        ranked {
                            if (audible) {
                                musicVideoEntries(search(musicSearchUrl(query), playlistEnd = MUSIC_POOL_SIZE))
                            } else {
                                val songsQuery = queryOverride.trim().ifBlank { buildMusicQuery(track) }
                                musicSongEntries(songsQuery, songsSearch) {
                                    musicVideoEntries(
                                        search(musicSongsUrl(songsQuery), playlistEnd = MUSIC_POOL_SIZE)
                                    )
                                }
                            }
                        }
                    },
                    wideSearch = { ranked { search("$widePool:$query") } },
                    limit = poolLimit,
                )

            // A canceled first leg degrades to an empty pool, so stop before
            // extraction spawns a process no later cancel can reach.
            if (!isActive()) return matchCanceled()

            // The flat search pool carries no track language; only the full extraction runs for picks.
            return resolveTrackCandidatesWithFallback(
                metadata = metadata,
                effectiveMetadata = effectiveMetadata,
                track = track,
                scQuery = queryOverride.trim().ifBlank { buildMusicQuery(track) },
                strictness =
                    if (audible) minOf(RANKING_STRICTNESS.getInt(), 1)
                    else RANKING_STRICTNESS.getInt(),
                poolLimit = poolLimit,
                isActive = isActive,
                initialRanked = ranked,
                rankError = rankError,
                searchSoundCloud = { target -> search(target) },
                rankSoundCloud = { entries -> ranked { entries } },
                fetchInfo = { url ->
                    DownloadUtil.fetchVideoInfoFromUrl(
                        url = url,
                        preferences = preferences,
                        taskKey = taskKey,
                    )
                },
                audibleGate = { candidates -> audibleGate(taskKey, track, candidates) },
                decideGatePick = { g, candidates -> DownloadUtil.decideGatePick(g, candidates) },
                toMatchCandidate = { c -> with(DownloadUtil) { c.toMatchCandidate() } },
                onLogNoSource = { reason, _ ->
                    Log.i(TAG, "${taskIdForLog(taskKey)} gate: no_source: ${redactUrls(reason)}")
                    TaskAuditLog.append(taskKey, "gate: no_source: $reason")
                },
                onLogMatch = { candidates, flagged -> logMatch(taskKey, track, candidates, flagged) },
            )
        }

    internal fun resolveTrackCandidatesWithFallback(
        metadata: Task.TypeInfo.MetadataTrack,
        effectiveMetadata: Task.TypeInfo.MetadataTrack,
        track: GhostEngine.SpotifyTrack,
        scQuery: String,
        strictness: Int,
        poolLimit: Int,
        isActive: () -> Boolean,
        initialRanked: List<GhostEngine.RankedCandidate>?,
        rankError: Throwable?,
        searchSoundCloud: (String) -> List<PlaylistEntry>,
        rankSoundCloud: (List<PlaylistEntry>) -> List<GhostEngine.RankedCandidate>,
        fetchInfo: (String) -> Result<VideoInfo>,
        audibleGate: (List<GhostEngine.RankedCandidate>) -> GhostEngine.AudibleGateResult?,
        decideGatePick: (GhostEngine.AudibleGateResult, List<GhostEngine.RankedCandidate>) -> DownloadUtil.GateDecision,
        toMatchCandidate: (GhostEngine.RankedCandidate) -> MatchCandidate,
        toPartCandidate: (GhostEngine.AudiblePart) -> MatchCandidate = { p -> with(DownloadUtil) { p.toMatchCandidate() } },
        onLogNoSource: (String, Boolean) -> Unit,
        onLogMatch: (List<MatchCandidate>, Boolean) -> Unit,
    ): Result<DownloadUtil.MetadataResolution> {
        val audible = metadata.provider.equals(AUDIBLE_PROVIDER, ignoreCase = true)

        fun resolvePickedCandidates(
            candidates: List<GhostEngine.RankedCandidate>
        ): Result<DownloadUtil.MetadataResolution> {
            if (!isActive()) return matchCanceled()
            val best = candidates.first()
            val gate = if (audible) audibleGate(candidates) else null
            var decision = gate?.let { decideGatePick(it, candidates) }
            var pick = decision?.pick ?: best
            var pickUrl = pick.url.ifBlank { "https://www.youtube.com/watch?v=" + pick.id }

            var resolved = fetchInfo(pickUrl).getOrElse { return Result.failure(it) }
            if (!isActive()) return matchCanceled()

            if (gate?.passed == true) {
                val audioLanguage = resolved.audioLanguage()
                if (audioLanguage.isNotBlank()) {
                    val enriched =
                        candidates.map { candidate ->
                            if (candidate.id == pick.id) {
                                candidate.copy(audioLanguage = audioLanguage)
                            } else {
                                candidate
                            }
                        }
                    val second = audibleGate(enriched)
                    if (second != null && !second.passed) {
                        val held2 = decideGatePick(second, enriched)
                        decision = held2
                        if (held2.pick.id != pick.id) {
                            pick = held2.pick
                            pickUrl =
                                pick.url.ifBlank { "https://www.youtube.com/watch?v=" + pick.id }
                            resolved = fetchInfo(pickUrl).getOrElse { return Result.failure(it) }
                            if (!isActive()) return matchCanceled()
                        } else {
                            pick = held2.pick
                        }
                    }
                }
            }

            val held = decision?.held == true
            val displayed =
                (listOf(pick) + candidates)
                    .distinctBy { it.url.ifBlank { it.id } }
                    .take(3)
            val matchCandidates = displayed.map(toMatchCandidate)
            val flagged = MatchOps.isLowConfidence(matchCandidates)
            onLogMatch(matchCandidates, flagged)
            val partPlan = if (held) decision?.parts.orEmpty().map(toPartCandidate) else emptyList()
            val match =
                MatchResult(
                        candidates = matchCandidates,
                        selectedUrl = if (held) "" else pickUrl,
                        selectedScore = if (held) 0.0 else pick.score,
                        flagged = flagged,
                    )
                    .let { base ->
                        if (!held) {
                            base
                        } else {
                            base.copy(
                                held = true,
                                expectedDurationMs = effectiveMetadata.durationMs,
                                gateReason = decision?.reason.orEmpty(),
                                parts = partPlan,
                            )
                        }
                    }
            return Result.success(DownloadUtil.MetadataResolution(resolved, match))
        }

        fun trySoundCloudFallback(): Result<DownloadUtil.MetadataResolution>? {
            if (audible || scQuery.isBlank() || !isActive()) return null
            val entries =
                runCatching { searchSoundCloud(soundCloudSearchTarget(scQuery)) }
                    .getOrDefault(emptyList())
            if (!isActive()) return matchCanceled()
            val filtered = filterSoundCloudEntries(entries, effectiveMetadata.durationMs)
            if (filtered.isEmpty()) return null
            val scRanked =
                runCatching { rankSoundCloud(filtered) }
                    .getOrDefault(emptyList())
                    .sortedByDescending { it.score }
                    .take(poolLimit)
            if (!isActive()) return matchCanceled()
            if (scRanked.isEmpty()) return null
            return resolvePickedCandidates(scRanked)
        }

        if (initialRanked.isNullOrEmpty()) {
            val scResult = trySoundCloudFallback()
            if (scResult != null && scResult.isSuccess) return scResult
            if (!isActive()) return matchCanceled()
            val skip = !audible && strictness >= 2
            val reason =
                if (skip) "no exact match"
                else
                    "no confident match for \"${track.title}\" by \"${track.artist}\"" +
                        (rankError?.message?.let { ": $it" } ?: "")
            onLogNoSource(reason, skip)
            return Result.success(noSourceResolution(effectiveMetadata, reason, skipped = skip))
        }

        val ytResult = resolvePickedCandidates(initialRanked)
        if (ytResult.isSuccess) return ytResult
        val ytError = ytResult.exceptionOrNull()!!
        if (ytError is YoutubeDL.CanceledException || ytError is CancellationException || !isActive()) {
            return ytResult
        }
        if (!audible && isSoundCloudFallbackError(ytError)) {
            val scResult = trySoundCloudFallback()
            if (scResult != null && scResult.isSuccess) return scResult
            if (!isActive()) return matchCanceled()
        }
        return Result.failure(ytError)
    }
}
