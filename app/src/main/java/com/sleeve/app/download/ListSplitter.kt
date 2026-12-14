package com.sleeve.app.download

import com.sleeve.app.util.DownloadUtil.DownloadPreferences
import com.sleeve.app.util.PlaylistResult
import com.sleeve.app.util.YoutubeDLInfo

/**
 * A plain link that yt-dlp answers with a list (several links pasted at once, a row restored from
 * before lists were split, an X post with two clips) becomes one job per entry in the task's own
 * format, grouped as a batch, and the one-row task goes away. The sheet's picker covers links
 * resolved before queueing; this covers the ones that reach the queue unresolved.
 */
internal class ListSplitter(
    private val store: TaskStore,
    private val listLink: (String, DownloadPreferences, String) -> Result<YoutubeDLInfo>,
    private val numbering: () -> Boolean,
    private val enqueueJob: (TaskFactory.TaskWithState) -> Unit,
    private val removeTask: (Task) -> Boolean,
) {
    /**
     * The number of jobs queued for [task]. Fails when the list could not be read or had no
     * entries. Nothing changes when [stillCurrent] says the attempt was canceled meanwhile.
     */
    fun split(task: Task, processId: String, stillCurrent: () -> Boolean): Result<Int> {
        val listed = listLink(task.url, task.preferences, processId)
        val result = listed.getOrNull() as? PlaylistResult
        val jobs = result?.let { TaskFactory.splitIntoEntries(task, it, numbering()) }.orEmpty()
        if (!stillCurrent()) return Result.success(0)
        if (jobs.isEmpty()) {
            return Result.failure(listed.exceptionOrNull() ?: IllegalStateException("This list has nothing to download"))
        }
        jobs.forEach(enqueueJob)
        if (store.contains(task)) removeTask(task)
        return Result.success(jobs.size)
    }
}
