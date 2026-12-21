package com.sleeve.app.download.engine

import android.content.Context
import com.sleeve.app.util.ProcessCompat
import java.io.File
import java.io.IOException
import java.util.concurrent.TimeUnit

/** What running the bundled QuickJS binary once told us. */
internal sealed interface JsRuntimeStatus {
    /** The binary ran and printed a QuickJS version line. */
    data object Ready : JsRuntimeStatus

    /** This build ships no `libqjs.so`, so there is nothing to blame. */
    data object NotBundled : JsRuntimeStatus

    /** The file exists but the kernel will not execute it (noexec mount, wrong ABI). */
    data object NotExecutable : JsRuntimeStatus

    data object TimedOut : JsRuntimeStatus

    data class Failed(val exitCode: Int) : JsRuntimeStatus

    /** It exited 0 but its output was not a QuickJS banner. */
    data object Malformed : JsRuntimeStatus
}

/** Raw result of one `libqjs.so --help` run; [exitCode] is null when it timed out. */
internal data class QjsRun(val output: String, val exitCode: Int?)

/** A YouTube read failed and the JavaScript runtime it depends on is broken. */
internal class JsRuntimeUnavailableException(message: String, cause: Throwable?) :
    Exception(message, cause)

/**
 * Checks once per process that `libqjs.so` can run, so a broken runtime is reported as such
 * instead of as an outdated yt-dlp. The decision is [classify]; [start] is the only process I/O.
 */
internal class JsEngineProbe(
    private val binaryOf: () -> File?,
    private val run: (File) -> QjsRun = { runQuickJs(it) },
) {
    @Volatile private var cached: JsRuntimeStatus? = null

    fun status(): JsRuntimeStatus =
        cached
            ?: synchronized(this) {
                cached ?: classify(binaryOf(), run).also { cached = it }
            }

    /** A user-readable reason when the runtime is present but broken; null otherwise. */
    fun brokenReason(): String? = brokenReason(status())

    companion object {
        const val BINARY_NAME = "libqjs.so"
        const val TIMEOUT_MS = 3_000L
        const val MAX_OUTPUT_CHARS = 4_096

        private val BANNER = Regex("""(?m)^QuickJS(?:-ng)?\s+version\s+\S+""")

        /** True when [output] starts a line with a QuickJS or QuickJS-ng version banner. */
        fun parseVersion(output: String): Boolean = BANNER.containsMatchIn(output)

        fun classify(binary: File?, run: (File) -> QjsRun): JsRuntimeStatus {
            if (binary == null || !binary.isFile) return JsRuntimeStatus.NotBundled
            if (!binary.canExecute()) return JsRuntimeStatus.NotExecutable
            // canExecute() only reads permission bits; a noexec mount fails at spawn.
            val result =
                try {
                    run(binary)
                } catch (_: IOException) {
                    return JsRuntimeStatus.NotExecutable
                }
            val exit = result.exitCode ?: return JsRuntimeStatus.TimedOut
            return when {
                exit != 0 -> JsRuntimeStatus.Failed(exit)
                parseVersion(result.output) -> JsRuntimeStatus.Ready
                else -> JsRuntimeStatus.Malformed
            }
        }

        fun brokenReason(status: JsRuntimeStatus): String? =
            when (status) {
                JsRuntimeStatus.Ready,
                JsRuntimeStatus.NotBundled -> null
                JsRuntimeStatus.NotExecutable ->
                    "The JavaScript runtime ($BINARY_NAME) cannot be executed on this device, " +
                        "so YouTube links may fail. App storage may be mounted noexec."
                JsRuntimeStatus.TimedOut ->
                    "The JavaScript runtime ($BINARY_NAME) did not answer within " +
                        "${TIMEOUT_MS / 1000} seconds, so YouTube links may fail."
                is JsRuntimeStatus.Failed ->
                    "The JavaScript runtime ($BINARY_NAME) exited with code ${status.exitCode}, " +
                        "so YouTube links may fail."
                JsRuntimeStatus.Malformed ->
                    "The JavaScript runtime ($BINARY_NAME) returned unexpected output, " +
                        "so YouTube links may fail."
            }

        /** The process-wide probe for this app's native library directory. */
        fun forApp(context: Context): JsEngineProbe =
            instance
                ?: synchronized(this) {
                    instance
                        ?: JsEngineProbe({
                                context.applicationInfo.nativeLibraryDir?.let { File(it, BINARY_NAME) }
                            })
                            .also { instance = it }
                }

        @Volatile private var instance: JsEngineProbe? = null

        /** Runs `qjs --help` with stderr merged, killing it after [TIMEOUT_MS]. */
        private fun runQuickJs(binary: File): QjsRun {
            val process =
                ProcessBuilder(binary.absolutePath, "--help").redirectErrorStream(true).start()
            val captured = StringBuilder()
            val reader =
                Thread {
                    process.inputStream.bufferedReader().use { input ->
                        val buffer = CharArray(512)
                        while (true) {
                            val n = input.read(buffer)
                            if (n < 0) break
                            synchronized(captured) {
                                val room = MAX_OUTPUT_CHARS - captured.length
                                if (room > 0) captured.append(buffer, 0, minOf(n, room))
                            }
                        }
                    }
                }
            reader.isDaemon = true
            reader.start()
            val exited = ProcessCompat.waitFor(process, TIMEOUT_MS, TimeUnit.MILLISECONDS)
            if (!exited) {
                ProcessCompat.destroyForcibly(process)
                reader.join(TIMEOUT_MS)
                return QjsRun(synchronized(captured) { captured.toString() }, null)
            }
            reader.join(TIMEOUT_MS)
            return QjsRun(synchronized(captured) { captured.toString() }, process.exitValue())
        }
    }
}
