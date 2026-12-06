package com.sleeve.app.util

import com.sleeve.app.App.Companion.context
import com.sleeve.app.BuildConfig
import com.sleeve.app.util.PreferenceUtil.getInt
import com.sleeve.app.util.PreferenceUtil.updateInt
import com.sleeve.app.util.PreferenceUtil.updateLong
import com.sleeve.app.util.PreferenceUtil.updateString
import com.yausername.youtubedl_android.YoutubeDL
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withContext

/** How one engine update ended. The bookkeeping follows from this, never from an exception. */
sealed interface UpdateOutcome {
    data class Succeeded(val version: String?) : UpdateOutcome

    data class Failed(val reason: String, val cause: Throwable) : UpdateOutcome

    /** Another attempt holds the lock; nothing was measured and nothing is written. */
    data object Busy : UpdateOutcome
}

object UpdateUtil {

    /** Single-flight, never queued: a service-run update can hold this for minutes. */
    private val updateMutex = Mutex()

    suspend fun updateYtDlp(): UpdateOutcome {
        if (!updateMutex.tryLock()) return UpdateOutcome.Busy
        return try {
            withContext(Dispatchers.IO) {
                // The gate keeps the swap away from a running yt-dlp: the library
                // deletes the old binary before it writes the new one, and a
                // download that starts in between would find nothing to run.
                // Engine work that is already running makes this a Busy no-op.
                val outcome =
                    ytdlpEngineGate.trySwap { runUpdate() } ?: return@withContext UpdateOutcome.Busy
                applyBookkeeping(
                    UpdaterPolicy.bookkeeping(
                        outcome = outcome,
                        build = BuildConfig.VERSION_CODE,
                        now = System.currentTimeMillis(),
                        failureCount = YT_DLP_UPDATE_FAILURES.getInt(),
                    )
                )
                outcome
            }
        } finally {
            updateMutex.unlock()
        }
    }

    /** Runs with the gate held exclusively. */
    private fun runUpdate(): UpdateOutcome {
        val result =
            runCatching {
                val channel =
                    when (YT_DLP_UPDATE_CHANNEL.getInt()) {
                        YT_DLP_NIGHTLY -> YoutubeDL.UpdateChannel.NIGHTLY
                        else -> YoutubeDL.UpdateChannel.STABLE
                    }
                YoutubeDL.getInstance().updateYoutubeDL(appContext = context, updateChannel = channel)
            }
        // Success or failure, ask the disk what is installed now. A failed update
        // makes the library restore its bundled payload, and DONE changes the
        // file, so the stored version is only right if it is re-derived here.
        // This is also the one place YT_DLP_VERSION is written after start-up.
        val installed =
            YtdlpBaseline.reconcile(context)
                ?: YtdlpVersion.normalize(YoutubeDL.getInstance().version(context))
        return result.fold(
            onSuccess = { UpdateOutcome.Succeeded(installed) },
            onFailure = { UpdateOutcome.Failed(it.message ?: "unknown", it) },
        )
    }
    /**
     * A manual attempt starts from zero: the failure streak and the 6 h retry
     * window both belong to the previous attempt, and the row's failure suffix
     * must disappear while this one runs.
     */
    fun beginManualAttempt() = applyBookkeeping(UpdaterPolicy.manualReset())

    private fun applyBookkeeping(keys: Map<String, Any?>) {
        keys.forEach { (key, value) ->
            when (value) {
                null -> PreferenceUtil.remove(key)
                is Int -> key.updateInt(value)
                is Long -> key.updateLong(value)
                is String -> key.updateString(value)
            }
        }
    }
}
