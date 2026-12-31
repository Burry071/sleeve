package com.sleeve.app.download.engine

import android.util.Log
import com.sleeve.app.ghostengine.GhostEngine

/**
 * What a rung does with the [Result] it returns. A null result is a decline: the rung did not take
 * the job, and the ladder asks the next one.
 */
internal enum class RungPolicy {
    /** A claim ends the ladder, whether the transfer succeeded or failed. */
    TERMINAL,

    /**
     * A success ends the ladder. A failure is handed to the next rung, unless the rung marks that
     * failure terminal. A reason the rung publishes is copied onto the job the next rung sees.
     */
    FALL_THROUGH_ON_FAILURE,

    /**
     * The rung takes every job. A null result is a broken ladder and ends it as a failure; nothing
     * after this rung runs.
     */
    CLAIMS_ALL,
}

/**
 * One step of [TransferLadder]. The policy is data, so the walk itself does not know which engine
 * it is calling.
 */
internal data class TransferRung(
    /** Engine this rung stands for, kept aligned with [routeForClassification]. */
    val engine: PreferredEngine,
    val policy: RungPolicy,
    val transfer: TransferEngine,
    /**
     * Consulted only for [RungPolicy.FALL_THROUGH_ON_FAILURE]. True ends the ladder with this
     * failure. Ghost uses it for an SSRF block and a DNS miss: yt-dlp would look the host up again
     * without the pin.
     */
    val isTerminalFailure: (Throwable) -> Boolean = { false },
    /**
     * Reason copied onto the job the next rung sees when a failure falls through. Blank or null
     * leaves the job as it was.
     */
    val failoverReasonOf: (Throwable) -> String? = { null },
    /**
     * Line logged when a failure falls through. Null stays quiet. The Ghost wording is what device
     * notes already quote.
     */
    val fallThroughLog: ((Throwable?) -> String)? = null,
    /**
     * Called when a later rung completes the job this rung failed. Ghost uses it to delete the
     * resume checkpoint it kept for a retry that another engine has now made unnecessary.
     */
    val discardOnSupersededSuccess: ((TransferJob) -> Unit)? = null,
)

/**
 * Order: N_m3u8DL-RE (a result ends the task), Ghost (a failure falls through to yt-dlp unless it
 * is an SSRF block or DNS miss, since yt-dlp's own lookup is not pinned), yt-dlp (always claims).
 */
internal object TransferLadder {

    val rungs: List<TransferRung> =
        listOf(
            TransferRung(
                engine = PreferredEngine.NM3U8,
                policy = RungPolicy.TERMINAL,
                transfer = Nm3u8TransferEngine,
            ),
            TransferRung(
                engine = PreferredEngine.GHOST,
                policy = RungPolicy.FALL_THROUGH_ON_FAILURE,
                transfer = GhostHttpTransferEngine,
                isTerminalFailure = { cause ->
                    cause is GhostSsrfBlockedException || cause is GhostUnresolvedHostException
                },
                failoverReasonOf = { cause -> (cause as? GhostFailoverException)?.failoverReason },
                fallThroughLog = { cause ->
                    "Ghost handoff failed, retrying via yt-dlp: ${redactUrls(cause?.message)}"
                },
                discardOnSupersededSuccess = { job ->
                    GhostHttpTransferEngine.discardCheckpoint(job.taskId)
                },
            ),
            TransferRung(
                engine = PreferredEngine.YTDLP,
                policy = RungPolicy.CLAIMS_ALL,
                transfer = YtDlpTransferEngine,
            ),
        )

    suspend fun transfer(
        job: TransferJob,
        rungs: List<TransferRung> = this.rungs,
        clearProgress: (String) -> Unit = { taskId -> GhostEngine.clearProgress(taskId) },
        logFallThrough: (String) -> Unit = { message -> Log.w(TRANSFER_TAG, message) },
    ): Result<List<String>> {
        try {
            var current = job
            val superseded = mutableListOf<TransferRung>()
            fun discardSuperseded() {
                superseded.forEach { it.discardOnSupersededSuccess?.invoke(current) }
            }
            for (rung in rungs) {
                val result = rung.transfer.transfer(current)
                when (rung.policy) {
                    RungPolicy.TERMINAL -> {
                        if (result != null) {
                            if (result.isSuccess) discardSuperseded()
                            return result
                        }
                    }
                    RungPolicy.FALL_THROUGH_ON_FAILURE -> {
                        if (result == null) continue
                        if (result.isSuccess) {
                            discardSuperseded()
                            return result
                        }
                        val cause = result.exceptionOrNull()
                        if (cause != null && rung.isTerminalFailure(cause)) return result
                        val failoverReason = cause?.let(rung.failoverReasonOf).orEmpty()
                        if (failoverReason.isNotEmpty()) {
                            current = current.copy(failoverReason = failoverReason)
                        }
                        rung.fallThroughLog?.invoke(cause)?.let(logFallThrough)
                        superseded += rung
                    }
                    RungPolicy.CLAIMS_ALL -> {
                        if (result != null && result.isSuccess) discardSuperseded()
                        return result ?: Result.failure(IllegalStateException("download failed"))
                    }
                }
            }
            return Result.failure(IllegalStateException("download failed"))
        } finally {
            clearProgress(job.taskId)
        }
    }
}
