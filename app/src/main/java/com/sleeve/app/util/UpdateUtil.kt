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
                // Lookup and download run while downloads keep going; only the
                // final rename takes the engine gate. Engine work running at
                // that moment makes this a Busy no-op.
                val outcome = runUpdate()
                if (outcome == UpdateOutcome.Busy) return@withContext outcome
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

    private fun runUpdate(): UpdateOutcome {
        val result =
            runCatching {
                val channel =
                    when (YT_DLP_UPDATE_CHANNEL.getInt()) {
                        YT_DLP_NIGHTLY -> YoutubeDL.UpdateChannel.NIGHTLY
                        else -> YoutubeDL.UpdateChannel.STABLE
                    }
                YtdlpSelfUpdate(GithubReleaseSource, ytdlpEngineGate)
                    .run(
                        apiUrl = channel.apiUrl,
                        installedTag = YoutubeDL.getInstance().version(context),
                        binary = YtdlpBaseline.installedBinary(context),
                    )
            }
        val step = result.getOrNull()
        if (step == SelfUpdateResult.Busy) return UpdateOutcome.Busy
        if (step is SelfUpdateResult.Installed) YtdlpBaseline.recordRuntime(context, step.tag, step.name)
        // Success or failure, ask the disk what is installed now. This is also
        // the one place YT_DLP_VERSION is written after start-up.
        val installed =
            reconcileUnderGate(
                gate = ytdlpEngineGate,
                reconcile = { YtdlpBaseline.reconcile(context) },
                fallback = { YtdlpVersion.normalize(YoutubeDL.getInstance().version(context)) },
            )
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

/**
 * The baseline check can rename the yt-dlp binary, so it runs on the exclusive side of the
 * engine gate. While a download holds the engine it is skipped and the version on record is
 * reported; the next check runs it.
 */
internal fun reconcileUnderGate(
    gate: EngineGate,
    reconcile: () -> String?,
    fallback: () -> String?,
): String? = gate.trySwap { Result.success(reconcile()) }?.getOrNull() ?: fallback()
