package com.sleeve.app.download

import com.sleeve.app.download.Task.DownloadState.Completed
import com.sleeve.app.util.ContainerLabel
import com.sleeve.app.util.DirectMediaRules

/**
 * Video or audio, for the queue's counts. A finished file answers for itself;
 * a transfer that has not written one yet follows what the task asked for, so
 * an "Audio only" pick is never counted as a video while it runs.
 */
internal object TaskKind {

    fun isAudio(task: Task, state: Task.State): Boolean {
        val fileAudio = ContainerLabel.isAudio((state.downloadState as? Completed)?.filePath)
        return fileAudio ?: task.preferences.extractAudio
    }

    /**
     * A picture, by the file when there is one and by the link before that. An Imgur
     * .mp4 or .gifv is a video however the album calls it.
     */
    fun isImage(task: Task, state: Task.State): Boolean {
        if (isAudio(task, state)) return false
        val name =
            (state.downloadState as? Completed)?.filePath?.takeIf { it.isNotBlank() }
                ?: state.videoInfo?.filename
                ?: task.url
        return DirectMediaRules.isDirectImageUrl(name)
    }

    /** What the card shows: a finished picture is its own thumbnail. */
    fun cardViewState(task: Task, state: Task.State): Task.ViewState {
        val view = state.viewState
        if (!view.thumbnailUrl.isNullOrBlank()) return view
        val path = (state.downloadState as? Completed)?.filePath
        return if (path != null && isImage(task, state)) view.copy(thumbnailUrl = path) else view
    }
}
