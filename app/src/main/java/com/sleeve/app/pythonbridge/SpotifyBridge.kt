package com.sleeve.app.pythonbridge

import android.util.Log
import com.sleeve.app.ghostengine.GhostEngine
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.longOrNull

/** Catalogue metadata and candidate ranking through `sleeve_spotify.py`. */
object SpotifyBridge {
    private const val TAG = "GhostEngine"

    /** One Spotify resolve reply, including the strategy that produced it. */
    data class ResolvedPlaylist(
        val title: String,
        val tracks: List<GhostEngine.SpotifyTrack>,
        val totalTracks: Int = tracks.size,
        val truncated: Boolean = false,
        val source: String = "",
    )

    /** Largest album art of one song, for playlists whose listing carries none. */
    /** YouTube Music Songs search as candidate JSON ("[]" on any failure). */
    fun musicSongs(query: String, limit: Int): String =
        runCatching {
                ChaquopyGateway.ensureStarted()
                ChaquopyGateway.module(ChaquopyGateway.SPOTIFY_MODULE)
                    .callAttr("music_songs", query, limit)
                    .toString()
            }
            .getOrDefault("[]")

    fun coverFor(trackId: String): String =
        runCatching {
                ChaquopyGateway.ensureStarted()
                ChaquopyGateway.module(ChaquopyGateway.SPOTIFY_MODULE)
                    .callAttr("cover_for_track", trackId)
                    .toString()
            }
            .getOrDefault("")

    /**
     * Quality-ranked candidate picking (spotDL-adapted scoring): name/artist
     * fuzzy ratios, duration decay, forbidden-keyword penalties, "- Topic"
     * channel bonus. Candidates come from a flat ytsearch extraction.
     */
    fun rankCandidates(
        track: GhostEngine.SpotifyTrack,
        candidatesJson: String,
        strictness: Int = 1,
    ): Result<GhostEngine.RankedCandidate> =
        rankCandidatesWithAlternatives(track, candidatesJson, strictness).map { it.first() }

    /**
     * Same ranker, but keeps the top [topN] candidates with their reason
     * components so the task can cache them for the review sheet. Fails when
     * no candidate passes the floor, exactly like [rankCandidates].
     */
    fun rankCandidatesWithAlternatives(
        track: GhostEngine.SpotifyTrack,
        candidatesJson: String,
        strictness: Int = 1,
        topN: Int = 3,
    ): Result<List<GhostEngine.RankedCandidate>> =
        runCatching {
            ChaquopyGateway.ensureStarted()
            val trackJson = ChaquopyGateway.json.encodeToString(track)
            val reply =
                ChaquopyGateway.module(ChaquopyGateway.SPOTIFY_MODULE)
                    .callAttr("rank_candidates", trackJson, candidatesJson, strictness, topN)
                    .toString()
            val obj = ChaquopyGateway.json.parseToJsonElement(reply).jsonObject
            obj["rejected"]?.jsonArray?.forEach { el ->
                val r = el.jsonObject
                Log.i(
                    TAG,
                    "match rejected: ${r["title"]?.jsonPrimitive?.contentOrNull} — " +
                        r["reason"]?.jsonPrimitive?.contentOrNull,
                )
            }
            if (obj["ok"]?.jsonPrimitive?.content != "true") {
                error(obj["error"]?.jsonPrimitive?.content ?: "no candidate passed")
            }
            val ranked =
                (obj["candidates"]?.jsonArray ?: JsonArray(emptyList())).mapNotNull { el ->
                    runCatching {
                        val c = el.jsonObject
                        GhostEngine.RankedCandidate(
                            index = c["index"]?.jsonPrimitive?.content?.toIntOrNull() ?: 0,
                            id = c["id"]?.jsonPrimitive?.content ?: "",
                            url = c["url"]?.jsonPrimitive?.content ?: "",
                            title = c["title"]?.jsonPrimitive?.content ?: "",
                            score = c["score"]?.jsonPrimitive?.content?.toDoubleOrNull() ?: 0.0,
                            reasons =
                                c["reasons"]?.jsonArray?.mapNotNull {
                                    it.jsonPrimitive.contentOrNull
                                } ?: emptyList(),
                            // Absent on rankers older than the metadata
                            // contract; the defaults keep them decodable.
                            uploader = c["uploader"]?.jsonPrimitive?.contentOrNull ?: "",
                            channel = c["channel"]?.jsonPrimitive?.contentOrNull ?: "",
                            duration = c["duration"]?.jsonPrimitive?.longOrNull ?: 0L,
                        )
                    }.getOrNull()
                }
            if (ranked.isEmpty()) {
                error(obj["error"]?.jsonPrimitive?.content ?: "no candidate passed")
            }
            ranked
        }

    fun spotifyResolve(
        url: String,
        clientId: String,
        clientSecret: String,
    ): Result<ResolvedPlaylist> =
        runCatching {
                ChaquopyGateway.ensureStarted()
                ChaquopyGateway.module(ChaquopyGateway.SPOTIFY_MODULE)
                    .callAttr("resolve", url, clientId, clientSecret)
                    .toString()
            }
            .mapCatching { reply -> decodeSpotifyResolveReply(reply).getOrThrow() }

    internal fun decodeSpotifyResolveReply(reply: String): Result<ResolvedPlaylist> =
        runCatching {
            val obj = ChaquopyGateway.json.parseToJsonElement(reply).jsonObject
            if (obj["ok"]?.jsonPrimitive?.content != "true") {
                error(obj["error"]?.jsonPrimitive?.content ?: "spotify resolve failed")
            }
            val tracks =
                obj["tracks"]!!.jsonArray.mapNotNull { el ->
                    runCatching {
                        val t = el.jsonObject
                        GhostEngine.SpotifyTrack(
                            title = t["title"]!!.jsonPrimitive.content,
                            artist = t["artist"]?.jsonPrimitive?.content ?: "",
                            album = t["album"]?.jsonPrimitive?.content ?: "",
                            durationMs = t["durationMs"]?.jsonPrimitive?.longOrNull ?: 0L,
                            isrc = t["isrc"]?.jsonPrimitive?.contentOrNull.orEmpty(),
                            cover = t["cover"]?.jsonPrimitive?.contentOrNull.orEmpty(),
                            trackNumber = t["trackNumber"]?.jsonPrimitive?.intOrNull ?: 0,
                            trackId = t["trackId"]?.jsonPrimitive?.contentOrNull.orEmpty(),
                        )
                    }.getOrNull()
                }
            ResolvedPlaylist(
                title = obj["title"]?.jsonPrimitive?.content.orEmpty(),
                tracks = tracks,
                totalTracks = obj["totalTracks"]?.jsonPrimitive?.intOrNull ?: tracks.size,
                truncated = obj["truncated"]?.jsonPrimitive?.content == "true",
                source = obj["source"]?.jsonPrimitive?.contentOrNull.orEmpty(),
            )
        }
}
