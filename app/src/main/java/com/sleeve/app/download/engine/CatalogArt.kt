package com.sleeve.app.download.engine

import android.util.Log
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi

/** What a catalogue match knows about a song, written into the file after it downloads. */
internal data class CatalogTags(
    val title: String,
    val artist: String,
    val album: String,
    val track: Int,
    val coverUrl: String,
)

/**
 * Writes catalogue tags and the original album art into a downloaded audio file with
 * stream-copy ffmpeg, so the audio bytes are never re-encoded. The art replaces whatever
 * picture the download carried (the video thumbnail), which is why every format has its
 * own way in: an ID3 or MP4 attached picture, or a Vorbis picture comment for Opus and Ogg.
 */
internal object CatalogArt {
    private const val TAG = "CatalogArt"
    private const val MAX_COVER_BYTES = 6 * 1024 * 1024
    private val ATTACHED_PICTURE = setOf("mp3", "m4a", "mp4", "flac")
    private val VORBIS_PICTURE = setOf("opus", "ogg", "oga")

    fun supports(extension: String): Boolean =
        extension.lowercase() in ATTACHED_PICTURE || extension.lowercase() in VORBIS_PICTURE

    /** "jpg" or "png" by the picture's own bytes; null when it is neither. */
    fun imageKind(bytes: ByteArray): String? =
        when {
            bytes.size > 3 && bytes[0] == 0xFF.toByte() && bytes[1] == 0xD8.toByte() -> "jpg"
            bytes.size > 4 &&
                bytes[0] == 0x89.toByte() &&
                bytes[1] == 'P'.code.toByte() &&
                bytes[2] == 'N'.code.toByte() &&
                bytes[3] == 'G'.code.toByte() -> "png"
            else -> null
        }

    /** A FLAC picture block (front cover), the payload of a METADATA_BLOCK_PICTURE comment. */
    fun flacPicture(image: ByteArray, kind: String): ByteArray {
        val mime = if (kind == "png") "image/png" else "image/jpeg"
        val mimeBytes = mime.toByteArray(Charsets.US_ASCII)
        val out = java.io.ByteArrayOutputStream()
        fun int(value: Int) {
            out.write(value ushr 24)
            out.write(value ushr 16)
            out.write(value ushr 8)
            out.write(value)
        }
        int(3)
        int(mimeBytes.size)
        out.write(mimeBytes)
        int(0)
        repeat(4) { int(0) }
        int(image.size)
        out.write(image)
        return out.toByteArray()
    }

    private fun escape(value: String): String =
        buildString {
            value.forEach {
                if (it == '=' || it == ';' || it == '#' || it == '\\') append('\\')
                if (it == '\n') append("\\\n") else append(it)
            }
        }

    /** The ffmetadata file: every tag, plus the picture comment for Vorbis containers. */
    @OptIn(ExperimentalEncodingApi::class)
    fun ffmetadata(tags: CatalogTags, extension: String, image: ByteArray?, kind: String?): String =
        buildString {
            append(";FFMETADATA1\n")
            fun put(key: String, value: String) {
                if (value.isNotBlank()) append(key).append('=').append(escape(value.trim())).append('\n')
            }
            put("title", tags.title)
            put("artist", tags.artist)
            put("album_artist", tags.artist)
            put("album", tags.album)
            if (tags.track > 0) put("track", tags.track.toString())
            if (extension.lowercase() in VORBIS_PICTURE && image != null && kind != null) {
                put("METADATA_BLOCK_PICTURE", Base64.encode(flacPicture(image, kind)))
            }
        }

    /** Pure argument list, so the exact command is testable. */
    fun ffmpegArgs(
        ffmpeg: String,
        input: File,
        output: File,
        meta: File,
        cover: File?,
        extension: String,
    ): List<String> {
        val ext = extension.lowercase()
        val args = mutableListOf(ffmpeg, "-y", "-i", input.absolutePath)
        if (ext in ATTACHED_PICTURE && cover != null) {
            args += listOf("-i", cover.absolutePath, "-i", meta.absolutePath)
            args += listOf("-map", "0:a", "-map", "1:v", "-map_metadata", "2", "-c", "copy")
            args += listOf("-disposition:v:0", "attached_pic")
            args += listOf("-metadata:s:v", "title=Album cover", "-metadata:s:v", "comment=Cover (front)")
            if (ext == "mp3") args += listOf("-id3v2_version", "3")
        } else {
            // Opus and Ogg keep their tags on the audio stream. Without the second map the
            // download's own stream tags (the video title and its thumbnail picture) were
            // copied over and won, so the catalogue tags and cover silently disappeared.
            args += listOf("-i", meta.absolutePath, "-map", "0:a", "-map_metadata", "1")
            if (ext in VORBIS_PICTURE) args += listOf("-map_metadata:s:a", "1:g")
            args += listOf("-c", "copy")
        }
        args += output.absolutePath
        return args
    }

    /**
     * Embeds [tags] and [image] into [file] in place. Returns false, leaving the file as it
     * was, when the format is unsupported or ffmpeg fails.
     */
    fun embed(
        ffmpeg: String,
        environment: Map<String, String>,
        file: File,
        tags: CatalogTags,
        image: ByteArray?,
        /** Where the side files go: app storage, never a shared folder that may refuse them. */
        workDir: File? = null,
        logWarn: (String) -> Unit = { Log.w(TAG, it) },
        pageSizeBytes: Long? = systemPageSizeBytes(),
    ): Boolean {
        val ext = file.extension.lowercase()
        if (!file.isFile || !supports(ext)) return false
        // Starting the bundled libffmpeg.so on a 16 KB page-size device dies in the
        // dynamic linker (its webp libraries are 0x1000-aligned), so leave the file
        // untouched and let the caller record that the tags were not written.
        if (is16KbPageSize(pageSizeBytes)) {
            logWarn("catalogue tags skipped on a 16 KB page-size device")
            return false
        }
        val kind = image?.let(::imageKind)
        val usable = if (kind != null) image else null
        val dir = file.parentFile ?: return false
        val sideDir = workDir?.takeIf { it.isDirectory || it.mkdirs() } ?: dir
        val tmpOut = File(dir, file.nameWithoutExtension + ".art_tmp." + ext)
        val meta = File(sideDir, file.nameWithoutExtension + ".art_meta.txt")
        val coverFile =
            if (usable != null && ext in ATTACHED_PICTURE) {
                File(sideDir, file.nameWithoutExtension + ".art_cover." + kind).also { it.writeBytes(usable) }
            } else null
        return try {
            meta.writeText(ffmetadata(tags, ext, usable, kind))
            val process =
                ProcessBuilder(ffmpegArgs(ffmpeg, file, tmpOut, meta, coverFile, ext))
                    .apply {
                        environment().putAll(environment)
                        redirectErrorStream(true)
                    }
                    .start()
            process.inputStream.readBytes()
            val ok = process.waitFor() == 0 && tmpOut.length() > 0L && replaceFileSafely(tmpOut, file)
            ok
        } catch (_: Exception) {
            false
        } finally {
            tmpOut.delete()
            meta.delete()
            coverFile?.delete()
        }
    }

    /** The cover bytes over https, or null when it is not a small picture. */
    fun fetchCover(url: String): ByteArray? =
        runCatching {
                if (!url.startsWith("https://")) return null
                val connection = URL(url).openConnection() as HttpURLConnection
                connection.connectTimeout = 10_000
                connection.readTimeout = 15_000
                connection.instanceFollowRedirects = true
                try {
                    if (connection.responseCode != 200) return null
                    val bytes = connection.inputStream.use { it.readNBytesCapped(MAX_COVER_BYTES) }
                    bytes?.takeIf { imageKind(it) != null }
                } finally {
                    connection.disconnect()
                }
            }
            .getOrNull()

    private fun java.io.InputStream.readNBytesCapped(limit: Int): ByteArray? {
        val out = java.io.ByteArrayOutputStream()
        val buffer = ByteArray(16 * 1024)
        while (true) {
            val read = read(buffer)
            if (read < 0) break
            out.write(buffer, 0, read)
            if (out.size() > limit) return null
        }
        return out.toByteArray()
    }
}
