package com.sleeve.app.download.model

import com.sleeve.app.util.ARIA2C
import com.sleeve.app.util.AUDIO_CONVERT
import com.sleeve.app.util.AUDIO_FORMAT
import com.sleeve.app.util.AUDIO_QUALITY
import com.sleeve.app.util.AUTO_SUBTITLE
import com.sleeve.app.util.AUTO_TRANSLATED_SUBTITLES
import com.sleeve.app.util.COMMAND_DIRECTORY
import com.sleeve.app.util.CONCURRENT
import com.sleeve.app.util.CONVERT_SUBTITLE
import com.sleeve.app.util.COOKIES
import com.sleeve.app.util.CROP_ARTWORK
import com.sleeve.app.util.DEBUG
import com.sleeve.app.util.DOWNLOAD_ARCHIVE
import com.sleeve.app.util.DeviceCapabilities
import com.sleeve.app.util.DownloadUtil
import com.sleeve.app.util.EMBED_METADATA
import com.sleeve.app.util.EMBED_SUBTITLE
import com.sleeve.app.util.EMBED_THUMBNAIL
import com.sleeve.app.util.EXPORT_M4B
import com.sleeve.app.util.EXTRACT_AUDIO
import com.sleeve.app.util.FORCE_IPV4
import com.sleeve.app.util.FORMAT_SORTING
import com.sleeve.app.util.GUARD_KNOWN_EXTRACTOR_HOSTS
import com.sleeve.app.util.KEEP_SUBTITLE_FILES
import com.sleeve.app.util.MERGE_OUTPUT_MKV
import com.sleeve.app.util.OUTPUT_TEMPLATE
import com.sleeve.app.util.PLAYLIST
import com.sleeve.app.util.PRIVATE_DIRECTORY
import com.sleeve.app.util.PRIVATE_MODE
import com.sleeve.app.util.PROXY
import com.sleeve.app.util.PROXY_URL
import com.sleeve.app.util.PreferenceUtil
import com.sleeve.app.util.PreferenceUtil.getBoolean
import com.sleeve.app.util.PreferenceUtil.getInt
import com.sleeve.app.util.PreferenceUtil.getString
import com.sleeve.app.util.RATE_LIMIT
import com.sleeve.app.util.RESTRICT_FILENAMES
import com.sleeve.app.util.SDCARD_DOWNLOAD
import com.sleeve.app.util.SDCARD_URI
import com.sleeve.app.util.SORTING_FIELDS
import com.sleeve.app.util.SPLIT_BY_CHAPTER
import com.sleeve.app.util.SPONSORBLOCK
import com.sleeve.app.util.SUBDIRECTORY_EXTRACTOR
import com.sleeve.app.util.SUBDIRECTORY_PLAYLIST_TITLE
import com.sleeve.app.util.SUBTITLE
import com.sleeve.app.util.SUBTITLE_LANGUAGE
import com.sleeve.app.util.SpeedMode
import com.sleeve.app.util.THUMBNAIL
import com.sleeve.app.util.USER_AGENT
import com.sleeve.app.util.USER_AGENT_STRING
import com.sleeve.app.util.USE_CUSTOM_AUDIO_PRESET

/**
 * Top-level alias for [DownloadUtil.DownloadPreferences].
 *
 * The `@Serializable` data class stays nested inside [DownloadUtil] because Kotlin forbids nested
 * `typealias` declarations inside `object`, and serialized task backups and existing callers
 * reference `DownloadUtil.DownloadPreferences` directly.
 */
typealias DownloadPreferences = DownloadUtil.DownloadPreferences

/**
 * Resolves [DownloadPreferences] snapshots from stored MMKV settings and provides pure preference
 * resolution helpers shared across download entry points.
 */
object DownloadPreferencesFactory {

    val EMPTY: DownloadPreferences =
        DownloadPreferences(
            extractAudio = false,
            createThumbnail = false,
            downloadPlaylist = false,
            subdirectoryExtractor = false,
            subdirectoryPlaylistTitle = false,
            commandDirectory = "",
            downloadSubtitle = false,
            embedSubtitle = false,
            keepSubtitle = false,
            subtitleLanguage = "",
            autoSubtitle = false,
            autoTranslatedSubtitles = false,
            convertSubtitle = 0,
            concurrentFragments = 0,
            sponsorBlock = false,
            sponsorBlockCategory = "",
            cookies = false,
            aria2c = false,
            useCustomAudioPreset = false,
            audioFormat = 0,
            audioQuality = 0,
            convertAudio = false,
            formatSorting = false,
            sortingFields = "",
            audioConvertFormat = 0,
            videoFormat = 0,
            formatIdString = "",
            videoResolution = 0,
            privateMode = false,
            rateLimit = false,
            maxDownloadRate = "",
            privateDirectory = false,
            cropArtwork = false,
            sdcard = false,
            sdcardUri = "",
            embedThumbnail = false,
            videoClips = emptyList(),
            splitByChapter = false,
            debug = false,
            proxy = false,
            proxyUrl = "",
            newTitle = "",
            userAgentString = "",
            outputTemplate = "",
            useDownloadArchive = false,
            embedMetadata = false,
            restrictFilenames = false,
            supportAv1HardwareDecoding = false,
            forceIpv4 = false,
            mergeAudioStream = false,
            mergeToMkv = false,
            galleryDirect = false,
            exportM4b = false,
        )

    internal fun shouldMergeToMkv(
        downloadSubtitle: Boolean,
        embedSubtitle: Boolean,
        mergeOutputMkv: Boolean,
    ): Boolean = (downloadSubtitle && embedSubtitle) || mergeOutputMkv

    internal fun resolveUserAgentString(
        customUserAgentEnabled: Boolean,
        storedUserAgent: () -> String,
    ): String = if (customUserAgentEnabled) storedUserAgent() else ""

    fun createFromPreferences(): DownloadPreferences {
        val downloadSubtitle = SUBTITLE.getBoolean()
        val embedSubtitle = EMBED_SUBTITLE.getBoolean()
        return DownloadPreferences(
            extractAudio = EXTRACT_AUDIO.getBoolean(),
            createThumbnail = THUMBNAIL.getBoolean(),
            downloadPlaylist = PLAYLIST.getBoolean(),
            subdirectoryExtractor = SUBDIRECTORY_EXTRACTOR.getBoolean(),
            subdirectoryPlaylistTitle = SUBDIRECTORY_PLAYLIST_TITLE.getBoolean(),
            commandDirectory = COMMAND_DIRECTORY.getString(),
            downloadSubtitle = downloadSubtitle,
            embedSubtitle = embedSubtitle,
            keepSubtitle = KEEP_SUBTITLE_FILES.getBoolean(),
            subtitleLanguage = SUBTITLE_LANGUAGE.getString(),
            autoSubtitle = AUTO_SUBTITLE.getBoolean(),
            autoTranslatedSubtitles = AUTO_TRANSLATED_SUBTITLES.getBoolean(),
            convertSubtitle = CONVERT_SUBTITLE.getInt(),
            concurrentFragments = SpeedMode.concurrentFragments(CONCURRENT.getInt()),
            sponsorBlock = SPONSORBLOCK.getBoolean(),
            sponsorBlockCategory = PreferenceUtil.getSponsorBlockCategories(),
            cookies = COOKIES.getBoolean(),
            aria2c = SpeedMode.aria2Allowed(SpeedMode.current(), ARIA2C.getBoolean()),
            useCustomAudioPreset = USE_CUSTOM_AUDIO_PRESET.getBoolean(),
            audioFormat = AUDIO_FORMAT.getInt(),
            audioQuality = AUDIO_QUALITY.getInt(),
            convertAudio = AUDIO_CONVERT.getBoolean(),
            formatSorting = FORMAT_SORTING.getBoolean(),
            sortingFields = SORTING_FIELDS.getString(),
            audioConvertFormat = PreferenceUtil.getAudioConvertFormat(),
            videoFormat = PreferenceUtil.getVideoFormat(),
            formatIdString = "",
            videoResolution = PreferenceUtil.getVideoResolution(),
            privateMode = PRIVATE_MODE.getBoolean(),
            rateLimit = RATE_LIMIT.getBoolean(),
            maxDownloadRate = PreferenceUtil.getMaxDownloadRate(),
            privateDirectory = PRIVATE_DIRECTORY.getBoolean(),
            cropArtwork = CROP_ARTWORK.getBoolean(),
            sdcard = SDCARD_DOWNLOAD.getBoolean(),
            sdcardUri = SDCARD_URI.getString(),
            embedThumbnail = EMBED_THUMBNAIL.getBoolean(),
            videoClips = emptyList(),
            splitByChapter = SPLIT_BY_CHAPTER.getBoolean(),
            debug = DEBUG.getBoolean(),
            proxy = PROXY.getBoolean(),
            proxyUrl = PROXY_URL.getString(),
            newTitle = "",
            userAgentString =
                resolveUserAgentString(
                    customUserAgentEnabled = USER_AGENT.getBoolean(),
                    storedUserAgent = { USER_AGENT_STRING.getString() },
                ),
            outputTemplate = OUTPUT_TEMPLATE.getString(),
            useDownloadArchive = DOWNLOAD_ARCHIVE.getBoolean(),
            embedMetadata = EMBED_METADATA.getBoolean(),
            restrictFilenames = RESTRICT_FILENAMES.getBoolean(),
            supportAv1HardwareDecoding = DeviceCapabilities.av1HardwareAccelerated(),
            forceIpv4 = FORCE_IPV4.getBoolean(),
            guardKnownExtractorHosts = GUARD_KNOWN_EXTRACTOR_HOSTS.getBoolean(),
            mergeAudioStream = false,
            mergeToMkv =
                shouldMergeToMkv(
                    downloadSubtitle = downloadSubtitle,
                    embedSubtitle = embedSubtitle,
                    mergeOutputMkv = MERGE_OUTPUT_MKV.getBoolean(),
                ),
            mergeOutputMkv = MERGE_OUTPUT_MKV.getBoolean(),
            galleryDirect = false,
            exportM4b = EXPORT_M4B.getBoolean(),
        )
    }

    internal fun withSubtitleState(
        preferences: DownloadPreferences,
        downloadSubtitle: Boolean,
        autoSubtitle: Boolean = preferences.autoSubtitle,
        subtitleLanguage: String = preferences.subtitleLanguage,
    ): DownloadPreferences {
        val explicitMkv =
            preferences.mergeOutputMkv ||
                (preferences.mergeToMkv && !(preferences.downloadSubtitle && preferences.embedSubtitle))
        return preferences.copy(
            downloadSubtitle = downloadSubtitle,
            autoSubtitle = autoSubtitle,
            subtitleLanguage = subtitleLanguage,
            mergeOutputMkv = explicitMkv,
            mergeToMkv =
                shouldMergeToMkv(
                    downloadSubtitle = downloadSubtitle,
                    embedSubtitle = preferences.embedSubtitle,
                    mergeOutputMkv = explicitMkv,
                ),
        )
    }
}

internal fun DownloadPreferences.withSubtitleState(
    downloadSubtitle: Boolean,
    autoSubtitle: Boolean = this.autoSubtitle,
    subtitleLanguage: String = this.subtitleLanguage,
): DownloadPreferences =
    DownloadPreferencesFactory.withSubtitleState(
        preferences = this,
        downloadSubtitle = downloadSubtitle,
        autoSubtitle = autoSubtitle,
        subtitleLanguage = subtitleLanguage,
    )
