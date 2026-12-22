package com.sleeve.app.util

import com.sleeve.app.R

/**
 * Pure decisions behind the configure sheet and the format picker. Kept out of the composables so
 * the rules that regressed on device — the download type winning over sticky preferences, the
 * section order, and what "Suggested" resolves to — are covered by unit tests.
 */
object FormatSelectionPolicy {

    const val NOT_SELECTED = -1

    /** Format sections in the order the picker renders them. */
    enum class Section {
        Video,
        VideoWithoutAudio,
        Audio,
    }

    /** What a freshly opened configure sheet starts with, before the user touches a chip. */
    data class SessionOptions(val convertAudio: Boolean, val splitByChapter: Boolean)

    fun audioOnly(selectedType: DownloadType?): Boolean = selectedType == DownloadType.Audio

    fun showsAudioConversion(selectedType: DownloadType?): Boolean = audioOnly(selectedType)

    /**
     * A new sheet always starts the split toggle off and only inherits the Settings conversion
     * choice for the Audio type. The chips change this session's task, never the Settings value.
     */
    fun sessionOptions(selectedType: DownloadType?, settingsConvertAudio: Boolean): SessionOptions =
        SessionOptions(
            convertAudio = audioOnly(selectedType) && settingsConvertAudio,
            splitByChapter = false,
        )

    /** Audio split yields tracks; a video split yields files, so the chip says so. */
    fun splitToggleLabel(selectedType: DownloadType?): Int =
        if (audioOnly(selectedType)) R.string.split_chapters_toggle
        else R.string.split_by_chapters_toggle

    sealed interface VideoOnlyAudioPair {
        data class AudioOnly(val index: Int) : VideoOnlyAudioPair

        data class MuxedVideo(val index: Int) : VideoOnlyAudioPair

        data object None : VideoOnlyAudioPair
    }

    fun sectionOrder(
        audioOnly: Boolean,
        hasVideoAudio: Boolean,
        hasVideoOnly: Boolean,
        hasAudioOnly: Boolean,
    ): List<Section> =
        if (audioOnly) {
            when {
                hasAudioOnly -> listOf(Section.Audio)
                hasVideoAudio -> listOf(Section.Video)
                hasVideoOnly -> listOf(Section.VideoWithoutAudio)
                else -> emptyList()
            }
        } else {
            buildList {
                if (hasVideoAudio) add(Section.Video)
                if (hasVideoOnly) add(Section.VideoWithoutAudio)
                if (hasAudioOnly) add(Section.Audio)
            }
        }

    /** The audio track that pairs with a silent video selection: the user's choice first. */
    fun audioPairIndex(
        selected: List<Int>,
        audioOnlyFormats: List<Format>,
        video: Format? = null,
        mp4Output: Boolean = false,
    ): Int =
        selected.firstOrNull { it in audioOnlyFormats.indices }
            ?: bestAudioIndex(audioOnlyFormats, mp4Output || video?.ext.equals("mp4", true))

    /**
     * Resolves how a video-only selection obtains audio: prefers an audio-only track, falls
     * back to an audio-bearing muxed format from [videoAudioFormats] when no audio-only track
     * exists, and returns [VideoOnlyAudioPair.None] only when no stream carries audio.
     */
    fun resolveAudioPair(
        selected: List<Int>,
        audioOnlyFormats: List<Format>,
        videoAudioFormats: List<Format>,
        video: Format? = null,
        mp4Output: Boolean = false,
    ): VideoOnlyAudioPair {
        val audioIndex = audioPairIndex(selected, audioOnlyFormats, video, mp4Output)
        if (audioIndex != NOT_SELECTED) return VideoOnlyAudioPair.AudioOnly(audioIndex)
        val audioBearingMuxed =
            videoAudioFormats.withIndex()
                .filter { it.value.containsAudio() }
                .takeIf { it.isNotEmpty() }
                ?.let { candidates ->
                    val preferMp4 = mp4Output || video?.ext.equals("mp4", true)
                    val matching =
                        if (preferMp4) {
                            candidates.filter { it.value.ext.equals("mp4", true) }.ifEmpty { candidates }
                        } else {
                            candidates
                        }
                    matching.maxWithOrNull(compareBy { bitrateOf(it.value) })?.index
                }
        return if (audioBearingMuxed != null) {
            VideoOnlyAudioPair.MuxedVideo(audioBearingMuxed)
        } else {
            VideoOnlyAudioPair.None
        }
    }

    fun audioConvertChipLabelRes(convertAudio: Boolean, audioConvertFormat: Int): Int =
        if (convertAudio && audioConvertFormat == CONVERT_M4A) {
            R.string.audio_source_m4a
        } else {
            R.string.audio_source_mp3
        }

    /**
     * The highest-bitrate audio track. When the result is an MP4 (an MP4 video, or the
     * Compatible speed and Prefer MP4 settings), AAC-family tracks win if there are any, so
     * the merge copies instead of failing or re-encoding Opus into an MP4.
     */
    fun bestAudioIndex(audioOnlyFormats: List<Format>, mp4Output: Boolean): Int {
        if (mp4Output) {
            val friendly = audioOnlyFormats.filter(FormatLabels::isMp4Friendly)
            if (friendly.isNotEmpty()) {
                return audioOnlyFormats.indexOf(
                    friendly.maxWithOrNull(compareBy { bitrateOf(it) })
                )
            }
        }
        return bestAudioIndex(audioOnlyFormats)
    }

    fun bestAudioIndex(audioOnlyFormats: List<Format>): Int {
        var bestIndex = NOT_SELECTED
        var bestBitrate = Double.NEGATIVE_INFINITY
        audioOnlyFormats.forEachIndexed { index, format ->
            if (format.isAudioOnly() && bitrateOf(format) > bestBitrate) {
                bestIndex = index
                bestBitrate = bitrateOf(format)
            }
        }
        return bestIndex
    }

    /**
     * The picked download type wins; an audio-only format list is the fallback signal for callers
     * that never had a type (the playlist lane). A video pick never flips silently.
     */
    fun taskExtractsAudio(audioOnly: Boolean, formatList: List<Format>): Boolean =
        audioOnly || (formatList.any { it.isAudioOnly() } && formatList.none { it.containsVideo() })

    /**
     * The streams "Suggested" downloads: the extractor's own pick when it covers what the type
     * needs, otherwise the best matching video (+ audio) so the button is never stranded.
     */
    fun suggestedFormats(videoInfo: VideoInfo, audioOnly: Boolean): List<Format> {
        val formats = videoInfo.formats.orEmpty()
        if (formats.isEmpty()) return emptyList()

        val requested =
            videoInfo.requestedFormats.orEmpty().ifEmpty {
                videoInfo.requestedDownloads.orEmpty().flatMap {
                    it.requestedFormats.orEmpty().ifEmpty { listOf(it.toFormat()) }
                }
            }
        if (requested.isEmpty()) return fallbackFormats(formats, audioOnly)

        val requestedHasVideo = requested.any { it.containsVideo() }
        val requestedHasAudio = requested.any { it.containsAudio() }
        return when {
            audioOnly -> if (requestedHasAudio) requested else fallbackFormats(formats, audioOnly)
            requestedHasVideo && requestedHasAudio -> requested
            requestedHasVideo ->
                bestByAudioBitrate(formats.filter { it.isAudioOnly() })
                    ?.let { requested + it }
                    ?: requested
            formats.any { it.containsVideo() } -> fallbackFormats(formats, audioOnly)
            else -> requested
        }
    }

    private fun fallbackFormats(formats: List<Format>, audioOnly: Boolean): List<Format> {
        val bestAudio = bestByAudioBitrate(formats)
        if (audioOnly) {
            return listOfNotNull(
                bestAudio,
                bestVideo(formats.filter { it.containsVideo() && it.containsAudio() }),
                bestVideo(formats.filter { it.containsVideo() }),
            )
                .take(1)
        }
        bestVideo(formats.filter { it.containsVideo() && it.containsAudio() })?.let {
            return listOf(it)
        }
        val video = bestVideo(formats.filter { it.containsVideo() })
        return when {
            video != null && bestAudio != null -> listOf(video, bestAudio)
            video != null -> listOf(video)
            bestAudio != null -> listOf(bestAudio)
            else -> emptyList()
        }
    }

    private fun bestByAudioBitrate(formats: List<Format>): Format? =
        formats.filter { it.isAudioOnly() }.maxWithOrNull(compareBy { bitrateOf(it) })

    private fun bestVideo(formats: List<Format>): Format? =
        formats.maxWithOrNull(
            compareBy<Format> { it.height ?: 0.0 }
                .thenBy { it.fps ?: 0.0 }
                .thenBy { it.tbr ?: 0.0 }
        )

    private fun bitrateOf(format: Format): Double = format.abr ?: format.tbr ?: 0.0

    /**
     * The `-f` value for an explicit pick, or empty so yt-dlp keeps its own
     * sorter and live format list ("Suggested"). yt-dlp wants video streams
     * before audio in a merge expression, and stale ids must never travel.
     */
    fun formatIdString(formats: List<Format>, suggested: Boolean): String {
        if (suggested) return ""
        return formats
            .sortedBy { if (it.containsVideo()) 0 else 1 }
            .mapNotNull { it.formatId?.trim()?.takeIf(String::isNotEmpty) }
            .distinct()
            .joinToString(separator = "+")
    }

    /**
     * A merge is only needed when more than one audio track is in the list, or
     * a separate track has to be combined with a muxed video that already
     * carries its own audio.
     */
    fun mergeAudioStream(formatList: List<Format>): Boolean {
        val audioOnlyFormats = formatList.filter { it.isAudioOnly() }
        val videoFormats = formatList.filter { it.containsVideo() }
        return audioOnlyFormats.size > 1 ||
            (audioOnlyFormats.isNotEmpty() && videoFormats.any { it.containsAudio() })
    }

    /** A remembered type the sheet no longer offers falls back to a real tab. */
    fun fallbackType(selected: DownloadType, entries: List<DownloadType>): DownloadType? =
        if (selected in entries) selected else entries.firstOrNull()

    /** A clip needs a length to cut from; a zero or unknown duration cannot. */
    fun clippingAvailable(clipSettingEnabled: Boolean, duration: Double?): Boolean =
        clipSettingEnabled && (duration ?: 0.0) > 0.0

    /** Clipping and a chapter split produce different files; they cannot both run. */
    fun splitWithClips(splitSelected: Boolean, clips: List<VideoClip>): Boolean =
        splitSelected && clips.isEmpty()
}
