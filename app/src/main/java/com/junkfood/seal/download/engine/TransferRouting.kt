package com.junkfood.seal.download.engine

import com.junkfood.seal.util.Format

/**
 * Decisions shared by the Ghost and N_m3u8DL-RE rungs. Both write exactly one
 * stream and cannot mux anything themselves, so the handoff must stay away
 * from a silent video strand or an .mkv remux, and the folder must follow the
 * stream that was actually picked rather than the download-type flag.
 */
internal fun singleFormatHandOffAllowed(format: Format?, mergeToMkv: Boolean): Boolean =
    format != null && !mergeToMkv && !format.isVideoOnly()

internal fun selectedFormats(formatIdString: String, formats: List<Format>): List<Format> {
    val wanted =
        formatIdString.split('+').map { it.trim() }.filter { it.isNotBlank() }.toSet()
    if (wanted.isEmpty()) return emptyList()
    return formats.filter { it.formatId != null && it.formatId in wanted }
}

internal fun outputIsAudio(extractAudio: Boolean, selected: List<Format>): Boolean =
    extractAudio || (selected.isNotEmpty() && selected.all { it.isAudioOnly() })

private val BYTE_SIZE_REGEX =
    Regex("""^\s*([0-9]+(?:\.[0-9]+)?)\s*([KMGTP]?i?B)\s*$""", RegexOption.IGNORE_CASE)

/**
 * Parse a human-formatted byte count such as `12.5MB`, `125.40MiB`, or `512KiB`
 * into whole bytes. Returns null for blank or unrecognized strings.
 */
internal fun parseByteSize(raw: String): Long? {
    val match = BYTE_SIZE_REGEX.matchEntire(raw) ?: return null
    val amount = match.groupValues[1].toDoubleOrNull() ?: return null
    if (amount < 0.0 || !amount.isFinite()) return null
    val multiplier =
        when (match.groupValues[2].lowercase()) {
            "b" -> 1.0
            "kb" -> 1_000.0
            "kib" -> 1_024.0
            "mb" -> 1_000_000.0
            "mib" -> 1_048_576.0
            "gb" -> 1_000_000_000.0
            "gib" -> 1_073_741_824.0
            "tb" -> 1_000_000_000_000.0
            "tib" -> 1_099_511_627_776.0
            else -> return null
        }
    return (amount * multiplier).toLong()
}

internal enum class PreferredEngine {
    GHOST,
    NM3U8,
    YTDLP,
    REJECT_DRM,
}

/**
 * Selects the transfer engine from a pre-flight [StreamClassification].
 * DRM-protected streams fail fast, HLS/DASH manifests route to N_m3u8DL-RE,
 * range-capable progressive media routes to Ghost, and everything else falls
 * back to yt-dlp.
 */
internal fun routeForClassification(classification: StreamClassification): PreferredEngine =
    when (classification.kind) {
        StreamKind.DRM_PROTECTED -> PreferredEngine.REJECT_DRM
        StreamKind.HLS_MANIFEST,
        StreamKind.DASH_MANIFEST -> PreferredEngine.NM3U8
        StreamKind.DIRECT_PROGRESSIVE ->
            if (classification.acceptRanges) PreferredEngine.GHOST else PreferredEngine.YTDLP
        StreamKind.FALLBACK_YTDLP -> PreferredEngine.YTDLP
    }
