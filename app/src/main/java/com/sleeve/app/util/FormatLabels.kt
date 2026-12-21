package com.sleeve.app.util

import kotlin.math.roundToInt

/**
 * Plain-language labels for yt-dlp formats: "1080p60 · MP4 · 876 MB" instead of
 * "299 - 1920x1080 (1080p60) + 140 - audio only (medium)". Codec, bitrate and format id
 * stay available in the details view; nothing here reads them.
 */
object FormatLabels {
    enum class Kind {
        VideoWithSound,
        VideoOnly,
        AudioOnly,
        Other,
    }

    fun kind(format: Format): Kind =
        when {
            format.isAudioOnly() -> Kind.AudioOnly
            format.containsVideo() && format.isVideoOnly() -> Kind.VideoOnly
            format.containsVideo() -> Kind.VideoWithSound
            else -> Kind.Other
        }

    /** "1080p60" for video, "128 kbps" for audio, or what the site calls it; blank if unknown. */
    fun quality(format: Format): String {
        if (kind(format) == Kind.AudioOnly) {
            val rate = format.abr ?: format.tbr
            if (rate != null && rate > 0) return rate.roundToInt().toString() + " kbps"
            return format.formatNote.orEmpty().trim().replaceFirstChar { it.uppercase() }
        }
        val height = format.height?.roundToInt() ?: 0
        val base =
            when {
                height > 0 -> height.toString() + "p"
                else -> format.formatNote.orEmpty().trim()
            }
        val fps = format.fps?.roundToInt() ?: 0
        return if (height > 0 && fps > 30) base + fps else base
    }

    /** "MP4", "M4A", "WEBM"; blank when the extractor gave no extension. */
    fun container(format: Format): String =
        (format.ext ?: format.audioExt ?: format.videoExt).orEmpty().trim().uppercase()

    /** Bytes to show: the exact size, then the estimate, then bitrate times duration. */
    fun sizeBytes(format: Format, durationSeconds: Double): Double? {
        val known = format.fileSize ?: format.fileSizeApprox
        if (known != null && known > 0) return known
        val rate = format.tbr ?: return null
        val estimate = rate * durationSeconds * 125
        return estimate.takeIf { it > 0 }
    }

    /** Quality and container, without the size: what two cards can have in common. */
    fun base(format: Format): String =
        listOf(quality(format), container(format)).filter { it.isNotBlank() }.joinToString(" · ")

    /** One line a person can pick by: quality, container, size. [sizeText] is blank if unknown. */
    fun title(format: Format, sizeText: String): String =
        listOf(base(format), sizeText).filter { it.isNotBlank() }.joinToString(" · ")

    /** "H.264", "VP9", "AAC": the codec by the name people use; blank when the site gave none. */
    fun codecName(format: Format): String {
        val raw = (if (format.containsVideo()) format.vcodec else format.acodec).orEmpty()
        val codec = raw.lowercase().substringBefore('.').trim()
        return when {
            codec.isEmpty() || codec == "none" -> ""
            codec.startsWith("avc") || codec == "h264" -> "H.264"
            codec.startsWith("hev") || codec.startsWith("hvc") || codec == "h265" -> "H.265"
            codec.startsWith("vp09") || codec == "vp9" -> "VP9"
            codec.startsWith("vp8") -> "VP8"
            codec.startsWith("av01") || codec == "av1" -> "AV1"
            codec.startsWith("mp4a") -> "AAC"
            codec == "opus" -> "Opus"
            else -> codec.uppercase()
        }
    }

    /** Codec and bitrate for the card's second line; blank when neither is known. */
    fun detail(format: Format): String {
        val rate = format.tbr?.takeIf { it > 0 }
        val rateText =
            when {
                rate == null -> ""
                rate >= 1000 -> String.format(java.util.Locale.ROOT, "%.1f Mbps", rate / 1000)
                else -> rate.roundToInt().toString() + " kbps"
            }
        return listOf(codecName(format), rateText).filter { it.isNotBlank() }.joinToString(" · ")
    }

    /**
     * One [base] label per format that no other label in the list repeats. A clash is first
     * told apart by codec, then by format id (or position when the site gave no id), so the
     * same list always reads the same way and no two cards look identical.
     */
    fun distinctBases(formats: List<Format>): List<String> {
        fun disambiguate(labels: List<String>, suffix: (Int) -> String): List<String> {
            val counts = labels.groupingBy { it }.eachCount()
            return labels.mapIndexed { i, label ->
                if (counts.getValue(label) > 1) {
                    listOf(label, suffix(i)).filter { it.isNotBlank() }.joinToString(" · ")
                } else {
                    label
                }
            }
        }
        val byCodec = disambiguate(formats.map(::base)) { codecName(formats[it]) }
        return disambiguate(byCodec) { "#" + (formats[it].formatId?.takeIf(String::isNotBlank) ?: (it + 1).toString()) }
    }

    /**
     * The container a merge of [formats] ends up in: MP4 only when every part fits in it,
     * WEBM for VP9 or AV1 with Opus, MKV otherwise.
     */
    fun mergedContainer(formats: List<Format>): String {
        if (formats.size < 2) return formats.firstOrNull()?.let(::container).orEmpty()
        val exts = formats.map { it.ext.orEmpty().lowercase() }.toSet()
        return when {
            exts.all { it == "mp4" || it == "m4a" } -> "MP4"
            exts.all { it == "webm" } -> "WEBM"
            else -> "MKV"
        }
    }

    /** Title for the suggested pick: the video's quality, the merged container, the total size. */
    fun suggestedTitle(formats: List<Format>, sizeText: String): String {
        val lead = formats.firstOrNull { it.containsVideo() } ?: formats.firstOrNull()
        val parts =
            listOf(lead?.let(::quality).orEmpty(), mergedContainer(formats), sizeText)
        return parts.filter { it.isNotBlank() }.joinToString(" · ")
    }

    /** The audio track a silent video is paired with: AAC-family when the output is MP4. */
    fun isMp4Friendly(format: Format): Boolean =
        format.ext.orEmpty().lowercase() in setOf("m4a", "mp4") ||
            format.acodec.orEmpty().startsWith("mp4a")
}
