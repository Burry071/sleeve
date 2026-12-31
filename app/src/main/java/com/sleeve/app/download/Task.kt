package com.sleeve.app.download

import com.sleeve.app.database.objects.CommandTemplate
import com.sleeve.app.download.Task.TypeInfo
import com.sleeve.app.download.Task.ViewState
import com.sleeve.app.util.DownloadUtil
import com.sleeve.app.util.Format
import com.sleeve.app.util.VideoInfo
import com.sleeve.app.util.toHttpsUrl
import kotlin.math.roundToInt
import kotlinx.coroutines.Job
import kotlinx.serialization.Serializable
import kotlinx.serialization.Transient

private val TypeInfo.id: String
    get() =
        when (this) {
            is TypeInfo.CustomCommand -> "${template.id}_${template.name}"
            is TypeInfo.Playlist -> "$index"
            is TypeInfo.MetadataTrack -> "metadata:$index"
            TypeInfo.URL -> ""
        }

private fun makeId(url: String, type: TypeInfo, preferences: DownloadUtil.DownloadPreferences): String =
    "${url}_${type.id}_${preferences.hashCode()}"

@Serializable
data class BatchInfo(
    val id: String,
    val title: String,
    val provider: String,
)

/** Which lane produced the task. Runtime audit lines name it explicitly. */
@Serializable
enum class TaskOrigin {
    User,
    Quick,
}

/**
 * Why a task failed, when the failure has a known cause worth naming under the
 * title. Persisted, because `Error.throwable` is `@Transient` and a restored
 * error has none.
 */
@Serializable
enum class ErrorReason {
    PLAYLIST_SHIFTED,
    ALREADY_DOWNLOADED,
    LOGIN_REQUIRED,
    BOT_CHECK,
    RATE_LIMIT,
    STREAM_ENDED,
    STREAM_UPCOMING,
}

/**
 * A rider on a Completed state: the download succeeded, but one secondary
 * thing about it did not. Persisted (unlike `Error.throwable`) so a restored
 * card still explains itself.
 */
@Serializable
enum class CompletedNote {
    /** The chaptered `.m4b` export failed; the audio file was kept. */
    M4B_NOT_EXPORTED,
    /** FFmpeg metadata embedding failed; the media file was kept as downloaded. */
    METADATA_NOT_EMBEDDED,
}

@Serializable
data class Task(
    val url: String,
    val type: TypeInfo = TypeInfo.URL,
    val preferences: DownloadUtil.DownloadPreferences,
    val batch: BatchInfo? = null,
    val origin: TaskOrigin = TaskOrigin.User,
    val id: String = makeId(url, type, preferences),
) : Comparable<Task> {

    val timeCreated: Long = System.currentTimeMillis()

    /**
     * Cookie state as it will actually reach yt-dlp. Quick mode is a fence, so
     * it always reports none regardless of the stored preference.
     */
    val cookieAudit: String
        get() =
            when {
                origin == TaskOrigin.Quick -> "cookies: none (quick mode)"
                preferences.cookies -> "cookies: on (user pref)"
                else -> "cookies: none (user pref)"
            }

    /** Stable Compose list key: ids can repeat across batches of the same playlist. */
    val uiKey: String
        get() = "$id#${batch?.id ?: ""}"

    /** Batch songs report progress through one playlist notification instead. */
    val usesOwnNotification: Boolean
        get() = batch == null

    /**
     * True when both tasks would download the same thing, regardless of which
     * batch queued them. Each playlist submission gets a fresh batch id, so
     * plain equality cannot spot a second submission of work already in flight.
     * Catalogue tracks embed the batch id in their synthetic URL, so they are
     * compared by matched-track identity instead.
     */
    fun isSameWork(other: Task): Boolean {
        if (preferences != other.preferences) return false
        if (type is TypeInfo.MetadataTrack && other.type is TypeInfo.MetadataTrack) {
            return type == other.type
        }
        return url == other.url && type == other.type
    }

    override fun compareTo(other: Task): Int {
        return timeCreated.compareTo(other.timeCreated)
    }

    @Serializable
    sealed interface TypeInfo {

        /**
         * Item [index] of a list. With [ownUrl] the task url is the item's own page, fetched on
         * its own; without it the url is the list and yt-dlp picks the item by index.
         */
        @Serializable data class Playlist(val index: Int = 0, val ownUrl: Boolean = false) : TypeInfo

        @Serializable data class CustomCommand(val template: CommandTemplate) : TypeInfo

        @Serializable
        data class MetadataTrack(
            val index: Int = 0,
            val provider: String = "",
            val title: String = "",
            val artist: String = "",
            val album: String = "",
            val durationMs: Long = 0L,
            val authors: String = "",
            val language: String = "",
            /**
             * The URL is one verified upload, not a catalogue entry to search
             * for. A split part carries its own video URL, so resolution goes
             * straight to extraction instead of re-running the book search
             * (which would gate the part as if it were the whole book).
             * Appended last so every positional caller still compiles.
             */
            val directUrl: Boolean = false,
            /** Recording code from the catalogue; pinned to its release via a Deezer identity lookup. */
            val isrc: String = "",
            /** Largest album art URL from the catalogue; blank when it had none. */
            val cover: String = "",
            val trackNumber: Int = 0,
            /** Catalogue id of the song, used to look up art a playlist listing lacks. */
            val trackId: String = "",
            /**
             * Runtime the Deezer ISRC identity lookup reported, in ms. A
             * second duration check for the ranker: strict music matching
             * refuses uploads more than 4 s away from it. 0 when unknown.
             * Appended last so older backups decode.
             */
            val deezerDurationMs: Long = 0L,
        ) : TypeInfo

        @Serializable data object URL : TypeInfo
    }

    @Serializable
    data class State(
        val downloadState: DownloadState,
        val videoInfo: VideoInfo?,
        val viewState: ViewState,
        val match: MatchResult? = null,
        /**
         * The video a playlist item was enqueued for, when its fetch resolves
         * by index. Appended last with a default so older backups decode.
         */
        val expectedVideoId: String? = null,
        /**
         * A one-line notice about the item itself (a live capture is saving
         * what has aired so far). Set at the ReadyWithInfo transition; null
         * for every ordinary item. Appended last with a default so older
         * backups decode.
         */
        val notice: String? = null,
    )

    @Serializable
    sealed interface DownloadState {

        interface Cancelable {
            val job: Job
            val taskId: String
            val action: RestartableAction
        }

        interface Restartable {
            val action: RestartableAction
        }

        /**
         * Scheduler preference between the two runnable states only. A
         * [ReadyWithInfo] task already has its info and can start at once, so it
         * goes before a fresh [Idle] one. Every other state is not picked.
         */
        val schedulerRank: Int
            get() =
                when (this) {
                    ReadyWithInfo -> 0
                    Idle -> 1
                    else -> 2
                }

        /** Card order in the downloads list: active first, finished last. */
        val displayRank: Int
            get() =
                when (this) {
                    is Running -> 0
                    ReadyWithInfo -> 1
                    is FetchingInfo -> 2
                    Idle -> 3
                    is Canceled -> 4
                    is Error -> 5
                    is Completed -> 6
                }

        /** Short name for audit lines; never shown to the user. */
        val label: String
            get() =
                when (this) {
                    is Running -> "running"
                    ReadyWithInfo -> "ready"
                    is FetchingInfo -> "fetching"
                    Idle -> "idle"
                    is Canceled -> "canceled"
                    is Error -> "error"
                    is Completed -> "completed"
                }

        @Serializable data object Idle : DownloadState

        @Serializable
        data class FetchingInfo(
            @Transient override val job: Job = Job(),
            override val taskId: String,
        ) : DownloadState, Cancelable {
            override val action: RestartableAction = RestartableAction.FetchInfo
        }

        @Serializable data object ReadyWithInfo : DownloadState

        @Serializable
        data class Running(
            @Transient override val job: Job = Job(),
            override val taskId: String,
            val progress: Float = PROGRESS_INDETERMINATE,
            val progressText: String = "",
        ) : DownloadState, Cancelable {
            override val action: RestartableAction = RestartableAction.Download
        }

        @Serializable
        data class Canceled(
            override val action: RestartableAction,
            val progress: Float? = null,
            /** Defaulted so a state persisted before this field still decodes. */
            val byUser: Boolean = false,
            /** Paused from its playlist: same resume path, but the row says "Paused". */
            val paused: Boolean = false,
        ) : DownloadState, Restartable

        @Serializable
        data class Error(
            @Transient val throwable: Throwable = Throwable(),
            override val action: RestartableAction,
            /** Friendly text for the card; appended last so positional callers still compile. */
            val message: String = "",
            /** Persisted cause, because [throwable] is gone after a restore. */
            val reason: ErrorReason? = null,
        ) : DownloadState, Restartable

        @Serializable
        data class Completed(
            val filePath: String?,
            /**
             * Post-download duration mismatch for an Audible book; empty when
             * the file passed or was never checked. Appended last with a
             * default so states cached by beta.4 still decode.
             */
            val warning: String = "",
            /**
             * Secondary remarks about a successful download (a refused export).
             * Appended last with a default so older states still decode.
             */
            val notes: List<CompletedNote> = emptyList(),
        ) : DownloadState
    }

    @Serializable
    sealed interface RestartableAction {
        @Serializable data object FetchInfo : RestartableAction

        @Serializable data object Download : RestartableAction
    }

    @Serializable
    data class ViewState(
        val url: String = "https://www.example.com",
        val title: String = "",
        val uploader: String = "",
        val extractorKey: String = "",
        val duration: Int = 0,
        val fileSizeApprox: Double = .0,
        val thumbnailUrl: String? = null,
        val videoFormats: List<Format>? = null,
        val audioOnlyFormats: List<Format>? = null,
    ) {
        /** The catalogue's album art in place of the video thumbnail; blank keeps the thumbnail. */
        fun withCatalogCover(cover: String): ViewState =
            if (cover.isBlank()) this else copy(thumbnailUrl = cover)

        companion object {
            fun fromVideoInfo(info: VideoInfo): ViewState {
                val formats =
                    info.requestedFormats
                        ?: info.requestedDownloads?.map { it.toFormat() }
                        ?: emptyList()

                val videoFormats = formats.filter { it.containsVideo() }
                val audioOnlyFormats = formats.filter { it.isAudioOnly() }

                return ViewState(
                    url = info.originalUrl.toString(),
                    title = info.title,
                    uploader = info.uploader ?: info.channel ?: info.uploaderId ?: "",
                    extractorKey = info.extractorKey,
                    duration = info.duration?.roundToInt() ?: 0,
                    thumbnailUrl = info.thumbnail.toHttpsUrl(),
                    fileSizeApprox = info.fileSize ?: info.fileSizeApprox ?: .0,
                    videoFormats = videoFormats,
                    audioOnlyFormats = audioOnlyFormats,
                )
            }
        }
    }

    companion object {
        private const val PROGRESS_INDETERMINATE = -1f
    }
}

/**
 * The order work was queued in. The task map is a hash map, so iterating it says nothing
 * about order; the scheduler and every list that shows a batch sort by this instead. Songs
 * of one playlist share a creation time to the millisecond, so their list position decides.
 */
internal val TASK_QUEUE_ORDER: Comparator<Task> =
    compareBy<Task>(
            { it.timeCreated },
            { (it.type as? Task.TypeInfo.MetadataTrack)?.index ?: 0 },
            { (it.type as? Task.TypeInfo.Playlist)?.index ?: 0 },
        )
        .thenBy { it.id }
