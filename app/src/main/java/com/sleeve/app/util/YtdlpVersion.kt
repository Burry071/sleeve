package com.sleeve.app.util

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/**
 * What the app knows about the installed yt-dlp, as pure functions: no Android
 * types, so the baseline decision and the version formatting are testable
 * off-device.
 *
 * yt-dlp tags are `YYYY.MM.DD`, with an optional numeric suffix: `.N` for a
 * re-release of a stable day and `.HHMMSS` on the nightly and master channels.
 */
internal object YtdlpVersion {
    private val TAG = Regex("""\d{4}\.\d{2}\.\d{2}(\.\d+)?""")

    /** The trimmed tag, or null for anything that is not a yt-dlp release tag. */
    fun normalize(raw: String?): String? = raw?.trim()?.takeIf { TAG.matches(it) }

    /** Orders two tags numerically, part by part; a missing suffix counts as 0. */
    fun compare(a: String, b: String): Int {
        val left = a.split('.').map { it.toLong() }
        val right = b.split('.').map { it.toLong() }
        for (i in 0 until maxOf(left.size, right.size)) {
            val diff = left.getOrElse(i) { 0L }.compareTo(right.getOrElse(i) { 0L })
            if (diff != 0) return diff
        }
        return 0
    }

    /** The first source that holds a valid tag, in the order given; null if none does. */
    fun display(vararg sources: String?): String? = sources.firstNotNullOfOrNull { normalize(it) }

    enum class BaselineAction {
        /** The installed file is the shipped baseline: only the version needs recording. */
        RecordBaseline,
        /** The installed file is missing, unknown, or older than the baseline: replace it. */
        InstallBaseline,
        /** A runtime update installed something at least as new as the baseline. */
        KeepRuntime,
    }

    data class BaselinePlan(val action: BaselineAction, val version: String)

    /**
     * What to do with the installed yt-dlp at start-up.
     *
     * The library copies its bundled payload only when no binary exists, so an
     * upgraded install keeps whatever the previous build left behind. Hashing the
     * installed file answers "is this the baseline" without trusting a stored
     * version string; `runtimeTag` (the tag the library recorded after its own
     * download) only matters when the file is something else.
     */
    fun planBaseline(
        installedSha256: String?,
        baselineSha256: String,
        runtimeTag: String?,
        baselineTag: String,
    ): BaselinePlan {
        if (installedSha256 != null && installedSha256.equals(baselineSha256, ignoreCase = true)) {
            return BaselinePlan(BaselineAction.RecordBaseline, baselineTag)
        }
        val runtime = normalize(runtimeTag)
        if (installedSha256 != null && runtime != null && compare(runtime, baselineTag) >= 0) {
            return BaselinePlan(BaselineAction.KeepRuntime, runtime)
        }
        return BaselinePlan(BaselineAction.InstallBaseline, baselineTag)
    }
}

/** The installed yt-dlp version for the UI, updated whenever an install or update finishes. */
internal object YtdlpVersionState {
    private val state = MutableStateFlow<String?>(null)
    val version: StateFlow<String?> = state

    /** Ignores anything that is not a valid tag, so a blank read never erases a known version. */
    fun publish(raw: String?) {
        YtdlpVersion.normalize(raw)?.let { state.value = it }
    }
}
