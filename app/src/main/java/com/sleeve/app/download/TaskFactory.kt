package com.sleeve.app.download

import androidx.annotation.CheckResult
import com.sleeve.app.database.objects.CommandTemplate
import com.sleeve.app.download.Task.DownloadState.Idle
import com.sleeve.app.download.Task.DownloadState.ReadyWithInfo
import com.sleeve.app.download.model.withSubtitleState
import com.sleeve.app.util.DownloadUtil.DownloadPreferences
import com.sleeve.app.util.Format
import com.sleeve.app.util.FormatSelectionPolicy
import com.sleeve.app.util.PlaylistEntry
import com.sleeve.app.util.PlaylistResult
import com.sleeve.app.util.VideoClip
import com.sleeve.app.util.VideoInfo
import java.util.UUID
import kotlin.math.roundToInt

object TaskFactory {
    /**
     * @return A [TaskWithState] with extra configurations made by user in the custom format
     *   selection page
     */
    @CheckResult
    fun createWithConfigurations(
        videoInfo: VideoInfo,
        formatList: List<Format>,
        videoClips: List<VideoClip>,
        splitByChapter: Boolean,
        convertAudio: Boolean,
        newTitle: String,
        selectedSubtitles: List<String>,
        selectedAutoCaptions: List<String>,
        audioOnly: Boolean = false,
        suggested: Boolean = false,
        basePreferences: DownloadPreferences = DownloadPreferences.createFromPreferences(),
    ): TaskWithState {
        val fileSize =
            formatList.fold(.0) { acc, format ->
                acc + (format.fileSize ?: format.fileSizeApprox ?: .0)
            }

        // A rename equal to the real title would still rewrite the filename
        // template, so only a genuine change is stored.
        val newTitleStored =
            newTitle.trim().takeIf { it.isNotEmpty() && it != videoInfo.title }.orEmpty()

        val info =
            videoInfo
                .run { if (fileSize != .0) copy(fileSize = fileSize) else this }
                .run { if (newTitleStored.isNotEmpty()) copy(title = newTitleStored) else this }

        val audioOnlyFormats = formatList.filter { it.isAudioOnly() }
        val videoFormats = formatList.filter { it.containsVideo() }
        // The picked download type wins; a hand-picked list is only a fallback
        // signal for callers that never had a type (the playlist lane).
        val extractsAudio = FormatSelectionPolicy.taskExtractsAudio(audioOnly, formatList)
        val mergeAudioStream = FormatSelectionPolicy.mergeAudioStream(formatList)
        val formatId = FormatSelectionPolicy.formatIdString(formatList, suggested)

        val subtitles =
            (selectedSubtitles + selectedAutoCaptions)
                .map { it.trim() }
                .filter { it.isNotBlank() }
        val subtitleLanguage = subtitles.joinToString(separator = ",")
        val autoSubtitle = selectedAutoCaptions.any { it.isNotBlank() }

        val preferences =
            basePreferences
                .run {
                    copy(
                        formatIdString = formatId,
                        videoClips = videoClips,
                        splitByChapter = splitByChapter,
                        newTitle = newTitleStored,
                        mergeAudioStream = mergeAudioStream,
                        extractAudio = extractsAudio,
                        convertAudio = convertAudio && extractsAudio,
                    )
                }
                .run {
                    if (subtitleLanguage.isNotEmpty()) {
                        withSubtitleState(
                            downloadSubtitle = true,
                            autoSubtitle = autoSubtitle,
                            subtitleLanguage = subtitleLanguage,
                        )
                    } else {
                        // The sheet's empty lists mean "no subtitles", not "keep
                        // whatever the global settings say".
                        withSubtitleState(
                            downloadSubtitle = false,
                            autoSubtitle = false,
                            subtitleLanguage = "",
                        )
                    }
                }

        val task = Task(url = info.originalUrl.toString(), preferences = preferences)
        val state =
            Task.State(
                downloadState = ReadyWithInfo,
                videoInfo = info,
                viewState =
                    Task.ViewState.fromVideoInfo(info = info)
                        .copy(videoFormats = videoFormats, audioOnlyFormats = audioOnlyFormats),
            )

        return TaskWithState(task, state)
    }

    /** @return List of [TaskWithState]s created from playlist items */
    @CheckResult
    fun createWithPlaylistResult(
        playlistUrl: String,
        indexList: List<Int>,
        playlistResult: PlaylistResult,
        preferences: DownloadPreferences,
    ): List<TaskWithState> {
        checkNotNull(playlistResult.entries)
        val indexEntryMap = indexList.associateWith { index -> playlistResult.entries[index - 1] }

        val taskList =
            indexEntryMap.map { (index, entry) ->
                val viewState =
                    Task.ViewState(
                        url = entry.url ?: "",
                        title = entry.title ?: "${playlistResult.title} - $index",
                        duration = entry.duration?.roundToInt() ?: 0,
                        uploader = entry.uploader ?: entry.channel ?: playlistResult.channel ?: "",
                        thumbnailUrl = (entry.thumbnails?.lastOrNull()?.url) ?: "",
                    )
                val ownUrl = entryOwnUrl(playlistUrl, entry)
                val task =
                    Task(
                        url = ownUrl ?: playlistUrl,
                        preferences = preferences,
                        type = Task.TypeInfo.Playlist(index, ownUrl = ownUrl != null),
                    )
                val state =
                    Task.State(
                        downloadState = Idle,
                        videoInfo = null,
                        viewState = viewState,
                        expectedVideoId = PlaylistPin.capture(playlistUrl, entry),
                    )
                TaskWithState(task, state)
            }

        return taskList
    }

    /**
     * The entry's own page, when yt-dlp listed the entry as a link it would follow itself
     * (_type url or url_transparent). Entries it resolved in place, such as an Instagram
     * carousel's media files or an X post's clips, stay on the list url and are picked by index.
     */
    internal fun entryOwnUrl(listUrl: String, entry: PlaylistEntry): String? {
        if (entry.type != "url" && entry.type != "url_transparent") return null
        val url = entry.url?.trim().orEmpty()
        val web = url.startsWith("https://", ignoreCase = true) || url.startsWith("http://", ignoreCase = true)
        return url.takeIf { web && it != listUrl.trim() }
    }

    /** The group a list is queued as, so its rows sit together like every other batch. */
    fun listBatch(result: PlaylistResult): BatchInfo =
        BatchInfo(
            id = UUID.randomUUID().toString(),
            title =
                result.title?.takeIf { it.isNotBlank() }
                    ?: result.originalUrl
                    ?: result.webpageUrl
                    ?: "Playlist",
            provider = result.extractorKey ?: "Playlist",
        )

    /** One job per picked entry of a list, all in [preferences]' format, as one batch. */
    @CheckResult
    fun createListJobs(
        listUrl: String,
        indexList: List<Int>,
        result: PlaylistResult,
        preferences: DownloadPreferences,
        numbering: Boolean,
    ): List<TaskWithState> =
        stampBatch(
            tasks = createWithPlaylistResult(listUrl, indexList, result, preferences),
            preferences = preferences,
            batch = listBatch(result),
            numbering = numbering,
        )

    /** Every entry of [result], which [task]'s plain link turned out to be, in its format. */
    @CheckResult
    internal fun splitIntoEntries(task: Task, result: PlaylistResult, numbering: Boolean): List<TaskWithState> {
        val count = result.entries.orEmpty().size
        if (count == 0) return emptyList()
        val all = (1..count).toList()
        // One entry is one job, not a batch of one.
        if (count == 1) return createWithPlaylistResult(task.url, all, result, task.preferences)
        return createListJobs(task.url, all, result, task.preferences, numbering)
    }

    /**
     * One task per selected catalogue track. The synthetic URL carries the batch id so repeat
     * downloads of the same playlist get distinct task ids; matching to YouTube happens later in
     * DownloaderV2.prepare().
     */
    @CheckResult
    fun createMetadataTasks(
        provider: String,
        playlistTitle: String,
        batchId: String,
        tracks: List<Task.TypeInfo.MetadataTrack>,
        preferences: DownloadPreferences,
    ): List<TaskWithState> {
        val batch =
            BatchInfo(id = batchId, title = playlistTitle.ifBlank { provider }, provider = provider)
        val audioPreferences = preferences.copy(extractAudio = true)
        return tracks.mapIndexed { position, track ->
            val metadata = track.copy(index = position)
            val task =
                Task(
                    url = "metadata://$provider/$batchId/$position",
                    type = metadata,
                    preferences = audioPreferences,
                    batch = batch,
                )
            val state =
                Task.State(
                    downloadState = Idle,
                    videoInfo = null,
                    viewState =
                        Task.ViewState(
                            url = "",
                            title = metadata.title,
                            uploader = metadata.artist,
                            duration = (metadata.durationMs / 1000L).toInt(),
                            thumbnailUrl = metadata.cover.ifBlank { null },
                        ),
                )
            TaskWithState(task, state)
        }
    }

    /**
     * The one place a custom-command task is born. Both user entry points (the
     * configure sheet and the task list's new-task sheet) run a template the
     * user picked; quick and metadata lanes never reach this.
     */
    @CheckResult
    fun createCustomCommand(
        url: String,
        template: CommandTemplate,
        preferences: DownloadPreferences = DownloadPreferences.createFromPreferences(),
    ): Task =
        Task(
            url = url,
            type = Task.TypeInfo.CustomCommand(template = template),
            preferences = preferences,
        )

    /** Tag yt-dlp playlist entries with the batch they were launched as. */
    @CheckResult
    fun stampBatch(
        tasks: List<TaskWithState>,
        preferences: DownloadPreferences,
        batch: BatchInfo,
        numbering: Boolean = false,
    ): List<TaskWithState> =
        tasks.map {
            val index = (it.task.type as? Task.TypeInfo.Playlist)?.index ?: 0
            val template =
                numberedTemplate(
                    template = preferences.outputTemplate,
                    index = index,
                    enabled = numbering,
                    splitByChapter = preferences.splitByChapter,
                    hasClips = preferences.videoClips.isNotEmpty(),
                )
            val stampedPreferences = preferences.copy(outputTemplate = template)
            it.copy(
                task =
                    Task(
                        url = it.task.url,
                        type = it.task.type,
                        preferences = stampedPreferences,
                        batch = batch,
                        origin = it.task.origin,
                    )
            )
        }

    /**
     * The live lane downloads each batch item with `--no-playlist`, so a
     * `%(playlist_index)` token would always render `NA`; the literal prefix is
     * stamped at enqueue instead, where the batch position is still known.
     */
    @CheckResult
    fun numberedTemplate(
        template: String,
        index: Int,
        enabled: Boolean,
        splitByChapter: Boolean = false,
        hasClips: Boolean = false,
    ): String {
        if (!enabled || index <= 0 || splitByChapter || hasClips) return template
        // These templates carry prefixes of their own; a number would corrupt them.
        if (template.contains("%(autonumber)")) return template
        if (template.contains("%(section_")) return template
        val cut = template.lastIndexOf('/')
        // Plain ASCII digits: "%02d".format() follows the device locale and
        // would emit non-ASCII numerals where those are in use.
        return template.substring(0, cut + 1) +
            index.toString().padStart(2, '0') +
            " - " +
            template.substring(cut + 1)
    }

    data class TaskWithState(val task: Task, val state: Task.State)
}
