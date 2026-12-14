package com.sleeve.app.util

import android.content.Context
import android.util.Log
import com.sleeve.app.BuildConfig
import com.sleeve.app.R
import com.yausername.youtubedl_android.YoutubeDL
import java.io.File
import java.security.MessageDigest

/**
 * Makes the installed yt-dlp match what the app says it is.
 *
 * The APK ships a pinned yt-dlp as `res/raw/ytdlp` (see `scripts/vendor_ytdlp.py`),
 * which overrides the copy inside the youtubedl-android AAR. The library copies
 * that payload only when no binary exists yet, so a fresh install gets the
 * baseline and an upgraded install keeps its old file. [reconcile] fixes the
 * second case and records the real version either way.
 *
 * Callers hold [ytdlpEngineGate] exclusively.
 */
internal object YtdlpBaseline {
    private const val TAG = "YtdlpBaseline"

    // The library keeps the tag of its last runtime download in this preference
    // file. It is internal to youtubedl-android 0.18.0, which is pinned, and
    // keeping it equal to the file on disk is what makes the library's own
    // "already up to date" comparison honest.
    private const val LIBRARY_PREFS = "youtubedl-android"
    private const val LIBRARY_VERSION_KEY = "dlpVersion"
    private const val LIBRARY_VERSION_NAME_KEY = "dlpVersionName"

    fun installedBinary(context: Context): File =
        File(
            File(
                File(context.noBackupFilesDir, YoutubeDL.baseName),
                YoutubeDL.ytdlpDirName,
            ),
            YoutubeDL.ytdlpBin,
        )

    /**
     * Installs the baseline over an older or unknown binary, records the version
     * of whatever is installed now, and returns it. Returns null when nothing
     * trustworthy can be said; the engine keeps working with what it has.
     */
    fun reconcile(context: Context): String? =
        try {
            val binary = installedBinary(context)
            val installedSha = binary.takeIf { it.isFile }?.let(::sha256)
            val runtime = YoutubeDL.getInstance().version(context)
            val plan =
                YtdlpVersion.planBaseline(
                    installedSha256 = installedSha,
                    baselineSha256 = BuildConfig.YT_DLP_BASELINE_SHA256,
                    runtimeTag = runtime,
                    baselineTag = BuildConfig.YT_DLP_BASELINE_VERSION,
                )
            if (plan.action == YtdlpVersion.BaselineAction.InstallBaseline) {
                installBaseline(context, binary)
            }
            if (plan.action != YtdlpVersion.BaselineAction.KeepRuntime && runtime != plan.version) {
                context
                    .getSharedPreferences(LIBRARY_PREFS, Context.MODE_PRIVATE)
                    .edit()
                    .putString(LIBRARY_VERSION_KEY, plan.version)
                    .commit()
            }
            PreferenceUtil.encodeString(YT_DLP_VERSION, plan.version)
            YtdlpVersionState.publish(plan.version)
            plan.version
        } catch (e: Exception) {
            Log.e(TAG, "could not reconcile the installed yt-dlp", e)
            null
        }

    /** Records a runtime download in the library's preferences, as its own updater did. */
    fun recordRuntime(context: Context, tag: String, name: String) {
        context
            .getSharedPreferences(LIBRARY_PREFS, Context.MODE_PRIVATE)
            .edit()
            .putString(LIBRARY_VERSION_KEY, tag)
            .putString(LIBRARY_VERSION_NAME_KEY, name)
            .commit()
    }

    private fun installBaseline(context: Context, binary: File) {
        val dir = checkNotNull(binary.parentFile)
        dir.mkdirs()
        val staged = File(dir, "${binary.name}.baseline")
        try {
            context.resources.openRawResource(R.raw.ytdlp).use { input ->
                staged.outputStream().use { input.copyTo(it) }
            }
            // The resource is hashed at build time, so a mismatch here means the
            // APK was altered: refuse to install it.
            check(sha256(staged).equals(BuildConfig.YT_DLP_BASELINE_SHA256, ignoreCase = true)) {
                "bundled yt-dlp does not match its pinned SHA-256"
            }
            // rename(2) replaces in place, so no process sees a half-written file.
            check(staged.renameTo(binary)) { "could not move the baseline into place" }
        } finally {
            staged.delete()
        }
    }

    private fun sha256(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buffer = ByteArray(64 * 1024)
            while (true) {
                val read = input.read(buffer)
                if (read < 0) break
                digest.update(buffer, 0, read)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }
}
