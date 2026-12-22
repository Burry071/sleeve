package com.sleeve.app.download.engine

import com.sleeve.app.util.DownloadUtil
import com.sleeve.app.util.GHOST_HTTP
import com.sleeve.app.util.MERGE_OUTPUT_MKV
import com.sleeve.app.util.NM3U8_ENGINE
import com.sleeve.app.util.PREFER_MP4
import com.sleeve.app.util.PreferenceUtil.getBoolean
import com.sleeve.app.util.SpeedMode
import com.sleeve.app.util.USER_AGENT
import com.yausername.youtubedl_android.YoutubeDLRequest

/**
 * Immutable per-task view of the settings the transfer lanes need. Captured
 * once when the task enters the ladder, so no lane reads [PreferenceUtil]
 * statics mid-transfer and every rung of the ladder sees the same values.
 */
internal class DownloadSettingsSnapshot internal constructor(
    val preferences: DownloadUtil.DownloadPreferences,
    /** Ghost engine / N_m3u8DL-RE master switch. */
    val engineEnabled: Boolean,
    val preferMp4: Boolean,
    val mergeOutputMkv: Boolean,
    /** Whether a custom user agent is configured (Reddit and cookie headers). */
    val customUserAgentEnabled: Boolean,
    /** Per-engine switches under Advanced; only read while [engineEnabled] (Fast) is on. */
    val ghostEnabled: Boolean = true,
    val nm3u8Enabled: Boolean = true,
) {
    companion object {
        fun capture(preferences: DownloadUtil.DownloadPreferences) =
            DownloadSettingsSnapshot(
                preferences = preferences,
                engineEnabled = SpeedMode.current() == SpeedMode.Fast,
                preferMp4 = PREFER_MP4.getBoolean(),
                mergeOutputMkv = MERGE_OUTPUT_MKV.getBoolean(),
                customUserAgentEnabled = USER_AGENT.getBoolean(),
                ghostEnabled = GHOST_HTTP.getBoolean(),
                nm3u8Enabled = NM3U8_ENGINE.getBoolean(),
            )
    }
}

/** One download handed to a lane; [url] is the resolved media/document URL. */
internal data class TransferJob(
    val videoInfo: com.sleeve.app.util.VideoInfo,
    val settings: DownloadSettingsSnapshot,
    val url: String,
    val taskId: String,
    val playlistUrl: String,
    val playlistItem: Int,
    val progressCallback: ((Float, Long, String) -> Unit)?,
    val processIdFactory: () -> String,
    val onProcessStarted: (String) -> Unit,
    val isActive: () -> Boolean,
    val m4bTagOverrides: com.sleeve.app.util.M4bTagOverrides?,
    val onNote: (com.sleeve.app.download.CompletedNote) -> Unit,
    val onLocalDurationMs: (Long) -> Unit,
    val failoverReason: String = "",
    val playlistTrackIndex: Int = playlistItem,
    val playlistTitle: String = "",
) {
    val preferences: DownloadUtil.DownloadPreferences
        get() = settings.preferences
}

/**
 * One transfer strategy. `null` means the lane declined this job. A [Result]
 * means it claimed the job; [TransferLadder] applies the rung's policy.
 */
internal fun interface TransferEngine {
    suspend fun transfer(job: TransferJob): Result<List<String>>?
}

/** yt-dlp request options shared by the ladder and the extraction resolver. */
internal fun YoutubeDLRequest.applyFormatSorter(
    preferences: DownloadUtil.DownloadPreferences,
    sorter: String,
) =
    preferences.run {
        if (formatSorting && sortingFields.isNotEmpty()) addOption("-S", sortingFields)
        else if (sorter.isNotEmpty()) addOption("-S", sorter) else {}
    }
