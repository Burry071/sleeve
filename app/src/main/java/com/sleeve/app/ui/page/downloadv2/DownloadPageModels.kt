package com.sleeve.app.ui.page.downloadv2

import androidx.compose.runtime.Composable
import androidx.compose.runtime.ReadOnlyComposable
import androidx.compose.ui.res.stringResource
import com.sleeve.app.R
import com.sleeve.app.download.Task
import com.sleeve.app.download.Task.DownloadState.Completed
import com.sleeve.app.download.Task.DownloadState.Error
import com.sleeve.app.download.Task.DownloadState.FetchingInfo
import com.sleeve.app.download.Task.DownloadState.Idle
import com.sleeve.app.download.Task.DownloadState.ReadyWithInfo
import com.sleeve.app.download.Task.DownloadState.Running

enum class Filter {
    All,
    Playlist,
    Downloading,
    Canceled,
    Finished,
    Pictures;

    @Composable
    @ReadOnlyComposable
    fun label(): String =
        when (this) {
            All -> stringResource(R.string.all)
            Playlist -> stringResource(R.string.playlist)
            Downloading -> stringResource(R.string.status_downloading)
            Canceled -> stringResource(R.string.status_canceled)
            Finished -> stringResource(R.string.status_completed)
            Pictures -> stringResource(R.string.pictures)
        }

    /** Playlists and books live in one place; All is the single-download inbox. */
    val showsBatchCards: Boolean
        get() = this == Playlist

    /** Individual cards belong to every filter except Playlist. */
    val showsTaskCards: Boolean
        get() = this != Playlist

    fun predict(entry: Pair<Task, Task.State>): Boolean {
        val (task, state) = entry
        // Batch songs live only inside their card.
        if (task.batch != null) return false
        return when (this) {
            All -> true
            Playlist -> false
            Downloading -> {
                when (state.downloadState) {
                    is FetchingInfo,
                    Idle,
                    ReadyWithInfo,
                    is Running -> true
                    else -> false
                }
            }
            Canceled -> {
                state.downloadState is Error || state.downloadState is Task.DownloadState.Canceled
            }
            // A flag already on the task; nothing is probed to sort it here.
            Pictures -> task.preferences.galleryDirect
            Finished -> {
                state.downloadState is Completed
            }
        }
    }
}

sealed interface UiAction {
    data class OpenFile(val filePath: String?) : UiAction

    data class ShareFile(val filePath: String?) : UiAction

    data class OpenThumbnailURL(val url: String) : UiAction

    data class CopyVideoURL(val url: String) : UiAction

    data class OpenVideoURL(val url: String) : UiAction

    data object Cancel : UiAction

    data object Delete : UiAction

    data object Resume : UiAction

    /** Fetches a finished file again; the archive entry from the first run goes first. */
    data object Redownload : UiAction

    data class CopyErrorReport(val throwable: Throwable, val message: String = "") : UiAction

    /** Re-opens the confirm sheet for a login-walled failure. */
    data class RetryWithCookies(val url: String) : UiAction

    /** Shares the media file an SD-card move left behind in the temp folder. */
    data class ShareRetainedFile(val path: String) : UiAction

    /** Opens the runtime audit log (cookie state and every match score). */
    data object ShowLogs : UiAction

    /**
     * Lets these parked tasks start on the current metered network. The permit
     * names them, so it cannot start a burst the user did not tap.
     */
    data class AllowMetered(val taskIds: Set<String>) : UiAction
}