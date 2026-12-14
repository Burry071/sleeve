package com.sleeve.app

import android.annotation.SuppressLint
import android.app.ActivityManager
import android.app.Application
import android.content.ClipboardManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.Uri
import android.os.Build
import android.os.IBinder
import android.util.Log
import androidx.core.content.ContextCompat
import androidx.core.content.getSystemService
import androidx.core.content.pm.ShortcutInfoCompat
import androidx.core.content.pm.ShortcutManagerCompat
import androidx.core.graphics.drawable.IconCompat
import coil.ImageLoader
import coil.ImageLoaderFactory
import coil.disk.DiskCache
import coil.memory.MemoryCache
import com.sleeve.app.QuickDownloadActivity
import com.sleeve.app.download.DownloaderV2
import com.sleeve.app.download.DownloaderV2Impl
import com.sleeve.app.download.engine.GhostHttpTransferEngine
import com.sleeve.app.download.engine.Nm3u8TransferEngine
import com.sleeve.app.download.engine.redactUrls
import com.sleeve.app.download.isLowRamProfile
import com.sleeve.app.ui.page.downloadv2.configure.DownloadDialogViewModel
import com.sleeve.app.ui.page.settings.directory.Directory
import com.sleeve.app.ui.page.settings.network.CookiesViewModel
import com.sleeve.app.ui.page.videolist.VideoListViewModel
import com.sleeve.app.util.ACTION_QUICK_CLIPBOARD
import com.sleeve.app.util.AUDIO_DIRECTORY
import com.sleeve.app.util.CLIPBOARD_QUICK_DOWNLOAD
import com.sleeve.app.util.COMMAND_DIRECTORY
import com.sleeve.app.util.DatabaseUtil
import com.sleeve.app.util.DownloadUtil
import com.sleeve.app.util.EXTRA_QUICK_NONCE
import com.sleeve.app.util.FileUtil
import com.sleeve.app.util.FileUtil.createEmptyFile
import com.sleeve.app.util.FileUtil.getCookieFile
import com.sleeve.app.util.FileUtil.getExternalDownloadDirectory
import com.sleeve.app.util.FileUtil.getExternalPrivateDownloadDirectory
import com.sleeve.app.util.INTERNAL_PREFS
import com.sleeve.app.util.NetworkPolicy
import com.sleeve.app.util.NotificationUtil
import com.sleeve.app.util.PreferenceUtil
import com.sleeve.app.util.PreferenceUtil.getBoolean
import com.sleeve.app.util.PreferenceUtil.getString
import com.sleeve.app.util.PreferenceUtil.updateString
import com.sleeve.app.util.QUICK_NONCE_KEY
import com.sleeve.app.util.SDCARD_URI
import com.sleeve.app.util.VIDEO_DIRECTORY
import com.sleeve.app.util.YT_DLP_VERSION
import com.sleeve.app.util.YtdlpBaseline
import com.sleeve.app.util.ytdlpEngineGate
import com.tencent.mmkv.MMKV
import com.yausername.aria2c.Aria2c
import com.yausername.ffmpeg.FFmpeg
import com.yausername.youtubedl_android.YoutubeDL
import java.io.File
import java.util.UUID
import kotlin.system.exitProcess
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.koin.android.ext.koin.androidContext
import org.koin.android.ext.koin.androidLogger
import org.koin.core.context.startKoin
import org.koin.core.module.dsl.viewModel
import org.koin.dsl.module

private const val TAG = "App"
private const val IMAGE_DISK_CACHE_MAX_BYTES = 50L * 1024 * 1024

internal fun imageMemoryCachePercentForRam(totalRamBytes: Long, isLowRamDevice: Boolean): Double =
    if (isLowRamProfile(totalRamBytes, isLowRamDevice)) {
        0.12
    } else {
        0.20
    }

class App : Application(), ImageLoaderFactory {
    override fun onCreate() {
        super.onCreate()
        MMKV.initialize(this)
        com.sleeve.app.ghostengine.GhostEngine.init(this)

        startKoin {
            androidLogger()
            androidContext(this@App)
            modules(
                module {
                    single<DownloaderV2> { DownloaderV2Impl(androidContext()) }
                    viewModel { DownloadDialogViewModel(downloader = get()) }
                    viewModel { CookiesViewModel() }
                    viewModel { VideoListViewModel(downloader = get()) }
                }
            )
        }

        context = applicationContext
        packageInfo =
            packageManager.run {
                if (Build.VERSION.SDK_INT >= 33)
                    getPackageInfo(packageName, PackageManager.PackageInfoFlags.of(0))
                else getPackageInfo(packageName, 0)
            }
        applicationScope = CoroutineScope(SupervisorJob())
        // Registers the default-network callback only now: it can fire as soon
        // as a network is up and reads PreferenceUtil, whose class initializer
        // reaches DatabaseUtil -> App.context and applicationScope. Registering
        // it earlier poisons PreferenceUtil for the process and crashes launch.
        NetworkPolicy.init(this)

        clipboard = getSystemService()!!
        connectivityManager = getSystemService()!!

        publishQuickDownloadShortcut(this@App)

        applicationScope.launch((Dispatchers.IO)) {
            FileUtil.purgeStagedShareFiles()
            Nm3u8TransferEngine.sweepStaleWorkDirs(cacheDir)
            try {
                YoutubeDL.init(this@App)
                // Before enginesReady, so before any download or swap: the library
                // copies its payload only when no binary exists, which would leave an
                // upgraded install on its old yt-dlp.
                ytdlpEngineGate.swap { YtdlpBaseline.reconcile(this@App) }
                FFmpeg.init(this@App)
                Aria2c.init(this@App)
                DownloadUtil.getCookiesContentFromDatabase().getOrNull()?.let {
                    FileUtil.writeContentToFile(it, getCookieFile())
                }
            } catch (th: Throwable) {
                withContext(Dispatchers.Main) { startCrashReportActivity(th) }
            } finally {
                enginesReady.complete(Unit)
            }
        }

        videoDownloadDir = VIDEO_DIRECTORY.getString(getExternalDownloadDirectory().absolutePath)

        audioDownloadDir = AUDIO_DIRECTORY.getString(File(videoDownloadDir, "Audio").absolutePath)
        if (!PreferenceUtil.containsKey(COMMAND_DIRECTORY)) {
            COMMAND_DIRECTORY.updateString(videoDownloadDir)
        }
        applicationScope.launch(Dispatchers.IO) {
            runCatching {
                val privateDir = runCatching { privateDownloadDir }.getOrNull()
                val ghostSweepDirs =
                    (listOfNotNull(videoDownloadDir, audioDownloadDir, privateDir)
                        .distinct()
                        .map(::File) + cacheDir)
                        .distinctBy { it.path }
                ghostSweepDirs.forEach { dir ->
                    GhostHttpTransferEngine.sweepStaleGhostArtifacts(dir)
                }
            }
        }
        // Downloads completed before the history-insert fix landed live only on
        // disk; restore their rows once the directories are resolved.
        DatabaseUtil.backfillDownloadHistoryFromDisk()
        if (Build.VERSION.SDK_INT >= 26) NotificationUtil.createNotificationChannel()

        val previousHandler = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, e ->
            runCatching { startCrashReportActivity(e) }
            if (previousHandler != null) {
                previousHandler.uncaughtException(thread, e)
            } else {
                android.os.Process.killProcess(android.os.Process.myPid())
                exitProcess(1)
            }
        }
    }

    override fun newImageLoader(): ImageLoader {
        val am = getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
        val totalRamBytes =
            if (am != null) {
                val memInfo = ActivityManager.MemoryInfo()
                am.getMemoryInfo(memInfo)
                memInfo.totalMem
            } else {
                0L
            }
        val memoryPercent = imageMemoryCachePercentForRam(totalRamBytes, am?.isLowRamDevice == true)
        return ImageLoader.Builder(this)
            .memoryCache {
                MemoryCache.Builder(this)
                    .maxSizePercent(memoryPercent)
                    .build()
            }
            .diskCache {
                DiskCache.Builder()
                    .directory(cacheDir.resolve("image_cache"))
                    .maxSizeBytes(IMAGE_DISK_CACHE_MAX_BYTES)
                    .build()
            }
            .build()
    }

    private fun startCrashReportActivity(th: Throwable) {
        Log.e(TAG, redactUrls(th.stackTraceToString()))
        startActivity(
            Intent(this, CrashReportActivity::class.java)
                .setAction("$packageName.error_report")
                .apply {
                    flags = Intent.FLAG_ACTIVITY_NEW_TASK
                    putExtra("error_report", getVersionReport() + "\n" + th.stackTraceToString())
                }
        )
    }

    companion object {
        val enginesReady = CompletableDeferred<Unit>()
        lateinit var clipboard: ClipboardManager
        lateinit var videoDownloadDir: String
        lateinit var audioDownloadDir: String
        lateinit var applicationScope: CoroutineScope
        lateinit var connectivityManager: ConnectivityManager
        lateinit var packageInfo: PackageInfo

        /** The service's two lifetimes in one record. A bound-only service dies
         * with its binder, which froze the process mid-download whenever the
         * quick-download overlay closed before the transfer finished. */
        private class ServiceState {
            /** A binding registration is outstanding. */
            @Volatile var bound = false

        }

        /** Pairs each startForegroundService with its stop; see [ForegroundStartGate]. */
        private val foregroundGate = ForegroundStartGate()

        private val serviceState = ServiceState()

        private val connection =
            object : ServiceConnection {
                override fun onServiceConnected(className: ComponentName, service: IBinder) {
                    val binder = service as DownloadService.DownloadServiceBinder
                    serviceState.bound = true
                }

                // The binder died but our registration did not: drop both, so
                // the next startService binds again instead of trusting a
                // connection that no longer exists.
                override fun onServiceDisconnected(arg0: ComponentName) {
                    serviceState.bound = false
                    runCatching { context.applicationContext.unbindService(this) }
                }
            }

        fun startService() {
            val intent = Intent(context.applicationContext, DownloadService::class.java)
            if (!serviceState.bound) {
                // The flag is the registration, not the connection: claiming it
                // here means a second call in the same window cannot bind the
                // same connection twice.
                serviceState.bound =
                    runCatching {
                            context.applicationContext.bindService(
                                intent,
                                connection,
                                Context.BIND_AUTO_CREATE,
                            )
                        }
                        .getOrDefault(false)
            }
            if (foregroundGate.beginStart()) {
                intent.putExtra(DownloadService.EXTRA_START_GENERATION, foregroundGate.currentGeneration)
                // Started + foreground: the process stays alive with no
                // activity on screen while tasks are in the queue.
                // Android 12+ throws ForegroundServiceStartNotAllowedException
                // when the app may not start a foreground service right now.
                // Downloads still run while the app is alive, so keep going.
                runCatching {
                        ContextCompat.startForegroundService(context.applicationContext, intent)
                    }
                    .onFailure {
                        foregroundGate.onStopped()
                        Log.w(TAG, "download service could not be started", it)
                    }
            }
        }

        private const val QUICK_SHORTCUT_ID = "quick-download"
        private const val CLIPBOARD_SHORTCUT_ID = "quick-clipboard"

        /**
         * Silent quick mode is nonce-gated: only Sleeve knows the value it hands
         * its own shortcuts, so other apps cannot mint a trusted launch. The
         * clipboard shortcut exists only while the preference is on. Re-publishing
         * on a nonce rotation revokes every intent handed out before it; pinned
         * copies then land on the confirm sheet instead of enqueuing.
         */
        fun publishQuickDownloadShortcut(context: Context, rotateNonce: Boolean = true): Boolean =
            runCatching {
                    val prefs =
                        context.getSharedPreferences(INTERNAL_PREFS, Context.MODE_PRIVATE)
                    val storedNonce = prefs.getString(QUICK_NONCE_KEY, null)
                    val nonce =
                        if (rotateNonce || storedNonce == null) UUID.randomUUID().toString()
                        else storedNonce
                    if (nonce != storedNonce)
                        prefs.edit().putString(QUICK_NONCE_KEY, nonce).apply()

                    val quickPushed =
                        ShortcutManagerCompat.pushDynamicShortcut(
                            context,
                            shortcutFor(
                                context = context,
                                id = QUICK_SHORTCUT_ID,
                                labelRes = R.string.quick_download_label,
                                intent =
                                    Intent(Intent.ACTION_SEND)
                                        .setClass(context, QuickDownloadActivity::class.java)
                                        .setType("text/plain")
                                        .putExtra(EXTRA_QUICK_DOWNLOAD, true)
                                        .putExtra(EXTRA_QUICK_NONCE, nonce),
                            ),
                        )

                    val clipboardOk =
                        if (CLIPBOARD_QUICK_DOWNLOAD.getBoolean()) {
                            ShortcutManagerCompat.pushDynamicShortcut(
                                context,
                                shortcutFor(
                                    context = context,
                                    id = CLIPBOARD_SHORTCUT_ID,
                                    labelRes = R.string.quick_clipboard_label,
                                    intent =
                                        Intent(ACTION_QUICK_CLIPBOARD)
                                            .setClass(
                                                context,
                                                QuickDownloadActivity::class.java,
                                            )
                                            .putExtra(EXTRA_QUICK_DOWNLOAD, true)
                                            .putExtra(EXTRA_QUICK_NONCE, nonce),
                                ),
                            )
                        } else {
                            ShortcutManagerCompat.removeDynamicShortcuts(
                                context,
                                listOf(CLIPBOARD_SHORTCUT_ID),
                            )
                            true
                        }
                    quickPushed && clipboardOk
                }
                .onFailure { Log.w(TAG, "shortcut publish failed: ${redactUrls(it.message)}") }
                .getOrDefault(false)

        private fun shortcutFor(
            context: Context,
            id: String,
            labelRes: Int,
            intent: Intent,
        ): ShortcutInfoCompat =
            ShortcutInfoCompat.Builder(context, id)
                .setShortLabel(context.getString(labelRes))
                .setLongLabel(context.getString(labelRes))
                .setIcon(IconCompat.createWithResource(context, R.mipmap.ic_launcher))
                .setIntent(intent)
                .setLongLived(true)
                .build()

        /**
         * The started half is gone (destroyed, or stopped after Android refused
         * the notification): a later [startService] must start it again instead of
         * trusting a stale flag.
         * The binding half is owned by [connection], which clears it when the
         * registration actually goes away.
         */
        fun onDownloadServiceStopped(startGeneration: Long?) = foregroundGate.onStopped(startGeneration)

        /** True when a stop was asked for while the service was starting. */
        fun onDownloadServicePromoted(startGeneration: Long?): Boolean =
            foregroundGate.onPromoted(startGeneration)

        fun stopService() {
            // Never stop a service that has not called startForeground yet:
            // Android 12+ kills the app for that. The service stops itself
            // once it is promoted.
            if (foregroundGate.requestStop()) {
                try {
                    context.applicationContext.stopService(
                        Intent(context.applicationContext, DownloadService::class.java),
                    )
                } catch (e: Exception) {
                    Log.w(TAG, "stopService failed: ${redactUrls(e.message)}")
                }
            }
            if (!serviceState.bound) return
            serviceState.bound = false
            try {
                context.applicationContext.run { unbindService(connection) }
            } catch (e: Exception) {
                Log.w(TAG, "unbindService failed: ${redactUrls(e.message)}")
            }
        }

        val privateDownloadDir: String
            get() =
                getExternalPrivateDownloadDirectory().run {
                    createEmptyFile(".nomedia")
                    absolutePath
                }

        fun updateDownloadDir(uri: Uri, directoryType: Directory) {
            when (directoryType) {
                Directory.AUDIO -> {
                    val path = FileUtil.getRealPath(uri)
                    audioDownloadDir = path
                    PreferenceUtil.encodeString(AUDIO_DIRECTORY, path)
                }

                Directory.VIDEO -> {
                    val path = FileUtil.getRealPath(uri)
                    videoDownloadDir = path
                    PreferenceUtil.encodeString(VIDEO_DIRECTORY, path)
                }

                Directory.CUSTOM_COMMAND -> {
                    val path = FileUtil.getRealPath(uri)
                }

                Directory.SDCARD -> {
                    context.contentResolver?.takePersistableUriPermission(
                        uri,
                        Intent.FLAG_GRANT_READ_URI_PERMISSION or
                            Intent.FLAG_GRANT_WRITE_URI_PERMISSION,
                    )
                    PreferenceUtil.encodeString(SDCARD_URI, uri.toString())
                }
            }
        }

        fun getVersionReport(): String {
            val versionName = packageInfo.versionName
            val page = packageInfo
            val versionCode =
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                    packageInfo.longVersionCode
                } else {
                    packageInfo.versionCode.toLong()
                }
            val release =
                if (Build.VERSION.SDK_INT >= 30) {
                    Build.VERSION.RELEASE_OR_CODENAME
                } else {
                    Build.VERSION.RELEASE
                }
            return StringBuilder()
                .append("App version: $versionName ($versionCode)\n")
                .append("Device information: Android $release (API ${Build.VERSION.SDK_INT})\n")
                .append("Supported ABIs: ${Build.SUPPORTED_ABIS.contentToString()}\n")
                .append("Yt-dlp version: ${YT_DLP_VERSION.getString()}\n")
                .toString()
        }

        fun isFDroidBuild(): Boolean = BuildConfig.FLAVOR == "fdroid"

        fun isDebugBuild(): Boolean = BuildConfig.DEBUG

        @SuppressLint("StaticFieldLeak") lateinit var context: Context
    }
}
