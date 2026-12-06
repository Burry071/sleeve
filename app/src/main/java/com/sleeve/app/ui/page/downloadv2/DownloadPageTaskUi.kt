package com.sleeve.app.ui.page.downloadv2

import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.res.stringResource
import com.sleeve.app.R
import com.sleeve.app.download.Task
import com.sleeve.app.download.Task.DownloadState.Completed
import com.sleeve.app.download.Task.DownloadState.Error
import com.sleeve.app.download.Task.DownloadState.ReadyWithInfo
import com.sleeve.app.download.Task.DownloadState.Running
import com.sleeve.app.util.DownloadErrorMessages
import com.sleeve.app.util.retainedShareCandidate
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * The retained media file "Share kept file" acts on, chosen per §1 E3.3.
 * Resolved off the main thread because it stats the temp directory, and only
 * for a live [DownloadErrorMessages.StorageMoveError]: a restored error has no
 * throwable left, so its card has nothing to point at.
 */
@Composable
internal fun retainedShareFile(state: Task.DownloadState): String? {
    val move =
        (state as? Error)?.throwable as? DownloadErrorMessages.StorageMoveError ?: return null
    var path by remember(move) { mutableStateOf<String?>(null) }
    LaunchedEffect(move) {
        path =
            withContext(Dispatchers.IO) {
                retainedShareCandidate(move.retainedDir, move.failed)
            }
    }
    return path
}

@Composable
internal fun taskStatusText(
    task: Task,
    state: Task.State,
    converting: Boolean,
    meteredParked: Boolean,
    suppressTransferLine: Boolean = false,
): String? {
    val running = state.downloadState as? Running
    val transferLine =
        if (running != null && !converting && !suppressTransferLine) {
            runningTransferLine(running.progressText)
        } else null
    val liveNotice =
        state.notice?.takeIf {
            state.downloadState is Running || state.downloadState is ReadyWithInfo
        }
    val runningSummary =
        when {
            liveNotice != null && transferLine != null -> "$liveNotice · $transferLine"
            liveNotice != null -> liveNotice
            else -> transferLine
        }
    val error = state.downloadState as? Error
    if (error != null) {
        return when (val display = resolveCardErrorDisplay(error)) {
            is CardErrorDisplay.Resource -> stringResource(display.resId)
            is CardErrorDisplay.Text -> display.message
            null -> null
        }
    }
    return (if (converting) stringResource(R.string.post_processing_running) else null)
        ?: (if (meteredParked) stringResource(R.string.download_waiting_wifi) else null)
        ?: (state.downloadState as? Completed)?.warning?.takeIf { it.isNotBlank() }
        ?: completedNoteLine(state.downloadState)
        ?: runningSummary
        ?: completedFormatLine(state.downloadState, task.preferences)
}

internal fun taskFooterContent(
    task: Task,
    state: Task.State,
    meteredParked: Boolean,
    keptFile: String?,
    onActionPost: (Task, UiAction) -> Unit,
): (@Composable () -> Unit)? =
    when {
        state.downloadState is Error -> {
            val showRetry = shouldShowErrorRetry(state.downloadState)
            val showCookies = hasCardCookieAction(state.downloadState)
            if (!showRetry && !showCookies && keptFile == null) {
                null
            } else {
                {
                    ErrorFooter(
                        showRetry = showRetry,
                        onRetry = { onActionPost(task, UiAction.Resume) },
                        onRetryWithCookies =
                            if (showCookies) {
                                { onActionPost(task, UiAction.RetryWithCookies(task.url)) }
                            } else null,
                        onShareKeptFile =
                            keptFile?.let { path ->
                                { onActionPost(task, UiAction.ShareRetainedFile(path)) }
                            },
                    )
                }
            }
        }
        // Parked on a metered network: the one-off permit names this task, so
        // it starts this one only.
        meteredParked -> {
            {
                TextButton(
                    onClick = {
                        onActionPost(task, UiAction.AllowMetered(setOf(task.id)))
                    }
                ) {
                    Text(stringResource(R.string.download_anyway))
                }
            }
        }
        else -> null
    }