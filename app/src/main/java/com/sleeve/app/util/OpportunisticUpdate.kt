package com.sleeve.app.util

/** Why the launch check did not start an update. */
internal enum class LaunchSkip {
    /** The active network is metered and cellular downloads are off. */
    Network,
    /** [UpdaterPolicy.isDue] said the interval, retry window or stand-down is not over. */
    NotDue,
    /** A transfer is running. The check waits for the next launch. */
    Transfers,
}

internal sealed interface LaunchResult {
    data class Skipped(val reason: LaunchSkip) : LaunchResult

    data class Ran(val outcome: UpdateOutcome) : LaunchResult
}

/**
 * The launch check, with every Android dependency passed in so the order of its
 * steps can be tested.
 *
 * The check waits for the first frame before it reads a single preference or
 * touches the network, so it never competes with the cold-start render. It then
 * waits for the engines, because swapping yt-dlp before `YoutubeDL.init` has
 * finished would race the library's own extraction.
 */
internal object OpportunisticUpdate {
    suspend fun run(
        awaitFirstFrame: suspend () -> Unit,
        awaitEnginesReady: suspend () -> Unit,
        networkAllowed: () -> Boolean,
        isDue: () -> Boolean,
        activeTransfers: () -> Int,
        update: suspend () -> UpdateOutcome,
    ): LaunchResult {
        awaitFirstFrame()
        if (!networkAllowed()) return LaunchResult.Skipped(LaunchSkip.Network)
        if (!isDue()) return LaunchResult.Skipped(LaunchSkip.NotDue)
        awaitEnginesReady()
        // The gate inside the update is the authority; this keeps a check that
        // would only come back Busy from touching the network at all.
        if (!UpdaterPolicy.canAttempt(activeTransfers())) {
            return LaunchResult.Skipped(LaunchSkip.Transfers)
        }
        return LaunchResult.Ran(update())
    }
}
