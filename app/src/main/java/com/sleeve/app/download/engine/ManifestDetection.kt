package com.sleeve.app.download.engine

import com.sleeve.app.util.Format

/**
 * Recognises HLS/DASH manifests from URL structure, format metadata and
 * Content-Type instead of raw substrings. A plain file such as
 * `https://cdn.example.com/dashboard/clip.mp4` contains "dash" but is not a
 * manifest, and must not be declined by the Ghost or N_m3u8DL-RE lanes.
 */
internal object ManifestDetection {
    private val MANIFEST_EXTENSIONS = setOf("m3u8", "mpd", "m3u", "f4m", "isml")

    private val MANIFEST_CONTENT_TYPES =
        setOf(
            "application/vnd.apple.mpegurl",
            "application/x-mpegurl",
            "audio/mpegurl",
            "audio/x-mpegurl",
            "application/dash+xml",
            "application/vnd.ms-sstr+xml",
        )

    /** Query parameter names whose value can name the container. */
    private val MANIFEST_QUERY_KEYS =
        setOf("format", "type", "ext", "extension", "container", "output", "mime", "contenttype")

    private val MANIFEST_QUERY_VALUES = setOf("m3u8", "mpd", "m3u", "hls", "dash", "manifest", "f4m")

    private val FALSE_VALUES = setOf("", "0", "false", "no")

    /** [format] alone carries a manifest container or URL. */
    fun isManifestFormat(format: Format): Boolean {
        if (format.ext?.trim()?.lowercase() in MANIFEST_EXTENSIONS) return true
        return isManifestUrl(format.url)
    }

    /** Ghost candidate check, including the synthetic manifest extractor key. */
    fun isManifestCandidate(format: Format, extractorKey: String? = null): Boolean {
        if (extractorKey.equals("SleeveManifest", ignoreCase = true)) return true
        return isManifestFormat(format)
    }

    /** True when the URL path ends in a manifest extension or a query asks for one. */
    fun isManifestUrl(url: String?): Boolean {
        val raw = url?.trim().orEmpty()
        if (raw.isEmpty()) return false
        val withoutFragment = raw.substringBefore('#')
        val path = withoutFragment.substringBefore('?')
        val lastSegment = path.substringAfterLast('/').lowercase()
        val extension = lastSegment.substringAfterLast('.', missingDelimiterValue = "")
        if (extension in MANIFEST_EXTENSIONS) return true

        val query = withoutFragment.substringAfter('?', missingDelimiterValue = "")
        if (query.isEmpty()) return false
        return query.split('&').any { pair ->
            if (pair.isEmpty()) return@any false
            val key = pair.substringBefore('=').lowercase()
            val value = pair.substringAfter('=', missingDelimiterValue = "").lowercase()
            if (value in FALSE_VALUES) return@any false
            key in MANIFEST_QUERY_KEYS && value in MANIFEST_QUERY_VALUES ||
                key in setOf("hls", "dash", "m3u8", "mpd", "manifest") ||
                key.contains("manifest")
        }
    }

    /** True for HLS/DASH MIME types, ignoring parameters such as `; charset=utf-8`. */
    fun isManifestContentType(contentType: String?): Boolean {
        val mime = contentType?.substringBefore(';')?.trim()?.lowercase().orEmpty()
        return mime in MANIFEST_CONTENT_TYPES
    }
}
