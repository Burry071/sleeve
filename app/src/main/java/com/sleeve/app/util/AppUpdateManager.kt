package com.sleeve.app.util

import android.content.Context
import android.content.Intent
import android.os.Build
import android.util.Log
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import com.sleeve.app.App
import com.sleeve.app.BuildConfig
import com.sleeve.app.UpdateDownloadService
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/**
 * In-app update flow against this repo's GitHub Releases:
 * check the latest tag, download the APK in-app with progress, then hand the
 * file to the system installer. No releases page detour.
 */
object AppUpdateManager {

    private const val TAG = "AppUpdateManager"
    private const val REPO = "Burry071/sleeve"
    private const val APK_ARM64 = "Sleeve-arm64-release.apk"
    private const val APK_X86_64 = "Sleeve-x86_64-release.apk"
    private const val APK_GENERIC = "Sleeve-generic-release.apk"
    private const val API_URL = "https://api.github.com/repos/$REPO/releases?per_page=30"

    // Anchored at the start but not the end: debug builds append "-debug"
    // (and F-Droid builds "-(F-Droid)"), which must still compare as beta.N
    // instead of falling back to 0.0.0 and flagging the same release as new.
    private val VERSION_RE =
        Regex("""^v?(\d+)\.(\d+)(?:\.(\d+))?(?:-([A-Za-z]+)\.?(\d+))?""")

    // Strict release tag pattern for remote GitHub releases: anchored end-to-end
    // so path separators, "..", or arbitrary suffixes cannot slip into APK filenames.
    private val SAFE_RELEASE_TAG_RE =
        Regex("""^(\d+)\.(\d+)(?:\.(\d+))?(?:-([A-Za-z]+)\.?(\d+))?$""")

    sealed interface State {
        data object Idle : State
        data object Checking : State
        data class Available(
            val version: String,
            val apkUrl: String,
            /** Published SHA-256 of the APK, null when the release has none. */
            val digest: String? = null,
        ) : State
        data class Downloading(val version: String, val progress: Int) : State
        data class Ready(val version: String, val file: File) : State
        data object UpToDate : State
        data class Failed(val message: String) : State
    }

    internal data class Candidate(
        val tag: String,
        val version: VersionTuple,
        val apkUrl: String,
        val digest: String?,
    )

    private val mutableState = MutableStateFlow<State>(State.Idle)
    val state: StateFlow<State> = mutableState.asStateFlow()

    private const val CHECK_INTERVAL_MS = 30 * 60 * 1000L
    @Volatile private var lastCheckAt = 0L
    @Volatile private var lastNotifiedVersion: String? = null
    @Volatile private var downloadCancelled = false

    /** A transient service (e.g. a duplicate start while the first is still
     * tearing down) must not run — or announce — a second transfer for the
     * same tap. Whoever claims this owns both. */
    private val transferClaimed = AtomicBoolean(false)

    internal data class VersionTuple(
        val major: Long,
        val minor: Long,
        val patch: Long,
        val channelRank: Long,
        val build: Long,
    )

    /** Compares "2.0.0-beta.1"-style versions: numbers first, then channel rank. */
    fun isNewer(candidate: String, current: String): Boolean {
        val candidateTuple = parseVersionOrNull(candidate) ?: return false
        val currentTuple = parseVersionOrNull(current) ?: return false
        return compare(candidateTuple, currentTuple) > 0
    }

    private fun parseVersionOrNull(v: String): VersionTuple? {
        val match = VERSION_RE.find(v.trim()) ?: return null
        val (major, minor, patch, pre, build) = match.destructured
        val channelRank =
            when {
                pre.isEmpty() -> 4L
                pre.startsWith("rc", ignoreCase = true) -> 3L
                pre.startsWith("beta", ignoreCase = true) -> 2L
                else -> 1L
            }
        return VersionTuple(
            major.toLongOrNull() ?: return null,
            minor.toLongOrNull() ?: return null,
            patch.toLongOrNull() ?: 0L,
            channelRank,
            build.filter { it.isDigit() }.toLongOrNull() ?: 0L,
        )
    }

    private fun compare(a: VersionTuple, b: VersionTuple): Int =
        compareValuesBy(a, b, { it.major }, { it.minor }, { it.patch }, { it.channelRank }, { it.build })

    /**
     * Validates a remote release tag strictly and strips a leading "v".
     * Rejects path separators, traversal sequences, or unexpected suffixes.
     */
    internal fun sanitizeReleaseTag(rawTag: String): String? {
        val trimmed =
            rawTag.trim().let {
                if (it.startsWith('v') || it.startsWith('V')) it.substring(1) else it
            }
        if (!SAFE_RELEASE_TAG_RE.matches(trimmed)) return null
        return trimmed
    }

    /**
     * Builds the target APK file inside [updatesDir] for [version], returning null
     * if [version] is not a strict release tag or escapes [updatesDir].
     */
    internal fun apkFileForVersion(updatesDir: File, version: String): File? {
        val safeVersion = sanitizeReleaseTag(version) ?: return null
        val target = File(updatesDir, "Sleeve-$safeVersion-release.apk")
        val base =
            updatesDir.canonicalPath.let {
                if (it.endsWith(File.separator)) it else it + File.separator
            }
        if (!target.canonicalPath.startsWith(base)) return null
        return target
    }

    /**
     * Which releases a channel may install: a stable channel refuses GitHub
     * prereleases, a beta channel takes both. Pure so the predicate is testable
     * without MMKV or the network.
     */
    internal fun channelAccepts(prerelease: Boolean, channel: Int): Boolean =
        channel != STABLE || !prerelease

    /**
     * Chooses the release asset this device can install. A release missing the
     * preferred artifact falls back to the universal one, so a missing split
     * never hides an update. The digest travels with the chosen asset, so a
     * device can never verify against another ABI's file.
     */
    internal fun releaseAsset(release: JsonObject, supportedAbis: List<String>): JsonObject? {
        val assets = release["assets"]?.jsonArray?.map { it.jsonObject }.orEmpty()
        val preferred = assetNameFor(supportedAbis)
        return assets.firstOrNull { it.assetName() == preferred }
            ?: assets.firstOrNull { it.assetName() == APK_GENERIC }
    }

    internal fun assetNameFor(supportedAbis: List<String>): String =
        supportedAbis.firstNotNullOfOrNull { abi ->
            when (abi) {
                "arm64-v8a" -> APK_ARM64
                "x86_64" -> APK_X86_64
                else -> null
            }
        } ?: APK_GENERIC

    private fun JsonObject.assetName(): String? = this["name"]?.jsonPrimitive?.content

    private class Pick(
        val tag: String,
        val version: VersionTuple,
        val apkUrl: String,
        val asset: JsonObject,
    )

    /** A JSON `null` is a primitive whose content is the text "null"; treat it as absent. */
    private fun JsonObject.text(key: String): String? =
        (this[key] as? JsonPrimitive)?.takeIf { it !is JsonNull }?.content

    /**
     * The newest installable release for this device and channel, or null.
     *
     * /releases/latest is a single pointer: a tag that is not a version (or a
     * release without an installable APK) silently hides newer builds, so the
     * whole list is scanned. The published digest is read only for the release
     * that wins: an odd digest on a release that can never be chosen must not
     * fail every check, while the chosen one still fails closed.
     */
    internal fun selectUpdate(
        releases: List<JsonObject>,
        supportedAbis: List<String>,
        channel: Int,
    ): Candidate? {
        val best =
            releases
                .asSequence()
                .filter { it.text("draft") != "true" }
                .filter { channelAccepts(prerelease = it.text("prerelease") == "true", channel = channel) }
                .mapNotNull { release ->
                    val tag = release.text("tag_name")?.let(::sanitizeReleaseTag) ?: return@mapNotNull null
                    val version = parseVersionOrNull(tag) ?: return@mapNotNull null
                    val asset = releaseAsset(release, supportedAbis) ?: return@mapNotNull null
                    val apkUrl = asset.text("browser_download_url") ?: return@mapNotNull null
                    Pick(tag, version, apkUrl, asset)
                }
                .maxWithOrNull { a, b -> compare(a.version, b.version) }
                ?: return null
        val digest =
            when (val published = parsePublishedDigest(best.asset.text("digest"))) {
                PublishedDigest.Absent -> null
                is PublishedDigest.Sha256 -> published.hex
                // Fail closed: the release advertises integrity data this build
                // cannot check.
                PublishedDigest.Unsupported -> error("Unsupported update digest")
            }
        return Candidate(best.tag, best.version, best.apkUrl, digest)
    }

    /**
     * Foreground check, throttled so returning to the app picks up a release
     * published while it was open without polling GitHub on every resume.
     * First re-arms a finished download that survived process death.
     */
    suspend fun checkIfStale(context: Context) {
        if (!BuildConfig.ENABLE_IN_APP_UPDATER) return
        restoreReadyDownload(context)
        if (System.currentTimeMillis() - lastCheckAt < CHECK_INTERVAL_MS) return
        check(context)
    }

    /**
     * A finished APK on disk outlives the process; offer it again instead of
     * silently discarding a completed ~100MB download — but only when the
     * installed build does not already cover it. The system installer kills
     * the app during a self-update, so after installing, this exact file is
     * stale: it would otherwise resurrect the "Install update" banner and
     * notification forever. Interrupted downloads leave .part files behind
     * that no cold start can resume; they are garbage.
     */
    private suspend fun restoreReadyDownload(context: Context) {
        if (!BuildConfig.ENABLE_IN_APP_UPDATER) return
        val current = mutableState.value
        if (current is State.Ready || current is State.Downloading) return
        withContext(Dispatchers.IO) {
            runCatching {
                val dir = File(context.getExternalFilesDir(null), "updates")
                dir.listFiles { f -> f.isFile && f.name.endsWith(".part") }
                    ?.forEach { it.delete() }

                val installed =
                    parseVersionOrNull(
                        context.packageManager
                            .getPackageInfo(context.packageName, 0)
                            .versionName
                            .orEmpty(),
                    ) ?: return@withContext
                val apk =
                    dir.listFiles { f ->
                        f.isFile && f.name.startsWith("Sleeve-") && f.name.endsWith("-release.apk")
                    }?.maxByOrNull { it.lastModified() } ?: return@withContext
                val version =
                    apk.name
                        .removePrefix("Sleeve-")
                        .removeSuffix("-release.apk")
                val apkVersion = parseVersionOrNull(version)
                if (apkVersion != null && compare(apkVersion, installed) > 0) {
                    mutableState.value = State.Ready(version, apk)
                } else {
                    // Already installed (or unreadable name): a finished
                    // update's leftover, not an offer to reinstall.
                    apk.delete()
                    NotificationUtil.cancelUpdateNotifications()
                }
            }
        }
    }

    suspend fun check(context: Context) {
        if (!BuildConfig.ENABLE_IN_APP_UPDATER) {
            mutableState.value = State.Idle
            return
        }
        // A download in flight owns the state; a Ready APK does not — the scan
        // below may prove it stale (installed meanwhile) or keep it.
        if (mutableState.value is State.Downloading) return
        // A debug build must never install a release APK over itself: the
        // signature would not match and the installer would just fail.
        if (App.isDebugBuild()) {
            mutableState.value = State.UpToDate
            return
        }
        lastCheckAt = System.currentTimeMillis()
        mutableState.value = State.Checking
        withContext(Dispatchers.IO) {
            runCatching {
                val installed =
                    parseVersionOrNull(
                        context.packageManager
                            .getPackageInfo(context.packageName, 0)
                            .versionName
                            .orEmpty(),
                    ) ?: VersionTuple(0, 0, 0, 4, 0)
                val supportedAbis = Build.SUPPORTED_ABIS.toList()

                // A finished download the installed build already covers is
                // stale: delete it and clear the install notifications it
                // spawned. Covers the survived-without-kill install path.
                (mutableState.value as? State.Ready)?.let { ready ->
                    val readyVersion = parseVersionOrNull(ready.version)
                    if (readyVersion == null || compare(readyVersion, installed) <= 0) {
                        ready.file.delete()
                        NotificationUtil.cancelUpdateNotifications()
                        mutableState.value = State.Idle
                    }
                }

                val conn = URL(API_URL).openConnection() as HttpURLConnection
                conn.connectTimeout = 15_000
                conn.readTimeout = 15_000
                conn.setRequestProperty("Accept", "application/vnd.github+json")
                val code = conn.responseCode
                if (code !in 200..299) error("GitHub API returned $code")
                val body = conn.inputStream.use { it.readBytes().decodeToString() }
                val releases = Json.parseToJsonElement(body).jsonArray.map { it.jsonObject }

                // /releases/latest is a single pointer: a tag that is not a
                // version (or a release without an installable APK) silently
                // hides newer builds. Scan the list and keep the newest real
                // release carrying an APK for this device.
                val channel = with(PreferenceUtil) { UPDATE_CHANNEL.getInt() }
                val best = selectUpdate(releases, supportedAbis, channel)
                val next =
                    if (best != null && compare(best.version, installed) > 0) {
                        // One notification per version, even across repeated checks.
                        if (lastNotifiedVersion != best.tag) {
                            lastNotifiedVersion = best.tag
                            NotificationUtil.notifyUpdateAvailable(
                                best.tag,
                                best.apkUrl,
                                best.digest,
                            )
                        }
                        State.Available(best.tag, best.apkUrl, best.digest)
                    } else {
                        // Up to date: any lingering update notifications are
                        // for builds this one already covers.
                        NotificationUtil.cancelUpdateNotifications()
                        State.UpToDate
                    }

                // A finished download is not downgraded to Available for the
                // same version: the APK is already on disk, keep the Install
                // card instead of re-downloading.
                val current = mutableState.value
                if (
                    current is State.Ready &&
                        next is State.Available &&
                        current.version == next.version
                ) {
                    current
                } else {
                    next
                }
            }.onSuccess { state ->
                if (mutableState.value is State.Checking) {
                    mutableState.value = state
                }
            }
                .onFailure {
                    if (mutableState.value is State.Checking) {
                        mutableState.value = State.Failed(it.message ?: "update check failed")
                    }
                }
        }
    }

    /** Starts the transfer in a foreground service so leaving the app (or the
     * shade) does not cancel it; the service reports progress and the final
     * install notification. */
    fun startDownload(context: Context, version: String, apkUrl: String, digest: String? = null) {
        if (!BuildConfig.ENABLE_IN_APP_UPDATER) return
        if (mutableState.value is State.Downloading) return
        UpdateVerifier.downloadBlockedReason(context)?.let {
            mutableState.value = State.Failed(it)
            return
        }
        val intent =
            Intent(context, UpdateDownloadService::class.java)
                .putExtra(UpdateDownloadService.EXTRA_VERSION, version)
                .putExtra(UpdateDownloadService.EXTRA_APK_URL, apkUrl)
                .putExtra(UpdateDownloadService.EXTRA_APK_DIGEST, digest)
        // Android 12+ throws when the app may not start a foreground service
        // right now. Show it as a failed update instead of crashing.
        runCatching { ContextCompat.startForegroundService(context, intent) }
            .onFailure {
                Log.w(TAG, "update download could not start", it)
                mutableState.value = State.Failed("could not start the download")
            }
    }

    /**
     * Runs one transfer and returns the state it ended in, or null when another
     * transfer already holds the claim. The terminal state is returned rather
     * than read back from the shared flow afterwards: a check or a second
     * transfer may have moved it on by the time the caller posts.
     */
    suspend fun download(
        context: Context,
        version: String,
        apkUrl: String,
        digest: String? = null,
    ): State? {
        if (!BuildConfig.ENABLE_IN_APP_UPDATER) return null
        UpdateVerifier.downloadBlockedReason(context)?.let {
            return State.Failed(it).also { failed -> mutableState.value = failed }
        }
        if (!transferClaimed.compareAndSet(false, true)) return null
        try {
            downloadCancelled = false
            mutableState.value = State.Downloading(version, 0)
            val terminal =
                withContext(Dispatchers.IO) {
                    // Download to a temp name: a failure or cancel must never leave
                    // a truncated file where a finished installable APK lives.
                    val dir =
                        File(context.getExternalFilesDir(null), "updates").apply { mkdirs() }
                    val target =
                        apkFileForVersion(dir, version)
                            ?: return@withContext State.Failed("Invalid update version tag")
                    val part = File(dir, target.name + ".part")
                    runCatching {
                            val conn = URL(apkUrl).openConnection() as HttpURLConnection
                            conn.connectTimeout = 15_000
                            conn.readTimeout = 30_000
                            conn.instanceFollowRedirects = true
                            val total = conn.contentLengthLong
                            conn.inputStream.use { input ->
                                part.outputStream().use { output ->
                                    val buf = ByteArray(64 * 1024)
                                    var read = 0L
                                    while (true) {
                                        if (downloadCancelled) {
                                            error("update download cancelled")
                                        }
                                        val n = input.read(buf)
                                        if (n == -1) break
                                        output.write(buf, 0, n)
                                        read += n
                                        if (total > 0) {
                                            val pct = ((read * 100) / total).toInt()
                                            val prev =
                                                (mutableState.value
                                                        as? State.Downloading)
                                                    ?.progress
                                                    ?: -1
                                            if (pct != prev) {
                                                mutableState.value =
                                                    State.Downloading(version, pct)
                                            }
                                        }
                                    }
                                }
                            }
                            if (!part.renameTo(target)) error("Could not finalize update APK")
                            // Gate the install: a tampered or corrupted APK must
                            // never reach the installer, and must not be left on
                            // disk for the next cold-start scan to resurrect.
                            UpdateVerifier.verify(context, target, digest)?.let { error(it) }
                            // Older finished APKs are superseded once a new one
                            // is complete.
                            dir
                                .listFiles { f ->
                                    f.name.startsWith("Sleeve-") &&
                                        f.name.endsWith("-release.apk")
                                }
                                ?.filter { it != target }
                                ?.forEach { it.delete() }
                            State.Ready(version, target)
                        }
                        .onFailure {
                            part.delete()
                            target.delete()
                        }
                        .getOrElse {
                            if (downloadCancelled) State.Idle
                            else State.Failed(it.message ?: "download failed")
                        }
                }
            mutableState.value = terminal
            return terminal
        } finally {
            transferClaimed.set(false)
        }
    }

    /**
     * The one place a finished transfer becomes a notification. Callers pass
     * the state their own transfer ended in; a service that lost the transfer
     * claim announces nothing, so the shade still gets exactly one card.
     */
    fun postTerminalNotification(
        terminal: State,
        version: String,
        apkUrl: String,
        digest: String?,
    ) {
        if (!BuildConfig.ENABLE_IN_APP_UPDATER) return
        when (terminal) {
            is State.Ready -> NotificationUtil.notifyUpdateReady(terminal.version, terminal.file.absolutePath)
            is State.Failed -> NotificationUtil.notifyUpdateFailed(version, terminal.message, apkUrl, digest)
            else -> NotificationUtil.cancelUpdateNotifications()
        }
    }

    /** Stops the running download at the next chunk boundary; keeps any
     * previously finished APK untouched. */
    fun cancelDownload() {
        if (!BuildConfig.ENABLE_IN_APP_UPDATER) return
        downloadCancelled = true
    }

    fun install(context: Context, file: File) {
        if (!BuildConfig.ENABLE_IN_APP_UPDATER) return
        // The installer takes over here; the "tap to install" notification's
        // job is done either way (the process dies on a self-update).
        NotificationUtil.cancelUpdateNotifications()
        // Drop the Ready banner: the system installer now owns the APK, and a
        // stale "tap to install" would look like a phantom update. A cancelled
        // install self-heals — checkIfStale() re-arms the on-disk APK since
        // restoreReadyDownload compares it to the installed build.
        mutableState.value = State.Idle
        val uri = FileProvider.getUriForFile(context, "${context.packageName}.provider", file)
        val intent =
            Intent(Intent.ACTION_VIEW)
                .setDataAndType(uri, "application/vnd.android.package-archive")
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_GRANT_READ_URI_PERMISSION)
        context.startActivity(intent)
    }
}
