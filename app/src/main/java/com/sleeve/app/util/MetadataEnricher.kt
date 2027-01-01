package com.sleeve.app.util

import com.sleeve.app.download.Task
import com.sleeve.app.download.engine.SsrfFilteringDns
import com.sleeve.app.download.engine.isSafeRemoteUrl
import java.net.URLEncoder
import java.text.Normalizer
import java.util.Locale
import java.util.concurrent.TimeUnit
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.abs
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import okhttp3.OkHttpClient
import okhttp3.Request

/**
 * Fail-open catalogue enrichment for non-Audible music tracks before matching.
 *
 * Queries public, unauthenticated Deezer Search and iTunes Search endpoints
 * with a short timeout and zero retries to fill missing matching fields
 * (`isrc`, `album`, `durationMs`, `cover`) without overwriting existing
 * catalogue values or holding a track when any network lookup fails.
 *
 * Search queries are title first (Deezer buries South Asian and Pakistani
 * songs behind a leading artist name), iTunes pins the US storefront and
 * rewrites its 100px artwork to 1200px. An iTunes hit seeds an album cache
 * (30 d) via the lookup endpoint so later songs of the same record enrich
 * offline; a bare miss caches for 24 h; errors and Deezer quota blocks
 * (HTTP 200 with error.code 800/4) never cache. One track's whole
 * enrichment must finish inside [TRACK_DEADLINE_MS].
 */
internal object MetadataEnricher {

    internal const val DEEZER_SEARCH_URL = "https://api.deezer.com/search"
    internal const val DEEZER_ISRC_URL = "https://api.deezer.com/track/isrc:"
    internal const val ITUNES_SEARCH_URL = "https://itunes.apple.com/search"
    internal const val REQUEST_TIMEOUT_MS = 3_500L
    /** One track's whole enrichment (identity lookup + both search legs) fits in this. */
    internal const val TRACK_DEADLINE_MS = 6_000L
    /** A seeded album answers for 30 days; a bare search miss for 24 hours. */
    internal const val ALBUM_HIT_TTL_MS = 30L * 24 * 3_600 * 1_000
    internal const val MISS_TTL_MS = 24L * 3_600 * 1_000
    private const val MAX_RESULTS = 5

    private val json = Json { ignoreUnknownKeys = true }

    private val defaultHttpClient: OkHttpClient by lazy {
        buildHttpClient(timeoutMs = REQUEST_TIMEOUT_MS, enforceSsrfDns = true)
    }

    internal fun buildHttpClient(
        timeoutMs: Long = REQUEST_TIMEOUT_MS,
        enforceSsrfDns: Boolean = true,
    ): OkHttpClient =
        OkHttpClient.Builder()
            .apply { if (enforceSsrfDns) dns(SsrfFilteringDns) }
            .retryOnConnectionFailure(false)
            .followRedirects(false)
            .followSslRedirects(false)
            .connectTimeout(timeoutMs, TimeUnit.MILLISECONDS)
            .readTimeout(timeoutMs, TimeUnit.MILLISECONDS)
            .callTimeout(timeoutMs, TimeUnit.MILLISECONDS)
            .build()

    internal data class Candidate(
        val title: String = "",
        val artist: String = "",
        val album: String = "",
        val durationMs: Long = 0L,
        val cover: String = "",
        val isrc: String = "",
        /** iTunes collectionId, 0 for non-iTunes candidates. */
        val collectionId: Long = 0L,
    )

    /** Albums and misses seen by the text-search legs. Errors are never cached. */
    internal interface EnrichmentCache {
        fun get(key: String): CacheEntry?

        fun put(key: String, entry: CacheEntry)
    }

    internal data class CacheEntry(
        val candidates: List<Candidate>,
        val cachedAtMs: Long,
        val miss: Boolean = false,
    )

    /** The process-wide cache the real app uses; tests inject their own. */
    internal class MemoryCache : EnrichmentCache {
        private val entries = ConcurrentHashMap<String, CacheEntry>()

        override fun get(key: String): CacheEntry? = entries[key]

        override fun put(key: String, entry: CacheEntry) {
            entries[key] = entry
        }
    }

    private val defaultCache: EnrichmentCache = MemoryCache()

    private val DEEZER_ISRC_FORMAT = Regex("^[A-Za-z0-9]+$")

    private val AUDIBLE_PROVIDER = "audible"
    private val ISRC_FORMAT = Regex("^[A-Z]{2}[A-Z0-9]{3}[0-9]{7}$")
    private val DIACRITICS = Regex("\\p{InCombiningDiacriticalMarks}+")
    private val NON_WORD = Regex("[^\\p{L}\\p{N}\\s]")
    private val BRACKETED_FEAT =
        Regex("""[\(\[](?:feat\.?|ft\.?|featuring|with)\b[^)\]]*[\)\]]""", RegexOption.IGNORE_CASE)
    private val TRAILING_FEAT =
        Regex("""\s+(?:feat\.?|ft\.?|featuring)\b.*$""", RegexOption.IGNORE_CASE)
    private val ARTIST_DELIMITERS =
        Regex("""\s*(?:,|;|&|\bx\b|\bfeat\.?\b|\bft\.?\b|\bfeaturing\b)\s*""", RegexOption.IGNORE_CASE)
    private val VERSION_MODIFIERS =
        setOf("remix", "live", "acoustic", "karaoke", "instrumental", "cover", "sped", "slowed", "demo")
    private val TRIBUTE_MARKERS = setOf("tribute", "karaoke", "cover")

    internal fun needsEnrichment(metadata: Task.TypeInfo.MetadataTrack): Boolean {
        if (metadata.provider.equals(AUDIBLE_PROVIDER, ignoreCase = true)) return false
        if (metadata.title.isBlank() || metadata.artist.isBlank()) return false
        return metadata.isrc.isBlank() || metadata.durationMs <= 0L
    }

    internal fun enrichIfNeeded(
        metadata: Task.TypeInfo.MetadataTrack,
        deezerBaseUrl: String = DEEZER_SEARCH_URL,
        deezerIsrcBaseUrl: String = DEEZER_ISRC_URL,
        itunesBaseUrl: String = ITUNES_SEARCH_URL,
        httpClient: OkHttpClient = defaultHttpClient,
        enforceSsrfCheck: Boolean = true,
        cache: EnrichmentCache = defaultCache,
        nowMs: Long = System.currentTimeMillis(),
        trackDeadlineMs: Long = TRACK_DEADLINE_MS,
    ): Task.TypeInfo.MetadataTrack {
        if (!needsEnrichment(metadata)) return metadata

        var current = metadata
        val startedAtMs = System.currentTimeMillis()
        fun deadlineReached() = System.currentTimeMillis() - startedAtMs >= trackDeadlineMs

        // A bare ISRC is an identity, not a search term: one Deezer lookup pins
        // the exact release (album, runtime) without any text matching, and its
        // runtime doubles as a second duration check for the ranker. Deezer
        // also exposes release_date, but the catalogue row has nowhere to keep
        // it, so it is not read.
        if (current.isrc.isNotBlank()) {
            val identityUrl = buildDeezerIsrcUrl(deezerIsrcBaseUrl, current.isrc)
            if (identityUrl != null) {
                fetchJson(identityUrl, httpClient, enforceSsrfCheck)
                    ?.let(::parseDeezerIsrcTrack)
                    ?.let { match ->
                        current = mergeMissingFields(current, match).copy(
                            deezerDurationMs = match.durationMs,
                        )
                    }
            }
        }

        // The text-search legs only run when the identity lookup left something
        // missing (or there was no ISRC to look up at all).
        if (current.isrc.isBlank() || needsFollowUp(current)) {
            val primaryArtist = extractArtists(current.artist).firstOrNull().orEmpty()
            // Title first: Deezer ranks a leading artist name above the song in
            // South Asian and Pakistani catalogues, which buried tracks like
            // Jal's Lamhay or Mansoor Ali Malangi's work. The title carries the
            // match, the artist only narrows it.
            val query = listOf(current.title, primaryArtist).filter { it.isNotBlank() }.joinToString(" ").trim()
            if (query.isNotBlank()) {
                if (!deadlineReached()) {
                    val deezerBody = fetchJson(buildDeezerUrl(deezerBaseUrl, query), httpClient, enforceSsrfCheck)
                    // An HTTP 200 carrying an error object is a Deezer quota
                    // block (code 800) or a rejected IP (code 4): transient,
                    // so the empty result is never cached as a miss.
                    if (deezerBody != null && !isDeezerQuotaError(deezerBody)) {
                        pickBestCandidate(current, parseDeezerCandidates(deezerBody))?.let { match ->
                            current = mergeMissingFields(current, match)
                        }
                    }
                }

                if (needsFollowUp(current) && !deadlineReached()) {
                    current =
                        enrichViaItunes(
                            current,
                            itunesBaseUrl,
                            query,
                            cache,
                            nowMs,
                            httpClient,
                            enforceSsrfCheck,
                        )
                }
            }
        }

        return current
    }

    /**
     * The iTunes leg, behind the album cache. A seeded album answers offline;
     * a fresh miss (24 h) skips the search entirely; errors cache nothing.
     */
    private fun enrichViaItunes(
        metadata: Task.TypeInfo.MetadataTrack,
        itunesBaseUrl: String,
        query: String,
        cache: EnrichmentCache,
        nowMs: Long,
        httpClient: OkHttpClient,
        enforceSsrfCheck: Boolean,
    ): Task.TypeInfo.MetadataTrack {
        var current = metadata
        if (current.album.isNotBlank()) {
            val albumEntry = cache.get("album:" + normalizeText(current.album))
            if (albumEntry != null && !albumEntry.miss && nowMs - albumEntry.cachedAtMs <= ALBUM_HIT_TTL_MS) {
                pickBestCandidate(current, albumEntry.candidates)?.let { match ->
                    current = mergeMissingFields(current, match)
                }
                return current
            }
        }
        val missKey = "miss:" + normalizeText(query)
        val missEntry = cache.get(missKey)
        if (missEntry != null && missEntry.miss && nowMs - missEntry.cachedAtMs <= MISS_TTL_MS) {
            return current
        }

        val searchBody = fetchJson(buildItunesUrl(itunesBaseUrl, query), httpClient, enforceSsrfCheck)
        val searchCandidates = searchBody?.let(::parseItunesCandidates).orEmpty()
        val best = pickBestCandidate(current, searchCandidates)
        if (best == null) {
            if (searchBody != null) {
                // A body that parsed to nothing is a real miss; a failed or
                // malformed request is an error and never caches.
                cache.put(missKey, CacheEntry(emptyList(), nowMs, miss = true))
            }
            return current
        }
        current = mergeMissingFields(current, best)

        // Seed the album cache with the record's own track list, so the next
        // song of the same album enriches without touching the network.
        val seeded =
            if (best.collectionId > 0L) {
                fetchJson(
                    buildItunesLookupUrl(itunesBaseUrl, best.collectionId),
                    httpClient,
                    enforceSsrfCheck,
                )?.let(::parseItunesCandidates).orEmpty()
            } else {
                emptyList()
            }
        val albumCandidates = seeded.ifEmpty { searchCandidates }
        if (albumCandidates.isNotEmpty()) {
            val entry = CacheEntry(albumCandidates, nowMs)
            if (best.collectionId > 0L) {
                cache.put("albumid:" + best.collectionId, entry)
            }
            val albumName = current.album.ifBlank { best.album }
            if (albumName.isNotBlank()) {
                cache.put("album:" + normalizeText(albumName), entry)
            }
        }
        return current
    }

    internal fun buildDeezerIsrcUrl(baseUrl: String, isrc: String): String? {
        if (!DEEZER_ISRC_FORMAT.matches(isrc.trim())) return null
        return baseUrl + isrc.trim().uppercase(Locale.ROOT)
    }

    private fun needsFollowUp(metadata: Task.TypeInfo.MetadataTrack): Boolean =
        metadata.isrc.isBlank() ||
            metadata.durationMs <= 0L ||
            metadata.album.isBlank() ||
            metadata.cover.isBlank()

    internal fun buildDeezerUrl(baseUrl: String, query: String): String {
        val separator = if ('?' in baseUrl) '&' else '?'
        return "$baseUrl${separator}q=${urlEncode(query)}&limit=$MAX_RESULTS"
    }

    internal fun buildItunesUrl(baseUrl: String, query: String): String {
        val separator = if ('?' in baseUrl) '&' else '?'
        return "$baseUrl${separator}term=${urlEncode(query)}&media=music&entity=song&limit=$MAX_RESULTS&country=US"
    }

    /** The full track list of one album, used to seed the album cache. */
    internal fun buildItunesLookupUrl(baseUrl: String, collectionId: Long): String =
        "$baseUrl/lookup?id=$collectionId&entity=song"

    /**
     * Deezer answers HTTP 200 with an error object when this IP is over its
     * quota (code 800) or rejected (code 4). Transient by nature: callers
     * must not cache the empty result as a miss.
     */
    internal fun isDeezerQuotaError(body: String): Boolean {
        val obj = runCatching { json.parseToJsonElement(body).jsonObject }.getOrNull() ?: return false
        val error = obj["error"] as? JsonObject ?: return false
        val code =
            error["code"]?.jsonPrimitive?.longOrNull
                ?: error["code"]?.jsonPrimitive?.contentOrNull?.trim()?.toLongOrNull()
                ?: return false
        return code == 800L || code == 4L
    }

    private fun urlEncode(value: String): String =
        URLEncoder.encode(value, Charsets.UTF_8.name())

    private fun fetchJson(
        url: String,
        httpClient: OkHttpClient,
        enforceSsrfCheck: Boolean,
    ): String? {
        if (enforceSsrfCheck && !isSafeRemoteUrl(url)) return null
        return runCatching {
            val request =
                Request.Builder()
                    .url(url)
                    .header("User-Agent", "Sleeve/1.0")
                    .header("Accept", "application/json")
                    .build()
            httpClient.newCall(request).execute().use { response ->
                if (!response.isSuccessful) null else response.body?.string()
            }
        }.getOrNull()
    }

    internal fun parseDeezerCandidates(body: String): List<Candidate> {
        val data =
            runCatching { json.parseToJsonElement(body).jsonObject["data"]?.jsonArray }
                .getOrNull()
                ?: return emptyList()
        return data.mapNotNull { element ->
            val obj = element as? JsonObject ?: return@mapNotNull null
            val artistObj = obj["artist"] as? JsonObject
            val albumObj = obj["album"] as? JsonObject
            val title =
                obj["title"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
                    .ifBlank { obj["title_short"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty() }
            if (title.isBlank()) return@mapNotNull null
            val artist = artistObj?.get("name")?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
            val album = albumObj?.get("title")?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
            val durationSec = obj["duration"]?.jsonPrimitive?.longOrNull ?: 0L
            val durationMs = if (durationSec > 0L) durationSec * 1_000L else 0L
            val cover =
                listOf("cover_xl", "cover_big", "cover_medium", "cover")
                    .firstNotNullOfOrNull { key ->
                        albumObj?.get(key)?.jsonPrimitive?.contentOrNull?.trim()
                            ?.takeIf(::isSafeHttpsUrl)
                    }
                    .orEmpty()
            val isrc =
                normalizeIsrc(obj["isrc"]?.jsonPrimitive?.contentOrNull.orEmpty())
            Candidate(
                title = title,
                artist = artist,
                album = album,
                durationMs = durationMs,
                cover = cover,
                isrc = isrc,
            )
        }
    }

    /**
     * The one track Deezer's `/track/isrc:{isrc}` identity endpoint returns,
     * or null when the reply is an error object or carries no title.
     */
    internal fun parseDeezerIsrcTrack(body: String): Candidate? {
        val obj =
            runCatching { json.parseToJsonElement(body).jsonObject }
                .getOrNull()
                ?: return null
        if (obj["error"] != null) return null
        val title =
            obj["title"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
                .ifBlank { obj["title_short"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty() }
        if (title.isBlank()) return null
        val artistObj = obj["artist"] as? JsonObject
        val albumObj = obj["album"] as? JsonObject
        val durationSec = obj["duration"]?.jsonPrimitive?.longOrNull ?: 0L
        val cover =
            listOf("cover_xl", "cover_big", "cover_medium", "cover")
                .firstNotNullOfOrNull { key ->
                    albumObj?.get(key)?.jsonPrimitive?.contentOrNull?.trim()
                        ?.takeIf(::isSafeHttpsUrl)
                }
                .orEmpty()
        return Candidate(
            title = title,
            artist = artistObj?.get("name")?.jsonPrimitive?.contentOrNull?.trim().orEmpty(),
            album = albumObj?.get("title")?.jsonPrimitive?.contentOrNull?.trim().orEmpty(),
            durationMs = if (durationSec > 0L) durationSec * 1_000L else 0L,
            cover = cover,
            isrc = normalizeIsrc(obj["isrc"]?.jsonPrimitive?.contentOrNull.orEmpty()),
        )
    }

    internal fun parseItunesCandidates(body: String): List<Candidate> {
        val results =
            runCatching { json.parseToJsonElement(body).jsonObject["results"]?.jsonArray }
                .getOrNull()
                ?: return emptyList()
        return results.mapNotNull { element ->
            val obj = element as? JsonObject ?: return@mapNotNull null
            val title = obj["trackName"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
            if (title.isBlank()) return@mapNotNull null
            val artist = obj["artistName"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
            val album = obj["collectionName"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
            val durationMs = (obj["trackTimeMillis"]?.jsonPrimitive?.longOrNull ?: 0L).coerceAtLeast(0L)
            val collectionId = obj["collectionId"]?.jsonPrimitive?.longOrNull ?: 0L
            val cover =
                obj["artworkUrl100"]?.jsonPrimitive?.contentOrNull?.trim()
                    ?.takeIf(::isSafeHttpsUrl)
                    ?.replace("100x100bb", "1200x1200bb")
                    .orEmpty()
            Candidate(
                title = title,
                artist = artist,
                album = album,
                durationMs = durationMs,
                cover = cover,
                isrc = "",
                collectionId = collectionId,
            )
        }
    }

    internal fun mergeMissingFields(
        metadata: Task.TypeInfo.MetadataTrack,
        candidate: Candidate,
    ): Task.TypeInfo.MetadataTrack =
        metadata.copy(
            album = metadata.album.ifBlank { candidate.album },
            durationMs = if (metadata.durationMs > 0L) metadata.durationMs else candidate.durationMs,
            cover = metadata.cover.ifBlank { candidate.cover },
            isrc = metadata.isrc.ifBlank { candidate.isrc },
        )

    internal fun pickBestCandidate(
        metadata: Task.TypeInfo.MetadataTrack,
        candidates: List<Candidate>,
    ): Candidate? {
        var bestCandidate: Candidate? = null
        var bestScore = Double.NEGATIVE_INFINITY
        for (candidate in candidates) {
            val score = scoreAcceptableMatch(metadata, candidate) ?: continue
            if (score > bestScore) {
                bestScore = score
                bestCandidate = candidate
            }
        }
        return bestCandidate
    }

    /**
     * Returns a ranking score when [candidate] strictly matches title, primary
     * artist, and duration (when known), or `null` when the candidate is too
     * uncertain to trust.
     */
    internal fun scoreAcceptableMatch(
        metadata: Task.TypeInfo.MetadataTrack,
        candidate: Candidate,
    ): Double? {
        if (!titlesMatch(metadata.title, candidate.title)) return null
        if (!artistsMatch(metadata.artist, candidate.artist)) return null
        if (metadata.durationMs > 0L && candidate.durationMs > 0L) {
            // Strict +-3 s: these candidates carry no ISRC, and an upload
            // further from the catalogue runtime is a different recording.
            if (abs(metadata.durationMs - candidate.durationMs) > 3_000L) return null
        }

        var score = 0.0
        if (normalizeText(metadata.title) == normalizeText(candidate.title)) score += 40.0 else score += 20.0
        if (candidate.isrc.isNotBlank()) score += 30.0
        if (candidate.album.isNotBlank()) {
            // Album tie-break: an exact record match outranks a same-song
            // candidate from a different release.
            score +=
                if (metadata.album.isNotBlank() &&
                    normalizeText(candidate.album) == normalizeText(metadata.album)
                ) {
                    10.0
                } else {
                    4.0
                }
        }
        if (candidate.cover.isNotBlank()) score += 5.0
        if (metadata.durationMs > 0L && candidate.durationMs > 0L) {
            val diffSec = abs(metadata.durationMs - candidate.durationMs) / 1000.0
            score += (15.0 - diffSec).coerceAtLeast(0.0)
        }
        return score
    }

    private fun titlesMatch(expectedTitle: String, candidateTitle: String): Boolean {
        val expectedAllTokens = tokenize(expectedTitle)
        val candidateAllTokens = tokenize(candidateTitle)
        if (expectedAllTokens.isEmpty() || candidateAllTokens.isEmpty()) return false

        // Reject live/remix/cover/instrumental mismatches unless the catalogue track asks for them.
        val expectedModifiers = expectedAllTokens.intersect(VERSION_MODIFIERS)
        val candidateModifiers = candidateAllTokens.intersect(VERSION_MODIFIERS)
        if ((candidateModifiers - expectedModifiers).isNotEmpty()) return false

        val expectedCoreTokens = tokenize(stripFeature(expectedTitle)).ifEmpty { expectedAllTokens }
        val candidateCoreTokens = tokenize(stripFeature(candidateTitle)).ifEmpty { candidateAllTokens }

        if (expectedCoreTokens == candidateCoreTokens) return true

        val expectedSet = expectedCoreTokens.toSet()
        val candidateSet = candidateCoreTokens.toSet()
        val intersection = expectedSet.intersect(candidateSet).size
        val union = expectedSet.union(candidateSet).size
        val jaccard = intersection.toDouble() / union.coerceAtLeast(1)
        if (jaccard >= 0.75) return true

        val minSize = minOf(expectedSet.size, candidateSet.size)
        val maxSize = maxOf(expectedSet.size, candidateSet.size)
        val ratio = minSize.toDouble() / maxSize.coerceAtLeast(1)
        return (expectedSet.all { it in candidateSet } || candidateSet.all { it in expectedSet }) && ratio >= 0.6
    }

    private fun artistsMatch(expectedArtist: String, candidateArtist: String): Boolean {
        val expectedArtists = extractArtists(expectedArtist)
        val candidateArtists = extractArtists(candidateArtist)
        val primary = expectedArtists.firstOrNull()?.takeIf { it.isNotBlank() } ?: return false
        if (candidateArtists.isEmpty()) return false

        val expectedAllTokens = tokenize(expectedArtist).toSet()
        val candidateAllTokens = tokenize(candidateArtist).toSet()
        if ((candidateAllTokens.intersect(TRIBUTE_MARKERS) - expectedAllTokens.intersect(TRIBUTE_MARKERS)).isNotEmpty()) {
            return false
        }

        val primaryTokens = tokenize(primary).toSet()
        if (primaryTokens.isEmpty()) return false

        return candidateArtists.any { cand ->
            val candNorm = normalizeText(cand)
            val primaryNorm = normalizeText(primary)
            if (candNorm == primaryNorm) return@any true
            val candTokens = tokenize(cand).toSet()
            if (candTokens.isEmpty()) return@any false
            primaryTokens.all { it in candTokens } && candTokens.size <= primaryTokens.size + 2
        }
    }

    private fun extractArtists(raw: String): List<String> =
        raw.split(ARTIST_DELIMITERS)
            .map { normalizeText(it) }
            .filter { it.isNotBlank() }

    private fun stripFeature(raw: String): String =
        raw.replace(BRACKETED_FEAT, " ").replace(TRAILING_FEAT, " ")

    private fun tokenize(raw: String): List<String> =
        normalizeText(raw).split(' ').filter { it.isNotBlank() }

    private fun normalizeText(raw: String): String {
        val decomposed = Normalizer.normalize(raw, Normalizer.Form.NFKD)
        return DIACRITICS.replace(decomposed, "")
            .lowercase(Locale.ROOT)
            .let { NON_WORD.replace(it, " ") }
            .replace(Regex("\\s+"), " ")
            .trim()
    }

    private fun normalizeIsrc(raw: String): String {
        val cleaned = raw.trim().replace("-", "").uppercase(Locale.ROOT)
        return if (ISRC_FORMAT.matches(cleaned)) cleaned else ""
    }

    private fun isSafeHttpsUrl(url: String): Boolean =
        url.startsWith("https://", ignoreCase = true)
}
