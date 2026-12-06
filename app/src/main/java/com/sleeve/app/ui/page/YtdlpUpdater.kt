package com.sleeve.app.ui.page

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.withFrameNanos
import com.sleeve.app.App
import com.sleeve.app.BuildConfig
import com.sleeve.app.download.DownloaderV2
import com.sleeve.app.util.OpportunisticUpdate
import com.sleeve.app.util.PreferenceUtil
import com.sleeve.app.util.PreferenceUtil.getBoolean
import com.sleeve.app.util.PreferenceUtil.getInt
import com.sleeve.app.util.PreferenceUtil.getLong
import com.sleeve.app.util.UpdateUtil
import com.sleeve.app.util.UpdaterPolicy
import com.sleeve.app.util.YT_DLP_AUTO_UPDATE
import com.sleeve.app.util.YT_DLP_LAST_FAILURE
import com.sleeve.app.util.YT_DLP_UPDATE_BUILD
import com.sleeve.app.util.YT_DLP_UPDATE_FAILURES
import com.sleeve.app.util.YT_DLP_UPDATE_INTERVAL
import com.sleeve.app.util.YT_DLP_UPDATE_TIME
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import org.koin.compose.koinInject

@Composable
fun YtdlpUpdater(downloader: DownloaderV2 = koinInject()) {
    LaunchedEffect(Unit) {
        // A new build ships a new engine, so the stored timestamp and failure
        // streak describe the old one: the check runs at once. Otherwise the
        // interval, the 6 h failure retry and the five-failure stand-down all
        // live in UpdaterPolicy.
        OpportunisticUpdate.run(
            // The first frame is on screen before any preference read or
            // network call, so the check never delays the cold-start render.
            awaitFirstFrame = { withFrameNanos {} },
            awaitEnginesReady = { App.enginesReady.await() },
            networkAllowed = { PreferenceUtil.isNetworkAvailableForDownload() },
            isDue = {
                val sameBuild = YT_DLP_UPDATE_BUILD.getInt() == BuildConfig.VERSION_CODE
                UpdaterPolicy.isDue(
                    now = System.currentTimeMillis(),
                    lastSuccess = YT_DLP_UPDATE_TIME.getLong(),
                    lastFailure = YT_DLP_LAST_FAILURE.getLong(),
                    intervalMs = YT_DLP_UPDATE_INTERVAL.getLong(),
                    failureCount = if (sameBuild) YT_DLP_UPDATE_FAILURES.getInt() else 0,
                    autoUpdate = YT_DLP_AUTO_UPDATE.getBoolean(),
                    sameBuild = sameBuild,
                )
            },
            // Live task map, not the legacy state: an engine swap under a
            // running transfer is the hazard. A gated check waits for the next
            // launch.
            activeTransfers = { downloader.activeTransfers() },
            // A rotation cancels this effect. The update is a blocking call
            // that cannot be cancelled mid-swap, so let it finish and record
            // its outcome instead of abandoning the bookkeeping.
            update = { withContext(NonCancellable + Dispatchers.IO) { UpdateUtil.updateYtDlp() } },
        )
    }
}
