package com.sleeve.app

import android.app.Notification
import android.app.Service
import android.content.Intent
import android.os.IBinder
import android.util.Log
import com.sleeve.app.download.DownloaderV2
import com.sleeve.app.download.Task
import com.sleeve.app.util.AppUpdateManager
import com.sleeve.app.util.NotificationUtil
import com.sleeve.app.util.UpdateOutcome
import com.sleeve.app.util.UpdateUtil
import com.sleeve.app.util.makeToast
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import org.koin.core.component.KoinComponent
import org.koin.core.component.get

private const val TAG = "UpdateDownloadService"

/**
 * Foreground host for the two long transfers the app starts from outside a
 * screen: the update APK download and the yt-dlp engine update. The banner and
 * the update notification both start the APK transfer here, so leaving the
 * screen or backgrounding the app cannot cancel it; the engine update starts
 * here from a failure notification for the same reason.
 */
class UpdateDownloadService : Service(), KoinComponent {

    companion object {
        const val EXTRA_VERSION = "com.sleeve.app.update.version"
        const val EXTRA_APK_URL = "com.sleeve.app.update.apkUrl"
        const val EXTRA_APK_DIGEST = "com.sleeve.app.update.apkDigest"

        /** True for an engine update; the APK extras are then absent. */
        const val EXTRA_ENGINE_UPDATE = "com.sleeve.app.update.engine"
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var downloadJob: Job? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.getBooleanExtra(EXTRA_ENGINE_UPDATE, false) == true) {
            return startEngineUpdate(intent.getStringExtra(NotificationActionReceiver.TASK_ID_KEY), startId)
        }
        if (!BuildConfig.ENABLE_IN_APP_UPDATER) {
            stopSafely(startId)
            return START_NOT_STICKY
        }
        val version = intent?.getStringExtra(EXTRA_VERSION)
        val apkUrl = intent?.getStringExtra(EXTRA_APK_URL)
        val digest = intent?.getStringExtra(EXTRA_APK_DIGEST)
        if (version.isNullOrEmpty() || apkUrl.isNullOrEmpty()) {
            stopSafely(startId)
            return START_NOT_STICKY
        }
        // A start already in flight owns the transfer, but every
        // startForegroundService() call must still be answered with
        // startForeground() or the system kills us for not starting in time.
        if (downloadJob?.isActive == true) {
            val percent =
                (AppUpdateManager.state.value as? AppUpdateManager.State.Downloading)?.progress ?: 0
            promote(
                NotificationUtil.UPDATE_NOTIFICATION_ID,
                NotificationUtil.notifyUpdateDownloading(version, percent),
            )
            return START_NOT_STICKY
        }

        // A refused badge still downloads: the transfer runs here and stops
        // the service when it ends, it just has no foreground protection.
        promote(
            NotificationUtil.UPDATE_NOTIFICATION_ID,
            NotificationUtil.notifyUpdateDownloading(version, 0),
        )
        downloadJob =
            scope.launch {
                val progress =
                    launch {
                        AppUpdateManager.state.collect { state ->
                            if (
                                state is AppUpdateManager.State.Downloading &&
                                    state.version == version
                            ) {
                                NotificationUtil.notifyUpdateDownloading(
                                    state.version,
                                    state.progress,
                                )
                            }
                        }
                    }
                var terminal: AppUpdateManager.State? = null
                try {
                    terminal =
                        AppUpdateManager.download(
                            this@UpdateDownloadService,
                            version,
                            apkUrl,
                            digest,
                        )
                } finally {
                    progress.cancel()
                    // Leave the foreground before posting the terminal state:
                    // stopForeground(REMOVE) would delete those notifications.
                    stopForeground(STOP_FOREGROUND_REMOVE)
                    // The state this transfer ended in, not whatever the shared
                    // flow says now; a duplicate start that lost the claim
                    // returns null and announces nothing.
                    terminal?.let {
                        AppUpdateManager.postTerminalNotification(it, version, apkUrl, digest)
                    }
                    stopSelf(startId)
                }
            }
        return START_NOT_STICKY
    }

    /**
     * Android 12+ can refuse the badge with ForegroundServiceStartNotAllowedException.
     * The system clears the startForegroundService() deadline before throwing it,
     * so the service may carry on without the badge instead of crashing the app.
     */
    private fun promote(id: Int, notification: Notification): Boolean =
        try {
            startForeground(id, notification)
            true
        } catch (e: RuntimeException) {
            Log.w(TAG, "foreground promotion failed, running without it", e)
            false
        }

    /**
     * Satisfies Android 12+'s startForegroundService() contract before stopping
     * when the service was launched for a disabled or malformed APK update.
     */
    private fun stopSafely(startId: Int) {
        if (
            promote(
                NotificationUtil.UPDATE_NOTIFICATION_ID,
                NotificationUtil.notifyUpdateDownloading("", 0),
            )
        ) {
            stopForeground(STOP_FOREGROUND_REMOVE)
        }
        NotificationUtil.cancelUpdateNotifications()
        stopSelf(startId)
    }

    /**
     * Replaces the engine for every lane. The caller refuses while transfers are
     * running; the mutex inside [UpdateUtil] is the second line of defence for
     * a start that races that check.
     */
    private fun startEngineUpdate(taskId: String?, startId: Int): Int {
        if (downloadJob?.isActive == true) {
            promote(
                NotificationUtil.YTDLP_UPDATE_NOTIFICATION_ID,
                NotificationUtil.notifyYtdlpUpdating(),
            )
            return START_NOT_STICKY
        }
        promote(
            NotificationUtil.YTDLP_UPDATE_NOTIFICATION_ID,
            NotificationUtil.notifyYtdlpUpdating(),
        )
        downloadJob =
            scope.launch {
                var outcome: UpdateOutcome? = null
                try {
                    outcome = UpdateUtil.updateYtDlp()
                } finally {
                    stopForeground(STOP_FOREGROUND_REMOVE)
                    NotificationUtil.cancelNotification(
                        NotificationUtil.YTDLP_UPDATE_NOTIFICATION_ID
                    )
                    announceEngineOutcome(outcome, taskId)
                    stopSelf(startId)
                }
            }
        return START_NOT_STICKY
    }

    /**
     * The user asked for this from a failed task, so the task itself is the
     * evidence: after a successful update it restarts, but only if it still
     * exists and still carries the failure. A removed task is not resurrected.
     */
    private fun announceEngineOutcome(outcome: UpdateOutcome?, taskId: String?) {
        when (outcome) {
            is UpdateOutcome.Succeeded -> {
                makeToast(getString(R.string.ytdlp_update_done))
                val task = taskId?.let { id ->
                    downloader().getTaskStateMap().entries.firstOrNull { it.key.id == id }?.takeIf {
                        it.value.downloadState is Task.DownloadState.Error
                    }?.key
                }
                task?.let { downloader().restart(it) }
            }
            is UpdateOutcome.Failed ->
                makeToast(getString(R.string.ytdlp_update_action_failed))
            is UpdateOutcome.Busy -> makeToast(getString(R.string.ytdlp_update_busy))
            null -> Unit
        }
    }

    private fun downloader(): DownloaderV2 = get()

    override fun onDestroy() {
        Log.d(TAG, "onDestroy")
        downloadJob?.cancel()
        scope.cancel()
        super.onDestroy()
    }
}
