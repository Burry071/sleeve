package com.sleeve.app

import android.app.Service
import android.content.Context.POWER_SERVICE
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Binder
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.util.Log
import com.sleeve.app.util.NotificationUtil
import com.sleeve.app.util.NotificationUtil.SERVICE_NOTIFICATION_ID

private const val TAG = "DownloadService"
private const val WAKE_LOCK_TIMEOUT_MS = 60 * 60 * 1000L

/** This `Service` does nothing */
class DownloadService : Service() {

    /** Set once the service is explicitly started; a started service must
     * survive its binder disconnecting (quick download closes the overlay
     * while transfers are still running). */
    private var isStartedMode = false
    /** Generation of the start this instance serves; see [ForegroundStartGate]. */
    private var startGeneration: Long? = null

    private var wakeLock: PowerManager.WakeLock? = null

    /**
     * Promotes the started service to the foreground. Returns false when Android refuses, so the
     * caller can stop the service instead of crashing the app.
     */
    private fun enterForeground(): Boolean {
        val notification = makeServiceNotification()
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                startForeground(
                    SERVICE_NOTIFICATION_ID,
                    notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE,
                )
            } else {
                startForeground(SERVICE_NOTIFICATION_ID, notification)
            }
        } catch (e: RuntimeException) {
            // Android 12+ throws ForegroundServiceStartNotAllowedException when
            // the app may not start a foreground service right now. Anything
            // else here is unexpected too, but a download must not take the
            // app down with it.
            Log.w(TAG, "foreground promotion failed, running without it", e)
            return false
        }
        val lock =
            wakeLock
                ?: (getSystemService(POWER_SERVICE) as PowerManager)
                    .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "sleeve:downloads")
                    .apply { setReferenceCounted(false) }
                    .also { wakeLock = it }
        lock.acquire(WAKE_LOCK_TIMEOUT_MS)
        return true
    }

    /** The single release point, so the lock cannot outlive the notification on a
     * stop path that does not wait for `onDestroy`. */
    private fun exitForeground() {
        wakeLock?.let { if (it.isHeld) it.release() }
        wakeLock = null
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent == null) {
            // START_STICKY restart after the system killed the process: this
            // fresh process has no queued tasks, so resurrecting the
            // "downloading" notification here would be a zombie with nothing behind
            // it. The scheduler re-promotes the service when a task arrives.
            stopSelf()
            return START_NOT_STICKY
        }
        startGeneration = intent.getLongExtra(EXTRA_START_GENERATION, -1L).takeIf { it >= 0 }
        if (!enterForeground()) {
            // Android refused the notification. The system clears the
            // startForegroundService deadline before it throws that refusal,
            // so stopping here is safe. Tasks keep running in the app process,
            // and the next task that starts tries the service again.
            App.onDownloadServiceStopped(startGeneration)
            stopSelf(startId)
            return START_NOT_STICKY
        }
        isStartedMode = true
        if (App.onDownloadServicePromoted(startGeneration)) {
            // The queue drained before this start was delivered.
            exitForeground()
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf(startId)
            return START_NOT_STICKY
        }
        return START_STICKY
    }

    override fun onBind(intent: Intent): IBinder {
        // No startForeground here: a bound-only service was never started with
        // startForegroundService(). onStartCommand raises the notification.
        return DownloadServiceBinder()
    }

    override fun onUnbind(intent: Intent?): Boolean {
        Log.d(TAG, "onUnbind: ")
        if (!isStartedMode) {
            // Bind-only lifetime (no downloads were ever started through the
            // scheduler): drop foreground and stop.
            exitForeground()
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                stopForeground(STOP_FOREGROUND_REMOVE)
            } else {
                stopForeground(true)
            }
            stopSelf()
        }
        // Started mode: App.stopService() tears us down when the queue drains.
        return super.onUnbind(intent)
    }

    private fun makeServiceNotification(): android.app.Notification {
        val pendingIntent: android.app.PendingIntent =
            android.app.PendingIntent.getActivity(
                this,
                0,
                Intent(this, MainActivity::class.java),
                android.app.PendingIntent.FLAG_IMMUTABLE,
            )
        return NotificationUtil.makeServiceNotification(pendingIntent)
    }

    override fun onDestroy() {
        exitForeground()
        // Guarantee the notification goes away no matter which stop path ran.
        stopForeground(STOP_FOREGROUND_REMOVE)
        // The started half died with us: App must not believe a later start
        // would be a no-op, or downloads would queue behind a dead service.
        App.onDownloadServiceStopped(startGeneration)
        super.onDestroy()
    }

    inner class DownloadServiceBinder : Binder() {
        fun getService(): DownloadService = this@DownloadService
    }

    companion object {
        const val EXTRA_START_GENERATION = "start_generation"
    }
}
