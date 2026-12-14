package com.sleeve.app.download.engine

import com.sleeve.app.util.DownloadUtil
import com.sleeve.app.util.PlaylistEntry
import com.sleeve.app.util.PlaylistResult
import com.sleeve.app.util.VideoInfo
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject

/**
 * Builds a playlist row by row from yt-dlp's `--flat-playlist -j` output, one JSON object per
 * line. A line without a playlist index is a single video, kept in [video].
 */
internal class PlaylistStream(private val url: String) {
    private val entries = ArrayList<PlaylistEntry>()
    private var title: String? = null
    private var uploader: String? = null
    private var channel: String? = null
    private var extractorKey: String? = null

    var video: VideoInfo? = null
        private set

    val size: Int
        get() = entries.size

    /** True when [line] added a row. */
    fun accept(line: String): Boolean {
        val text = line.trim()
        if (!text.startsWith("{")) return false
        val obj =
            runCatching { DownloadUtil.jsonFormat.parseToJsonElement(text).jsonObject }.getOrNull()
                ?: return false
        if (obj["playlist_index"].let { it == null || it is JsonNull }) {
            if (entries.isEmpty() && video == null) {
                video =
                    runCatching {
                            DownloadUtil.jsonFormat.decodeFromJsonElement(VideoInfo.serializer(), obj)
                        }
                        .getOrNull()
            }
            return false
        }
        val entry =
            runCatching {
                    DownloadUtil.jsonFormat.decodeFromJsonElement(PlaylistEntry.serializer(), obj)
                }
                .getOrNull() ?: return false
        if (entries.isEmpty()) {
            title = obj.text("playlist_title") ?: obj.text("playlist")
            uploader = obj.text("playlist_uploader")
            channel = obj.text("playlist_channel")
            extractorKey = obj.text("extractor_key")
        }
        entries += entry
        return true
    }

    fun snapshot(): PlaylistResult =
        PlaylistResult(
            uploader = uploader,
            channel = channel,
            title = title,
            type = "playlist",
            entries = entries.toList(),
            webpageUrl = url,
            originalUrl = url,
            extractorKey = extractorKey,
        )

    private fun JsonObject.text(key: String): String? =
        (get(key) as? JsonPrimitive)?.takeIf { it.isString }?.content
}
